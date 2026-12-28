package tech.wenisch.napoli.editor;

import tech.wenisch.napoli.graph.ClusterGraph;
import tech.wenisch.napoli.graph.Views;
import tech.wenisch.napoli.model.ClusterSnapshot;
import tech.wenisch.napoli.model.Cni;
import tech.wenisch.napoli.model.ContainerPort;
import tech.wenisch.napoli.model.Pod;
import tech.wenisch.napoli.model.PolicyKind;
import tech.wenisch.napoli.model.PolicyObject;
import tech.wenisch.napoli.model.Protocol;
import tech.wenisch.napoli.model.SnapshotBuilder;
import tech.wenisch.napoli.policy.Direction;
import tech.wenisch.napoli.policy.Outcome;
import tech.wenisch.napoli.policy.PolicyEvaluator;
import tech.wenisch.napoli.policy.Reason;
import tech.wenisch.napoli.policy.Selectors;
import tech.wenisch.napoli.policy.State;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Set;

/**
 * What a change would do, worked out from a copy of the snapshot with the change applied. Nothing is
 * sent to the cluster.
 */
public final class PolicyPreview {

    private static final int MAX_CHANGES = 200;
    private static final int MAX_WARNINGS = 4;
    private static final String NAMESPACE_LABEL = "kubernetes.io/metadata.name";

    public enum Effect { OPENS, CLOSES, CHANGES }

    public record Change(String from, String to, Effect effect, State before, String beforePorts, State after,
                         String afterPorts) {
    }

    /** @param fix a rule that would remove the cause, for the form to add; null when there is none */
    public record Warning(String code, String text, PolicyIntent.Rule fix) {

        private Warning(String code, String text) {
            this(code, text, null);
        }
    }

    public record Result(List<Change> changes, int total, List<Warning> warnings) {
    }

    /**
     * The object to be replaced or removed. {@code namespace} is empty for cluster-wide kinds.
     *
     * @param after what takes its place; null when it is deleted
     */
    public record Target(PolicyType type, String namespace, String name, Draft after) {
    }

    private PolicyPreview() {
    }

    public static Result of(ClusterSnapshot snapshot, List<String> internalCidrs, Target change) {
        ClusterSnapshot changed = apply(snapshot, change);
        ClusterGraph before = new ClusterGraph(snapshot, internalCidrs);
        ClusterGraph after = new ClusterGraph(changed, internalCidrs);

        List<Change> changes = new ArrayList<>();
        for (String namespace : affected(snapshot, change)) {
            compare(links(before, namespace, change.type.namespaced()),
                    links(after, namespace, change.type.namespaced()), changes);
        }
        changes.sort(java.util.Comparator.comparing(Change::effect).thenComparing(Change::from)
                .thenComparing(Change::to));

        List<Warning> warnings = new ArrayList<>();
        enforcement(snapshot, change.type, warnings);
        if (change.after != null) {
            PolicyEvaluator now = new PolicyEvaluator(snapshot, internalCidrs);
            PolicyEvaluator then = new PolicyEvaluator(changed, internalCidrs);
            if (change.type.namespaced() && !snapshot.namespaces().containsKey(change.namespace)) {
                warnings.add(new Warning("NO_NAMESPACE", "There is no namespace " + change.namespace + "."));
            } else {
                selection(snapshot, change, warnings);
                dns(snapshot, change, now, then, warnings);
                otherSide(changed, change, now, then, warnings);
            }
        }
        return new Result(changes.stream().limit(MAX_CHANGES).toList(), changes.size(), warnings);
    }

