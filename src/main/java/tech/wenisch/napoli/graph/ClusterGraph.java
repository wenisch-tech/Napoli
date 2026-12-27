package tech.wenisch.napoli.graph;

import tech.wenisch.napoli.model.ClusterSnapshot;
import tech.wenisch.napoli.model.ContainerPort;
import tech.wenisch.napoli.model.Pod;
import tech.wenisch.napoli.model.PolicyKind;
import tech.wenisch.napoli.model.PolicyObject;
import tech.wenisch.napoli.model.Route;
import tech.wenisch.napoli.model.Service;
import tech.wenisch.napoli.model.ServicePort;
import tech.wenisch.napoli.policy.Direction;
import tech.wenisch.napoli.policy.Outcome;
import tech.wenisch.napoli.policy.PolicyEvaluator;
import tech.wenisch.napoli.policy.PortSet;
import tech.wenisch.napoli.policy.Reason;
import tech.wenisch.napoli.policy.RuleRef;
import tech.wenisch.napoli.policy.State;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;

/** Turns one snapshot and the evaluator's verdicts into the views the map draws. */
public class ClusterGraph {

    /** Beyond this many pairs, cross-namespace links are left to the namespace and focus views. */
    private static final long MAX_PAIRS = 400_000;

    private static final Set<String> CONTROLLER_APPS = Set.of("ingress-nginx", "traefik", "haproxy-ingress",
            "kubernetes-ingress", "contour", "envoy", "envoy-gateway", "kong", "nginx-gateway-fabric");

    private record GatewayNode(String id, String kind, String name, List<String> hosts, List<Exposure> exposures) {
    }

    private final PolicyEvaluator evaluator;
    private final ClusterSnapshot snapshot;
    /** Workload id to its pods, grouped by namespace. */
    private final Map<String, Map<String, List<Pod>>> workloads = new TreeMap<>();
    private final Map<String, GatewayNode> gateways = new LinkedHashMap<>();
    private Views.Overview overview;

    public ClusterGraph(ClusterSnapshot snapshot, List<String> internalCidrs) {
        this.snapshot = snapshot;
        this.evaluator = new PolicyEvaluator(snapshot, internalCidrs);
        snapshot.namespaces().keySet().forEach(n -> workloads.put(n, new TreeMap<>()));
        for (Pod pod : snapshot.pods()) {
            workloads.get(pod.namespace()).computeIfAbsent(pod.workloadId(), id -> new ArrayList<>()).add(pod);
        }
        buildGateways();
    }

    // ---- gateways -------------------------------------------------------------------------

    private void buildGateways() {
        List<Pod> controllers = controllers();
        Map<String, List<Route>> byGateway = new LinkedHashMap<>();
        for (Route route : snapshot.routes()) {
            String key = route.kind() + ":" + Objects.toString(route.via(), "default");
            byGateway.computeIfAbsent(key, k -> new ArrayList<>()).add(route);
        }
        byGateway.forEach((key, routes) -> {
            Route first = routes.getFirst();
            String id = "gw:" + key;
            List<Exposure> exposures = new ArrayList<>();
            for (Route route : routes) {
                for (Route.Backend backend : route.backends()) {
                    service(backend.namespace(), backend.service()).ifPresent(
                            s -> exposures.addAll(exposures(id, s, backend.port(), controllers)));
                }
            }
            String name = switch (first.kind()) {
                case "Route" -> "OpenShift router";
                case "HTTPRoute" -> "Gateway " + Objects.toString(first.via(), "");
                default -> "Ingress" + (first.via() == null ? "" : " " + first.via());
            };
            gateways.put(id, new GatewayNode(id, first.kind(), name,
                    routes.stream().flatMap(r -> r.hosts().stream()).distinct().sorted().toList(), exposures));
        });

        for (Service service : snapshot.services()) {
            if (!service.exposedOutsideCluster()) {
                continue;
            }
            String id = "gw:svc:" + service.namespace() + "/" + service.name();
            List<Exposure> exposures = new ArrayList<>();
            for (Pod pod : backends(service)) {
                for (ServicePort port : service.ports()) {
                    PortSet target = targetPort(pod, port);
                    Outcome outcome = service.localTrafficPolicy()
                            ? evaluator.fromInternet(pod) : evaluator.fromUnidentified(pod);
                    if (!target.isEmpty()) {
                        exposures.add(new Exposure(id, pod, outcome, target));
                    }
                }
            }
            gateways.put(id, new GatewayNode(id, service.externalAddresses().isEmpty() ? service.type() : "LoadBalancer",
                    service.namespace() + "/" + service.name(), service.externalAddresses(), exposures));
        }
    }

    /** Pods that look like ingress controllers, the senders of traffic behind an Ingress or Route. */
    private List<Pod> controllers() {
        return snapshot.pods().stream()
                .filter(p -> CONTROLLER_APPS.contains(p.labels().getOrDefault("app.kubernetes.io/name", ""))
                        && !"admission-webhook".equals(p.labels().get("app.kubernetes.io/component"))
                        || p.labels().containsKey("ingresscontroller.operator.openshift.io/deployment-ingresscontroller"))
                .toList();
    }

    private List<Exposure> exposures(String gatewayId, Service service, String backendPort, List<Pod> controllers) {
        List<Exposure> result = new ArrayList<>();
        List<ServicePort> ports = service.ports().stream()
                .filter(p -> backendPort == null || backendPort.equals(String.valueOf(p.port()))
                        || backendPort.equals(p.name()) || backendPort.equals(p.targetPort()))
                .toList();
        for (Pod pod : backends(service)) {
            for (ServicePort port : ports) {
                PortSet target = targetPort(pod, port);
                if (target.isEmpty()) {
                    continue;
                }
                List<Pod> senders = controllers.stream().filter(c -> !c.hostNetwork()).toList();
                if (senders.isEmpty()) {
                    result.add(new Exposure(gatewayId, pod, evaluator.fromUnidentified(pod), target));
                } else {
                    senders.forEach(c -> result.add(
                            new Exposure(gatewayId, pod, evaluator.between(c, pod), target)));
                }
            }
        }
        return result;
    }

    private java.util.Optional<Service> service(String namespace, String name) {
        return snapshot.services().stream()
                .filter(s -> s.namespace().equals(namespace) && s.name().equals(name))
                .findFirst();
    }

    /** The pods behind a service: by selector, or by its endpoints when it has none. */
    private List<Pod> backends(Service service) {
        List<Pod> candidates = workloads.getOrDefault(service.namespace(), Map.of()).values().stream()
                .flatMap(List::stream).toList();
        if (!service.selector().isEmpty()) {
            return candidates.stream()
                    .filter(p -> p.labels().entrySet().containsAll(service.selector().entrySet())).toList();
        }
        Set<String> targets = snapshot.endpoints().stream()
                .filter(e -> e.namespace().equals(service.namespace()) && e.service().equals(service.name()))
                .map(e -> e.targetPod()).filter(Objects::nonNull).collect(Collectors.toSet());
        return candidates.stream().filter(p -> targets.contains(p.name())).toList();
    }

    private static PortSet targetPort(Pod pod, ServicePort port) {
        if (port.targetPort().matches("\\d+")) {
            return PortSet.of(port.protocol(), Integer.parseInt(port.targetPort()));
        }
        PortSet result = PortSet.EMPTY;
        for (ContainerPort container : pod.ports()) {
            if (port.targetPort().equals(container.name()) && container.protocol() == port.protocol()) {
                result = result.union(PortSet.of(container.protocol(), container.port()));
            }
        }
        return result;
    }

    // ---- overview -------------------------------------------------------------------------