    private static ClusterSnapshot apply(ClusterSnapshot snapshot, Target change) {
        List<PolicyObject> policies = new ArrayList<>(snapshot.policies());
        policies.removeIf(p -> p.kind() == change.type.kind() && p.namespace().equals(change.namespace)
                && p.name().equals(change.name));
        if (change.after != null) {
            policies.addAll(new SnapshotBuilder()
                    .add(change.after.apiVersion(), change.type.apiKind(), change.after.manifest())
                    .build().policies());
        }
        return new ClusterSnapshot(snapshot.namespaces(), snapshot.pods(), snapshot.services(), snapshot.endpoints(),
                snapshot.routes(), snapshot.ingressClasses(), snapshot.defaultIngressClass(), snapshot.gateways(),
                snapshot.gatewayClasses(), snapshot.nodes(), List.copyOf(policies),
                snapshot.coverage(), snapshot.cni(), snapshot.warnings(), snapshot.takenAt());
    }

    /** A namespaced policy can only change connections that have one end in its namespace. */
    private static List<String> affected(ClusterSnapshot snapshot, Target change) {
        return change.type.namespaced() ? List.of(change.namespace)
                : snapshot.pods().stream().map(Pod::namespace).distinct().toList();
    }

    /**
     * @param bothWays whether to include what the namespace's workloads send to other namespaces;
     *                 when every namespace is compared, the receiving side already covers it
     */
    private static Map<String, Views.Link> links(ClusterGraph graph, String namespace, boolean bothWays) {
        Map<String, Views.Link> links = new LinkedHashMap<>();
        try {
            Views.NamespaceDetail detail = graph.namespace(namespace);
            detail.links().forEach(l -> links.put(l.from() + " " + l.to(), l));
            detail.external().stream()
                    .filter(l -> bothWays || !l.to().startsWith("ns:"))
                    .forEach(l -> links.put(l.from() + " " + l.to(), l));
        } catch (NoSuchElementException e) {
            // A namespace with no pods has no connections.
        }
        return links;
    }

    /** A connection that is not listed is blocked. */
    private static void compare(Map<String, Views.Link> before, Map<String, Views.Link> after, List<Change> changes) {
        Set<String> keys = new LinkedHashSet<>(before.keySet());
        keys.addAll(after.keySet());
        for (String key : keys) {
            Views.Link old = before.get(key);
            Views.Link now = after.get(key);
            Views.Link any = now != null ? now : old;
            State from = old == null ? State.BLOCKED : old.state();
            State to = now == null ? State.BLOCKED : now.state();
            String fromPorts = old == null ? "" : old.ports();
            String toPorts = now == null ? "" : now.ports();
            if (from == to && fromPorts.equals(toPorts)) {
                continue;
            }
            Effect effect = old == null ? Effect.OPENS : now == null ? Effect.CLOSES : Effect.CHANGES;
            changes.add(new Change(any.from(), any.to(), effect, from, fromPorts, to, toPorts));
        }
    }

    // ---- warnings -------------------------------------------------------------------------

    private static void enforcement(ClusterSnapshot snapshot, PolicyType type, List<Warning> warnings) {
        Cni cni = snapshot.cni();
        if (cni.enforcement().name().equals("NOT_ENFORCED")) {
            warnings.add(new Warning("NOT_ENFORCED", "This cluster's network plugin (" + cni.label()
                    + ") does not enforce network policies. The change would be stored but would block nothing."));
        } else if (type.group().equals("cilium.io") && cni != Cni.CILIUM && cni != Cni.UNKNOWN) {
            warnings.add(new Warning("NOT_ENFORCED", "This cluster does not run Cilium, so this has no effect."));
        } else if (type.group().endsWith("projectcalico.org") && cni != Cni.CALICO && cni != Cni.UNKNOWN) {
            warnings.add(new Warning("NOT_ENFORCED", "This cluster does not run Calico, so this has no effect."));
        }
        if (type.group().equals("crd.projectcalico.org")) {
            warnings.add(new Warning("UNVALIDATED", "This writes Calico's internal resource directly, so Calico "
                    + "does not check it first. calicoctl is the supported way."));
        }
    }

    private static List<Pod> selected(ClusterSnapshot snapshot, Target change) {
        JsonNode selector = change.after.manifest().path("spec").path("podSelector");
        return snapshot.pods().stream()
                .filter(p -> p.namespace().equals(change.namespace) && Selectors.matches(selector, p.labels()))
                .toList();
    }