    public synchronized Views.Overview overview() {
        if (overview != null) {
            return overview;
        }
        List<Views.NamespaceSummary> summaries = new ArrayList<>();
        List<Views.Link> links = new ArrayList<>();

        gateways.values().forEach(gateway -> {
            links.add(new Views.Link("internet", gateway.id(), State.ALLOWED, ""));
            gateway.exposures().stream()
                    .collect(Collectors.groupingBy(e -> e.target().namespace(), TreeMap::new, Collectors.toList()))
                    .forEach((namespace, exposures) -> links.add(new Views.Link(gateway.id(), "ns:" + namespace,
                            States.combine(exposures.stream().map(Exposure::state).toList()),
                            describe(exposures.stream().map(Exposure::relevant).toList()))));
        });

        workloads.forEach((namespace, members) -> {
            List<Pod> pods = members.values().stream().flatMap(List::stream).toList();
            List<Outcome> out = pods.stream().map(evaluator::toInternet).toList();
            State internetOut = pods.isEmpty() ? State.BLOCKED
                    : States.combine(out.stream().map(Outcome::state).toList());
            if (!pods.isEmpty() && internetOut != State.BLOCKED) {
                links.add(new Views.Link("ns:" + namespace, "internet", internetOut,
                        describe(out.stream().map(o -> o.known().open()).toList())));
            }
            List<State> in = exposuresInto(namespace).stream().map(Exposure::state).toList();
            summaries.add(new Views.NamespaceSummary(namespace,
                    members.values().stream()
                            .map(p -> new Views.WorkloadName("w:" + p.getFirst().workloadId(),
                                    p.getFirst().workloadKind(), p.getFirst().workloadName(),
                                    p.stream().map(Pod::name).toList()))
                            .toList(),
                    pods.size(), walls(members.values(), Direction.INGRESS), walls(members.values(), Direction.EGRESS),
                    internetOut, in.isEmpty() ? null : States.mostOpen(in), isSystem(namespace),
                    !snapshot.coverage().unreadableFor(namespace).isEmpty()));
        });

        List<String> warnings = new ArrayList<>(snapshot.warnings());
        crossNamespaceLinks(links, warnings);

        overview = new Views.Overview(
                new Views.ClusterInfo(snapshot.cni().label(), snapshot.cni().enforcement().name(), snapshot.takenAt(),
                        warnings, snapshot.coverage().restrictedNamespaces()),
                summaries,
                gateways.values().stream()
                        .map(g -> new Views.Gateway(g.id(), g.kind(), g.name(), g.hosts(), g.exposures().stream()
                                .map(e -> "w:" + e.target().workloadId()).distinct().toList()))
                        .toList(),
                links);
        return overview;
    }

    /**
     * A namespace whose workloads accept anyone would have a line from every other namespace, so
     * lines are drawn only into restricted workloads: the doors someone deliberately opened.
     */
    private void crossNamespaceLinks(List<Views.Link> links, List<String> warnings) {
        Map<String, List<Pod>> representatives = new TreeMap<>();
        workloads.forEach((namespace, members) -> representatives.put(namespace,
                members.values().stream().map(List::getFirst).toList()));
        Map<String, List<Pod>> restricted = new TreeMap<>();
        representatives.forEach((namespace, pods) -> {
            List<Pod> closed = pods.stream().filter(p -> evaluator.restricted(p, Direction.INGRESS)).toList();
            if (!closed.isEmpty()) {
                restricted.put(namespace, closed);
            }
        });
        long total = representatives.values().stream().mapToLong(List::size).sum();
        long targets = restricted.values().stream().mapToLong(List::size).sum();
        if (total * targets > MAX_PAIRS) {
            warnings.add("This cluster is too large to draw every door between namespaces. "
                    + "Open a namespace to see its connections.");
            return;
        }
        restricted.forEach((to, targetsInNamespace) -> representatives.forEach((from, sources) -> {
            if (from.equals(to)) {
                return;
            }
            List<State> states = new ArrayList<>();
            List<PortSet> ports = new ArrayList<>();
            for (Pod target : targetsInNamespace) {
                for (Pod source : sources) {
                    Outcome outcome = evaluator.between(source, target);
                    states.add(outcome.state());
                    ports.add(outcome.known().open());
                }
            }
            State state = States.mostOpen(states);
            if (state != State.BLOCKED) {
                links.add(new Views.Link("ns:" + from, "ns:" + to, state, describe(ports)));
            }
        }));
    }

    private Views.Walls walls(Collection<List<Pod>> members, Direction direction) {
        long closed = members.stream().filter(p -> evaluator.restricted(p.getFirst(), direction)).count();
        if (closed == 0) {
            return Views.Walls.NONE;
        }
        return closed == members.size() ? Views.Walls.ALL : Views.Walls.SOME;
    }

    private static boolean isSystem(String namespace) {
        return namespace.startsWith("kube-") || namespace.equals("openshift") || namespace.startsWith("openshift-")
                || namespace.startsWith("calico-") || namespace.startsWith("cilium-")
                || namespace.equals("tigera-operator") || namespace.equals("local-path-storage");
    }

    private List<Exposure> exposuresInto(String namespace) {
        return gateways.values().stream().flatMap(g -> g.exposures().stream())
                .filter(e -> e.target().namespace().equals(namespace)).toList();
    }

    // ---- namespace ------------------------------------------------------------------------

    public Views.NamespaceDetail namespace(String name) {
        Map<String, List<Pod>> members = workloads.get(name);
        if (members == null) {
            throw new NoSuchElementException("There is no namespace " + name + ".");
        }
        List<Views.Workload> list = new ArrayList<>();
        List<Views.Link> links = new ArrayList<>();
        members.forEach((id, pods) -> {
            Pod first = pods.getFirst();
            List<State> in = exposuresInto(name).stream()
                    .filter(e -> e.target().workloadId().equals(id)).map(Exposure::state).toList();
            list.add(new Views.Workload("w:" + id, first.workloadKind(), first.workloadName(),
                    pods.stream().map(p -> new Views.PodInfo(p.name(), p.ready(), p.ips())).toList(),
                    first.ports().stream().map(p -> p.protocol() + " " + p.port()
                            + (p.name() == null ? "" : " (" + p.name() + ")")).toList(),
                    evaluator.restricted(first, Direction.INGRESS), evaluator.restricted(first, Direction.EGRESS),
                    States.combine(pods.stream().map(p -> evaluator.toInternet(p).state()).toList()),
                    in.isEmpty() ? null : States.mostOpen(in),
                    refs(evaluator.policiesFor(first))));
        });
        members.forEach((fromId, from) -> members.forEach((toId, to) -> {
            if (!fromId.equals(toId)) {
                Summary summary = between(from, to);
                if (summary.state() != State.BLOCKED) {
                    links.add(new Views.Link("w:" + fromId, "w:" + toId, summary.state(), summary.ports()));
                }
            }
        }));
        List<Views.ServiceInfo> services = snapshot.services().stream()
                .filter(s -> s.namespace().equals(name))
                .map(s -> new Views.ServiceInfo(s.name(), s.type(),
                        s.ports().stream().map(p -> p.protocol() + " " + p.port() + " to " + p.targetPort()).toList(),
                        backends(s).stream().map(p -> "w:" + p.workloadId()).distinct().toList()))
                .toList();
        List<Views.PolicyRef> policies = snapshot.policies().stream()
                .filter(p -> p.namespace().equals(name))
                .filter(p -> p.kind() != PolicyKind.CALICO_NETWORK_SET)
                .map(p -> new Views.PolicyRef(p.kind().name(), p.namespace(), p.name(), p.kind().label()))
                .toList();
        return new Views.NamespaceDetail(name, list, services, links, external(name, members), policies);
    }

    /** Who outside the namespace can reach each of its workloads, and what each of them can reach. */
    private List<Views.Link> external(String name, Map<String, List<Pod>> members) {
        List<Views.Link> links = new ArrayList<>();
        members.forEach((id, pods) -> {
            String workload = "w:" + id;
            gateways.values().forEach(gateway -> {
                List<Exposure> into = gateway.exposures().stream()
                        .filter(e -> e.target().workloadId().equals(id)).toList();
                if (!into.isEmpty()) {
                    add(links, gateway.id(), workload, exposure(into));
                }
            });
            add(links, workload, "internet", summarise(pods.stream().map(evaluator::toInternet).toList()));
            workloads.forEach((other, theirs) -> {
                if (!other.equals(name) && !theirs.isEmpty()) {
                    List<Pod> representatives = theirs.values().stream().map(List::getFirst).toList();
                    add(links, "ns:" + other, workload, between(representatives, pods));
                    add(links, workload, "ns:" + other, between(pods, representatives));
                }
            });
        });
        return links;
    }