    private static void selection(ClusterSnapshot snapshot, Target change, List<Warning> warnings) {
        if (change.type.kind() == PolicyKind.NETWORK_POLICY && selected(snapshot, change).isEmpty()) {
            warnings.add(new Warning("SELECTS_NOTHING", "No pod in " + change.namespace
                    + " carries these labels, so the policy changes nothing yet."));
        }
    }

    /** One pod for each workload stands for the others. */
    private static List<Pod> representatives(List<Pod> pods) {
        Map<String, Pod> byWorkload = new LinkedHashMap<>();
        pods.forEach(p -> byWorkload.putIfAbsent(p.workloadId(), p));
        return List.copyOf(byWorkload.values());
    }

    private static boolean isDns(Pod pod) {
        return "kube-dns".equals(pod.labels().get("k8s-app")) || "coredns".equals(pod.labels().get("k8s-app"))
                || pod.labels().containsKey("dns.operator.openshift.io/daemonset-dns");
    }

    private static int dnsPort(Pod dns) {
        List<ContainerPort> udp = dns.ports().stream().filter(p -> p.protocol() == Protocol.UDP).toList();
        return udp.stream().filter(p -> Objects.equals(p.name(), "dns")).findFirst()
                .or(() -> udp.stream().filter(p -> p.port() == 53 || p.port() == 5353).findFirst())
                .map(ContainerPort::port).orElse(53);
    }

    /** The rule that lets pods look names up in this cluster. */
    public static PolicyIntent.Rule dnsRule(ClusterSnapshot snapshot) {
        Pod dns = snapshot.pods().stream().filter(PolicyPreview::isDns).findFirst().orElse(null);
        String namespace = dns == null ? "kube-system" : dns.namespace();
        String label = dns != null && dns.labels().containsKey("dns.operator.openshift.io/daemonset-dns")
                ? "dns.operator.openshift.io/daemonset-dns" : "k8s-app";
        String value = dns == null ? "kube-dns" : dns.labels().get(label);
        String port = String.valueOf(dns == null ? 53 : dnsPort(dns));
        return new PolicyIntent.Rule(
                List.of(new PolicyIntent.Peer(PolicyIntent.Peer.Kind.NAMESPACE, Map.of(NAMESPACE_LABEL, namespace),
                        Map.of(label, value), null, List.of())),
                List.of(new PolicyIntent.Port("UDP", port, null), new PolicyIntent.Port("TCP", port, null)));
    }

    private static void dns(ClusterSnapshot snapshot, Target change, PolicyEvaluator now, PolicyEvaluator then,
                            List<Warning> warnings) {
        List<Pod> servers = representatives(snapshot.pods().stream().filter(PolicyPreview::isDns).toList());
        List<Pod> clients = representatives(snapshot.pods().stream()
                .filter(p -> !isDns(p) && !p.hostNetwork()
                        && (!change.type.namespaced() || p.namespace().equals(change.namespace)))
                .toList());
        List<String> losing = new ArrayList<>();
        for (Pod client : clients) {
            boolean lost = servers.stream().anyMatch(dns ->
                    now.between(client, dns).known().open().contains(Protocol.UDP, dnsPort(dns))
                            && !then.between(client, dns).known().open().contains(Protocol.UDP, dnsPort(dns)));
            if (lost) {
                losing.add(client.workloadName());
            }
        }
        boolean fixable = change.type.kind() == PolicyKind.NETWORK_POLICY;
        if (!losing.isEmpty()) {
            warnings.add(new Warning("DNS", named(losing) + " could no longer look up names: no rule allows DNS.",
                    fixable ? dnsRule(snapshot) : null));
        } else if (servers.isEmpty() && fixable && blocksDnsByItself(change.after.manifest().path("spec"))) {
            warnings.add(new Warning("DNS", "This limits outgoing connections and no rule mentions port 53. "
                    + "Unless another policy allows it, name lookups will stop working.", dnsRule(snapshot)));
        }
    }