    private static void add(List<Views.Link> links, String from, String to, Summary summary) {
        if (summary.state() != State.BLOCKED) {
            links.add(new Views.Link(from, to, summary.state(), summary.ports()));
        }
    }

    // ---- focus ----------------------------------------------------------------------------

    private record Summary(State state, State visible, String ports) {
    }

    private Summary summarise(List<Outcome> outcomes) {
        State state = States.combine(outcomes.stream().map(Outcome::state).toList());
        State visible = States.combine(outcomes.stream().map(o -> o.visible().state()).toList());
        return new Summary(state, visible, describe(outcomes.stream().map(o -> o.known().open()).toList()));
    }

    private Summary between(List<Pod> from, List<Pod> to) {
        List<Outcome> outcomes = new ArrayList<>();
        from.forEach(f -> to.forEach(t -> outcomes.add(evaluator.between(f, t))));
        return summarise(outcomes);
    }

    private Summary exposure(List<Exposure> exposures) {
        State state = States.mostOpen(exposures.stream().map(Exposure::state).toList());
        State visible = States.mostOpen(exposures.stream()
                .map(e -> e.outcome().visible().stateFor(e.relevant())).toList());
        return new Summary(state, visible, describe(exposures.stream().map(Exposure::relevant).toList()));
    }

    private static String describe(List<PortSet> ports) {
        PortSet union = ports.stream().reduce(PortSet.EMPTY, PortSet::union);
        return union.isEmpty() ? "" : union.describe();
    }

    private static Views.Neighbour neighbour(String id, String type, String name, String namespace, Summary summary) {
        return new Views.Neighbour(id, type, name, namespace, summary.state(),
                summary.visible() == summary.state() ? null : summary.visible(),
                summary.state() == State.BLOCKED ? "" : summary.ports());
    }

    private List<Pod> podsOf(String id) {
        if (id.startsWith("ns:")) {
            Map<String, List<Pod>> members = workloads.get(id.substring(3));
            if (members != null) {
                return members.values().stream().flatMap(List::stream).toList();
            }
        } else if (id.startsWith("w:")) {
            String key = id.substring(2);
            int slash = key.indexOf('/');
            List<Pod> pods = slash < 0 ? null
                    : workloads.getOrDefault(key.substring(0, slash), Map.of()).get(key);
            if (pods != null) {
                return pods;
            }
        }
        throw new NoSuchElementException("That item is no longer in the cluster.");
    }

    public Views.Focus focus(String id) {
        if (id.equals("internet")) {
            return internetFocus();
        }
        if (id.startsWith("gw:")) {
            return gatewayFocus(id);
        }
        List<Pod> pods = podsOf(id);
        boolean whole = id.startsWith("ns:");
        String namespace = whole ? id.substring(3) : pods.getFirst().namespace();
        String name = whole ? namespace : pods.getFirst().workloadName();

        List<Views.Neighbour> inbound = new ArrayList<>();
        List<Views.Neighbour> outbound = new ArrayList<>();
        if (!pods.isEmpty()) {
            gateways.values().forEach(gateway -> {
                List<Exposure> into = gateway.exposures().stream()
                        .filter(e -> pods.contains(e.target())).toList();
                if (!into.isEmpty()) {
                    inbound.add(neighbour(gateway.id(), "gateway", gateway.name(), "", exposure(into)));
                }
            });
            outbound.add(neighbour("internet", "internet", "Internet", "",
                    summarise(pods.stream().map(evaluator::toInternet).toList())));

            workloads.forEach((otherNamespace, members) -> {
                if (whole) {
                    if (otherNamespace.equals(namespace) || members.isEmpty()) {
                        return;
                    }
                    List<Pod> others = members.values().stream().map(List::getFirst).toList();
                    List<Pod> own = workloads.get(namespace).values().stream().map(List::getFirst).toList();
                    inbound.add(neighbour("ns:" + otherNamespace, "namespace", otherNamespace, otherNamespace,
                            between(others, own)));
                    outbound.add(neighbour("ns:" + otherNamespace, "namespace", otherNamespace, otherNamespace,
                            between(own, others)));
                    return;
                }
                members.forEach((otherId, others) -> {
                    if (("w:" + otherId).equals(id)) {
                        return;
                    }
                    String otherName = others.getFirst().workloadName();
                    inbound.add(neighbour("w:" + otherId, "workload", otherName, otherNamespace,
                            between(others, pods)));
                    outbound.add(neighbour("w:" + otherId, "workload", otherName, otherNamespace,
                            between(pods, others)));
                });
            });
        }
        List<RuleRef> policies = whole
                ? pods.stream().flatMap(p -> evaluator.policiesFor(p).stream()).distinct().toList()
                : evaluator.policiesFor(pods.getFirst());
        return new Views.Focus(id, whole ? "namespace" : "workload", name, namespace, sorted(inbound),
                sorted(outbound), refs(policies));
    }

    private Views.Focus internetFocus() {
        List<Views.Neighbour> inbound = new ArrayList<>();
        List<Views.Neighbour> outbound = new ArrayList<>();
        workloads.forEach((namespace, members) -> members.forEach((id, pods) -> inbound.add(neighbour("w:" + id,
                "workload", pods.getFirst().workloadName(), namespace,
                summarise(pods.stream().map(evaluator::toInternet).toList())))));
        gateways.values().forEach(gateway -> outbound.add(neighbour(gateway.id(), "gateway", gateway.name(), "",
                new Summary(State.ALLOWED, State.ALLOWED, ""))));
        return new Views.Focus("internet", "internet", "Internet", "", sorted(inbound), sorted(outbound), List.of());
    }

    private Views.Focus gatewayFocus(String id) {
        GatewayNode gateway = gateways.get(id);
        if (gateway == null) {
            throw new NoSuchElementException("That gateway is no longer in the cluster.");
        }
        List<Views.Neighbour> outbound = new ArrayList<>();
        gateway.exposures().stream()
                .collect(Collectors.groupingBy(e -> e.target().workloadId(), TreeMap::new, Collectors.toList()))
                .forEach((workload, into) -> outbound.add(neighbour("w:" + workload, "workload",
                        into.getFirst().target().workloadName(), into.getFirst().target().namespace(),
                        exposure(into))));
        return new Views.Focus(id, "gateway", gateway.name(), "",
                List.of(new Views.Neighbour("internet", "internet", "Internet", "", State.ALLOWED, null, "")),
                sorted(outbound), List.of());
    }

    private static List<Views.Neighbour> sorted(List<Views.Neighbour> neighbours) {
        neighbours.sort(Comparator.comparing(Views.Neighbour::state)
                .thenComparing(Views.Neighbour::namespace)
                .thenComparing(Views.Neighbour::name));
        return neighbours;
    }

    private static List<Views.PolicyRef> refs(List<RuleRef> refs) {
        return refs.stream()
                .map(r -> new Views.PolicyRef(r.kind().name(), r.namespace(), r.name(), r.kind().label()))
                .distinct().toList();
    }

    // ---- explanation ----------------------------------------------------------------------

    private record Sample(Outcome outcome, PortSet relevant, Pod from, Pod to) {
        State state() {
            return outcome.known().stateFor(relevant);
        }
    }