    /** Used when the DNS pods cannot be seen. */
    private static boolean blocksDnsByItself(JsonNode spec) {
        boolean egress = spec.path("policyTypes").valueStream().anyMatch(t -> t.asString("").equals("Egress"))
                || spec.has("egress");
        return egress && spec.path("egress").valueStream().noneMatch(rule -> rule.path("ports").isEmpty()
                || rule.path("ports").valueStream().anyMatch(p -> p.path("port").asInt(0) == 53));
    }

    /**
     * Allowing one side is not enough: the pods named in a rule may refuse the connection themselves.
     * Only rules that name pods are checked.
     */
    private static void otherSide(ClusterSnapshot snapshot, Target change, PolicyEvaluator now, PolicyEvaluator then,
                                  List<Warning> warnings) {
        if (change.type.kind() != PolicyKind.NETWORK_POLICY) {
            return;
        }
        JsonNode spec = change.after.manifest().path("spec");
        List<Pod> own = representatives(selected(snapshot, change));
        Set<String> texts = new LinkedHashSet<>();
        for (Direction direction : Direction.values()) {
            boolean out = direction == Direction.EGRESS;
            for (JsonNode rule : spec.path(out ? "egress" : "ingress")) {
                for (JsonNode peer : rule.path(out ? "to" : "from")) {
                    if (peer.has("ipBlock") || peer.path("podSelector").isEmpty()) {
                        continue;
                    }
                    for (Pod other : representatives(matching(snapshot, change.namespace, peer))) {
                        for (Pod pod : own) {
                            Pod from = out ? pod : other;
                            Pod to = out ? other : pod;
                            Outcome outcome = then.between(from, to);
                            if (from.workloadId().equals(to.workloadId()) || outcome.state() != State.BLOCKED
                                    || !denies(outcome, out ? Direction.INGRESS : Direction.EGRESS)
                                    || denies(outcome, out ? Direction.EGRESS : Direction.INGRESS)) {
                                continue;
                            }
                            texts.add(out
                                    ? from.workloadName() + " may send to " + label(to, change)
                                    + ", but " + to.workloadName() + " does not accept it. It needs an incoming rule."
                                    : to.workloadName() + " would accept " + label(from, change) + ", but "
                                    + from.workloadName() + " is not allowed to send it. It needs an outgoing rule.");
                        }
                    }
                }
            }
        }
        texts.stream().limit(MAX_WARNINGS).forEach(t -> warnings.add(new Warning("OTHER_SIDE", t)));
        if (texts.size() > MAX_WARNINGS) {
            warnings.add(new Warning("OTHER_SIDE",
                    "And " + (texts.size() - MAX_WARNINGS) + " more connections are blocked at the other end."));
        }
    }

    private static String label(Pod pod, Target change) {
        return pod.namespace().equals(change.namespace) ? pod.workloadName()
                : pod.workloadName() + " (" + pod.namespace() + ")";
    }

    private static boolean denies(Outcome outcome, Direction direction) {
        List<Reason> side = outcome.reasons().stream().filter(r -> r.direction() == direction).toList();
        return side.stream().anyMatch(r -> r.effect() == Reason.Effect.DENY)
                && side.stream().noneMatch(r -> r.effect() == Reason.Effect.ALLOW);
    }

    private static List<Pod> matching(ClusterSnapshot snapshot, String own, JsonNode peer) {
        return snapshot.pods().stream()
                .filter(p -> !isDns(p) && Selectors.matches(peer.path("podSelector"), p.labels()))
                .filter(p -> peer.has("namespaceSelector")
                        ? snapshot.namespaces().containsKey(p.namespace()) && Selectors.matches(
                                peer.path("namespaceSelector"), snapshot.namespaces().get(p.namespace()).labels())
                        : p.namespace().equals(own))
                .toList();
    }

    private static String named(List<String> names) {
        return names.size() <= 3 ? String.join(", ", names)
                : String.join(", ", names.subList(0, 3)) + " and " + (names.size() - 3) + " others";
    }
}