    /**
     * Explains one connection. Where an end has several pods or a namespace is named, the most open
     * pair stands for it, and the notes say how the others differ.
     */
    public Views.Explanation explain(String from, String to) {
        List<Sample> samples = new ArrayList<>();
        List<String> notes = new ArrayList<>();
        if (from.startsWith("gw:") || (from.equals("internet") && !to.startsWith("gw:"))) {
            List<Pod> targets = podsOf(to);
            gateways.values().stream()
                    .filter(g -> from.equals("internet") || g.id().equals(from))
                    .flatMap(g -> g.exposures().stream())
                    .filter(e -> targets.contains(e.target()))
                    .forEach(e -> samples.add(new Sample(e.outcome(), e.relevant(), null, e.target())));
            if (samples.isEmpty()) {
                notes.add("No Ingress, Route, Gateway or external service leads here, so nothing outside the "
                        + "cluster has a way in. The result shows what policy would permit if one did.");
                targets.forEach(t -> samples.add(
                        new Sample(evaluator.fromInternet(t), PortSet.TCP_UDP, null, t)));
            }
        } else if (from.equals("internet")) {
            notes.add("This gateway is published outside the cluster. Napoli does not see cloud or "
                    + "network firewalls in front of it.");
        } else if (to.equals("internet")) {
            podsOf(from).forEach(p -> samples.add(new Sample(evaluator.toInternet(p), PortSet.TCP_UDP, p, null)));
        } else {
            List<Pod> sources = podsOf(from);
            List<Pod> targets = podsOf(to);
            sources.forEach(s -> targets.forEach(t -> samples.add(
                    new Sample(evaluator.between(s, t), PortSet.TCP_UDP, s, t))));
        }

        if (samples.isEmpty()) {
            return new Views.Explanation(from, to, from.equals("internet") ? State.ALLOWED : State.BLOCKED, null,
                    "", "", "", "", null, null, notes);
        }
        State open = States.mostOpen(samples.stream().map(Sample::state).toList());
        Sample sample = samples.stream().filter(s -> s.state() == open).findFirst().orElseThrow();
        State combined = States.combine(samples.stream().map(Sample::state).toList());
        if (samples.stream().map(Sample::state).distinct().count() > 1) {
            notes.add("Not every pod pair behaves the same. This explains the most open one.");
        }
        notes.add("This is what policy permits, not traffic that was observed.");

        Outcome outcome = sample.outcome();
        Outcome.Ports ports = outcome.known();
        State visible = outcome.visible().stateFor(sample.relevant());
        return new Views.Explanation(from, to, combined, visible == sample.state() ? null : visible,
                text(ports.allowed().intersect(sample.relevant())),
                text(ports.limited().intersect(sample.relevant())),
                text(ports.blocked().intersect(sample.relevant())),
                text(ports.unknown().intersect(sample.relevant())),
                side(sample.from(), outcome, Direction.EGRESS),
                side(sample.to(), outcome, Direction.INGRESS),
                notes);
    }

    private static String text(PortSet ports) {
        return ports.isEmpty() ? "" : ports.describe();
    }

    private static Views.Side side(Pod pod, Outcome outcome, Direction direction) {
        if (pod == null) {
            return null;
        }
        List<Reason> reasons = outcome.reasons().stream().filter(r -> r.direction() == direction).toList();
        boolean unknown = reasons.stream().anyMatch(r -> r.effect() == Reason.Effect.UNKNOWN);
        boolean denies = reasons.stream().anyMatch(r -> r.effect() == Reason.Effect.DENY);
        boolean allows = reasons.stream().anyMatch(r -> r.effect() == Reason.Effect.ALLOW);
        boolean limits = reasons.stream().anyMatch(r -> r.effect() == Reason.Effect.LIMIT);
        State state = unknown ? State.UNKNOWN
                : limits || (denies && allows) ? State.LIMITED : denies ? State.BLOCKED : State.ALLOWED;
        List<Views.Line> lines = reasons.stream().map(r -> {
            RuleRef rule = r.rule();
            return new Views.Line(r.effect().name(), r.ports().describe(), r.text(),
                    rule == null ? null : new Views.PolicyRef(rule.kind().name(), rule.namespace(), rule.name(),
                            rule.kind().label()),
                    rule == null ? "" : rule.rule());
        }).distinct().toList();
        return new Views.Side("w:" + pod.workloadId(), pod.name(), state, lines);
    }

    // ---- policy source --------------------------------------------------------------------

    public PolicyObject policy(PolicyKind kind, String namespace, String name) {
        return snapshot.policies().stream()
                .filter(p -> p.kind() == kind && p.namespace().equals(namespace) && p.name().equals(name))
                .findFirst()
                .orElseThrow(() -> new NoSuchElementException("That policy is no longer in the cluster."));
    }
}
