package tech.wenisch.napoli.policy;

import tech.wenisch.napoli.model.ClusterSnapshot;
import tech.wenisch.napoli.model.Cni;
import tech.wenisch.napoli.model.Namespace;
import tech.wenisch.napoli.model.Pod;
import tech.wenisch.napoli.model.PolicyKind;
import tech.wenisch.napoli.model.PolicyObject;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

/**
 * Answers what the cluster's policies permit. It only reads the snapshot; it never contacts a
 * cluster, so it says what is permitted and not what traffic has been observed.
 *
 * <p>Rules are applied in the order the network plugins use: the cluster-wide admin tier, then the
 * namespaced policies (additive for Kubernetes and Cilium, ordered tiers for Calico), then the
 * cluster-wide baseline tier, and for traffic leaving the cluster also the egress firewall.
 */
public final class PolicyEvaluator {

    private record Tier(String name, double order, boolean defaultDeny) {
    }

    /** One member of a Calico tier; Kubernetes policies sit in the default tier at order 1000. */
    private record TierMember(double order, String name, CalicoRules calico, NetworkPolicyRules kubernetes) {
    }

    private record Identity(String namespace, Map<String, String> labels, String serviceAccount, boolean hostNetwork,
                            List<?> ports, List<String> ips) {
    }

    private record Pair(Identity from, Identity to) {
    }

    private final ClusterSnapshot snapshot;
    private final Map<String, List<NetworkPolicyRules>> networkPolicies = new LinkedHashMap<>();
    private final List<ClusterTierRules> adminTier = new ArrayList<>();
    private final List<ClusterTierRules> baselineTier = new ArrayList<>();
    private final List<CiliumRules> cilium = new ArrayList<>();
    private final List<CalicoRules> calico = new ArrayList<>();
    private final List<Tier> calicoTiers = new ArrayList<>();
    private final Map<String, List<PolicyObject>> egressFirewalls = new LinkedHashMap<>();
    private final boolean useCalico;
    private final boolean useCilium;
    private final boolean bothPlugins;
    private final boolean addressRules;
    private final List<IpRange> internet;

    private final Map<Pair, Outcome> between = new ConcurrentHashMap<>();
    private final Map<Identity, Outcome> toInternet = new ConcurrentHashMap<>();
    private final Map<Identity, Outcome> fromInternet = new ConcurrentHashMap<>();

    public PolicyEvaluator(ClusterSnapshot snapshot, Collection<String> internalCidrs) {
        this.snapshot = snapshot;

        for (PolicyObject policy : snapshot.policies(PolicyKind.NETWORK_POLICY)) {
            networkPolicies.computeIfAbsent(policy.namespace(), n -> new ArrayList<>())
                    .add(new NetworkPolicyRules(policy));
        }
        for (PolicyKind kind : List.of(PolicyKind.ADMIN_NETWORK_POLICY, PolicyKind.BASELINE_ADMIN_NETWORK_POLICY,
                PolicyKind.CLUSTER_NETWORK_POLICY)) {
            for (PolicyObject policy : snapshot.policies(kind)) {
                ClusterTierRules rules = new ClusterTierRules(policy);
                (rules.baseline() ? baselineTier : adminTier).add(rules);
            }
        }
        Comparator<ClusterTierRules> precedence =
                Comparator.comparingInt(ClusterTierRules::priority).thenComparing(ClusterTierRules::name);
        adminTier.sort(precedence);
        baselineTier.sort(precedence);

        for (PolicyKind kind : List.of(PolicyKind.CILIUM_NETWORK_POLICY,
                PolicyKind.CILIUM_CLUSTERWIDE_NETWORK_POLICY)) {
            snapshot.policies(kind).forEach(p -> cilium.addAll(CiliumRules.of(p, snapshot.services())));
        }

        List<PolicyObject> networkSets = new ArrayList<>(snapshot.policies(PolicyKind.CALICO_NETWORK_SET));
        networkSets.addAll(snapshot.policies(PolicyKind.CALICO_GLOBAL_NETWORK_SET));
        for (PolicyKind kind : List.of(PolicyKind.CALICO_NETWORK_POLICY, PolicyKind.CALICO_GLOBAL_NETWORK_POLICY)) {
            snapshot.policies(kind).forEach(p -> calico.add(new CalicoRules(p, networkSets)));
        }
        buildCalicoTiers();

        for (PolicyObject firewall : snapshot.policies(PolicyKind.EGRESS_FIREWALL)) {
            egressFirewalls.computeIfAbsent(firewall.namespace(), n -> new ArrayList<>()).add(firewall);
        }

        // Objects left behind by a plugin that is no longer installed are not enforced.
        this.useCalico = snapshot.cni() == Cni.CALICO || (snapshot.cni() != Cni.CILIUM && !calico.isEmpty());
        this.useCilium = snapshot.cni() != Cni.CALICO;
        this.bothPlugins = useCalico && useCilium && !cilium.isEmpty();

        List<IpRange> boundaries = new ArrayList<>();
        snapshot.policies().forEach(p -> collectRanges(p.manifest().path("spec"), boundaries));
        snapshot.policies().forEach(p -> collectRanges(p.manifest().path("specs"), boundaries));
        this.addressRules = !boundaries.isEmpty();
        boolean dualStack = snapshot.pods().stream().anyMatch(p -> p.ips().stream().anyMatch(ip -> ip.contains(":")));
        this.internet = InternetSpace.pieces(internalCidrs, boundaries, dualStack);
    }

    private static void collectRanges(JsonNode node, List<IpRange> target) {
        if (node.isString()) {
            IpRange range = IpRange.parse(node.asString());
            if (range != null) {
                target.add(range);
            }
            return;
        }
        for (JsonNode child : node) {
            collectRanges(child, target);
        }
    }

    private void buildCalicoTiers() {
        Set<String> handledElsewhere =
                Set.of("kube-admin", "kube-baseline", "adminnetworkpolicy", "baselineadminnetworkpolicy");
        Map<String, Tier> tiers = new LinkedHashMap<>();
        tiers.put("default", new Tier("default", 1_000_000, true));
        for (PolicyObject tier : snapshot.policies(PolicyKind.CALICO_TIER)) {
            JsonNode spec = tier.manifest().path("spec");
            tiers.put(tier.name(), new Tier(tier.name(),
                    spec.path("order").asDouble(tier.name().equals("default") ? 1_000_000 : Double.MAX_VALUE),
                    !spec.path("defaultAction").asString("Deny").equals("Pass")));
        }
        calico.forEach(p -> tiers.putIfAbsent(p.tier(), new Tier(p.tier(), Double.MAX_VALUE, true)));
        handledElsewhere.forEach(tiers::remove);
        calicoTiers.addAll(tiers.values());
        calicoTiers.sort(Comparator.comparingDouble(Tier::order).thenComparing(Tier::name));
    }

    public ClusterSnapshot snapshot() {
        return snapshot;
    }

    /** Whether the source may send and the destination may receive. */
    public Outcome between(Pod from, Pod to) {
        return between.computeIfAbsent(new Pair(identity(from), identity(to)), key ->
                egress(from, new Peer.PodPeer(to, namespace(to)))
                        .and(ingress(to, new Peer.PodPeer(from, namespace(from)))));
    }

    /** What the pod may open towards public addresses. */
    public Outcome toInternet(Pod from) {
        return toInternet.computeIfAbsent(identity(from), key ->
                Outcome.across(internet.stream().map(r -> egress(from, new Peer.ExternalPeer(r))).toList()));
    }

    /** What the pod accepts from public addresses that reach it with their address unchanged. */
    public Outcome fromInternet(Pod to) {
        return fromInternet.computeIfAbsent(identity(to), key ->
                Outcome.across(internet.stream().map(r -> ingress(to, new Peer.ExternalPeer(r))).toList()));
    }

    /** What the pod accepts from a sender that cannot be identified. */
    public Outcome fromUnidentified(Pod to) {
        return ingress(to, new Peer.UnidentifiedPeer());
    }

    public Outcome egress(Pod subject, Peer destination) {
        return side(Direction.EGRESS, subject, destination);
    }

    public Outcome ingress(Pod subject, Peer source) {
        return side(Direction.INGRESS, subject, source);
    }

    private Namespace namespace(Pod pod) {
        return snapshot.namespaces().get(pod.namespace());
    }

    private Identity identity(Pod pod) {
        return new Identity(pod.namespace(), pod.labels(), pod.serviceAccount(), pod.hostNetwork(), pod.ports(),
                addressRules ? pod.ips() : List.of());
    }

    private Outcome side(Direction direction, Pod subject, Peer peer) {
        if (subject.hostNetwork()) {
            return Outcome.of(Outcome.Ports.UNKNOWN, List.of(new Reason(direction, Reason.Effect.UNKNOWN, PortSet.ALL,
                    null, subject.name() + " uses the host network, so pod policies may not apply to it")));
        }
        Flow flow = new Flow(direction, subject, namespace(subject), peer, snapshot.cni());
        Decisions decisions = switch (peer) {
            case Peer.PodPeer other when other.pod().hostNetwork() -> new Decisions(direction,
                    "may or may not cover " + other.pod().name() + ", which uses the host network");
            case Peer.UnidentifiedPeer ignored -> new Decisions(direction,
                    "may or may not cover the sender, which cannot be identified");
            default -> new Decisions(direction);
        };

        decisions.ordered(adminTier.stream().flatMap(t -> t.hits(flow).stream()).toList());
        if (useCalico) {
            calicoTiers(flow, decisions);
        }
        if (!useCalico || bothPlugins) {
            additivePolicies(flow, decisions);
        }
        decisions.ordered(baselineTier.stream().flatMap(t -> t.hits(flow).stream()).toList());
        Outcome outcome = decisions.finish("no policy restricts it");

        if (direction == Direction.EGRESS && peer instanceof Peer.ExternalPeer) {
            List<PolicyObject> firewalls = egressFirewalls.getOrDefault(subject.namespace(), List.of());
            if (!firewalls.isEmpty()) {
                Decisions firewall = new Decisions(direction);
                firewall.ordered(firewalls.stream()
                        .flatMap(f -> EgressFirewallRules.hits(f, flow).stream()).toList());
                outcome = outcome.and(firewall.finish("no egress firewall rule matches"));
            }
        }

        List<PolicyKind> hidden = snapshot.coverage().unreadableFor(subject.namespace()).stream()
                .filter(k -> direction == Direction.EGRESS || k != PolicyKind.EGRESS_FIREWALL)
                .toList();
        if (!hidden.isEmpty()) {
            outcome = outcome.withHidden(new Reason(direction, Reason.Effect.UNKNOWN, PortSet.ALL, null,
                    "you cannot read " + hidden.stream().map(PolicyKind::label).collect(Collectors.joining(", "))
                            + ", which may apply to " + subject.namespace()));
        }
        if (bothPlugins) {
            outcome = outcome.withHidden(new Reason(direction, Reason.Effect.UNKNOWN, PortSet.ALL, null,
                    "both Calico and Cilium policies exist and Napoli cannot tell which plugin enforces them"));
        }
        return outcome;
    }

    /** Kubernetes and Cilium policies: allows add up, Cilium denies win, selection isolates. */
    private void additivePolicies(Flow flow, Decisions decisions) {
        List<NetworkPolicyRules> selected = networkPolicies
                .getOrDefault(flow.subject().namespace(), List.of()).stream()
                .filter(p -> p.isolates(flow)).toList();
        List<CiliumRules> ciliumSelected = useCilium
                ? cilium.stream().filter(c -> c.selects(flow)).toList() : List.of();

        List<RuleHit> ciliumHits = ciliumSelected.stream().flatMap(c -> c.hits(flow).stream()).toList();
        for (RuleHit hit : ciliumHits) {
            if (hit.action() == RuleHit.Action.DENY) {
                if (hit.match() == Match.FULL) {
                    decisions.deny(hit.ports(), hit.rule(), "denies");
                } else {
                    decisions.note(hit, hit.ports());
                }
            }
        }

        List<RuleHit> allows = new ArrayList<>(selected.stream().flatMap(p -> p.hits(flow).stream()).toList());
        ciliumHits.stream().filter(h -> h.action() == RuleHit.Action.ALLOW).forEach(allows::add);
        allows.stream().filter(h -> h.match() == Match.FULL)
                .forEach(h -> decisions.allow(h.ports(), h.rule(), "allows"));
        allows.stream().filter(h -> h.match() != Match.FULL)
                .forEach(h -> decisions.note(h, h.ports()));

        List<RuleRef> isolating = new ArrayList<>();
        selected.forEach(p -> isolating.add(p.ref("")));
        ciliumSelected.stream().filter(c -> c.isolates(flow.direction())).forEach(c -> isolating.add(c.ref("")));
        if (!isolating.isEmpty()) {
            String names = isolating.stream().map(RuleRef::name).distinct().collect(Collectors.joining(", "));
            decisions.deny(decisions.undecided(), isolating.size() == 1 ? isolating.getFirst() : null,
                    "isolated by " + names + " and no rule allows it");
        }
    }

    private void calicoTiers(Flow flow, Decisions decisions) {
        for (Tier tier : calicoTiers) {
            List<TierMember> members = new ArrayList<>();
            calico.stream().filter(p -> p.tier().equals(tier.name()))
                    .forEach(p -> members.add(new TierMember(p.order(), p.name(), p, null)));
            if (tier.name().equals("default")) {
                networkPolicies.getOrDefault(flow.subject().namespace(), List.of()).stream()
                        .filter(p -> p.isolates(flow))
                        .forEach(p -> members.add(new TierMember(1000, p.name(), null, p)));
            }
            members.sort(Comparator.comparingDouble(TierMember::order).thenComparing(TierMember::name));

            List<RuleHit> hits = new ArrayList<>();
            List<RuleRef> selecting = new ArrayList<>();
            List<RuleRef> maybeSelecting = new ArrayList<>();
            for (TierMember member : members) {
                if (member.kubernetes() != null) {
                    hits.addAll(member.kubernetes().hits(flow));
                    selecting.add(member.kubernetes().ref(""));
                    continue;
                }
                Match match = member.calico().selects(flow);
                if (match == Match.NONE) {
                    continue;
                }
                hits.addAll(member.calico().hits(flow, match));
                (match == Match.FULL ? selecting : maybeSelecting).add(member.calico().ref(""));
            }
            decisions.ordered(hits);

            if (!tier.defaultDeny()) {
                continue;
            }
            PortSet remaining = decisions.undecided().minus(decisions.lastPassed());
            if (!selecting.isEmpty()) {
                decisions.deny(remaining, selecting.size() == 1 ? selecting.getFirst() : null,
                        "no rule in the " + tier.name() + " tier allows it");
            } else if (!maybeSelecting.isEmpty()) {
                decisions.note(new RuleHit(RuleHit.Action.DENY, Match.UNKNOWN, remaining, maybeSelecting.getFirst()),
                        remaining);
            }
        }
    }

    /** Whether policies restrict the pod in this direction at all, whoever the other end is. */
    public boolean restricted(Pod pod, Direction direction) {
        if (pod.hostNetwork()) {
            return false;
        }
        Flow flow = new Flow(direction, pod, namespace(pod), new Peer.UnidentifiedPeer(), snapshot.cni());
        boolean kubernetes = networkPolicies.getOrDefault(pod.namespace(), List.of()).stream()
                .anyMatch(p -> p.isolates(flow));
        boolean viaCilium = useCilium && cilium.stream().anyMatch(c -> c.selects(flow) && c.isolates(direction));
        boolean viaCalico = useCalico && calico.stream().anyMatch(c -> c.selects(flow) == Match.FULL);
        boolean viaCluster = java.util.stream.Stream.concat(adminTier.stream(), baselineTier.stream())
                .anyMatch(t -> t.hits(flow).stream().anyMatch(h -> h.action() == RuleHit.Action.DENY));
        boolean viaFirewall = direction == Direction.EGRESS && egressFirewalls.containsKey(pod.namespace());
        return kubernetes || viaCilium || viaCalico || viaCluster || viaFirewall;
    }

    /** The policies that select the pod, in either direction. */
    public List<RuleRef> policiesFor(Pod pod) {
        List<RuleRef> result = new ArrayList<>();
        for (Direction direction : Direction.values()) {
            Flow flow = new Flow(direction, pod, namespace(pod), new Peer.UnidentifiedPeer(), snapshot.cni());
            adminTier.stream().forEach(t -> t.hits(flow).forEach(h -> result.add(policyOnly(h.rule()))));
            networkPolicies.getOrDefault(pod.namespace(), List.of()).stream()
                    .filter(p -> p.isolates(flow)).forEach(p -> result.add(p.ref("")));
            if (useCilium) {
                cilium.stream().filter(c -> c.selects(flow)).forEach(c -> result.add(c.ref("")));
            }
            if (useCalico) {
                calico.stream().filter(c -> c.selects(flow) != Match.NONE).forEach(c -> result.add(c.ref("")));
            }
            baselineTier.stream().forEach(t -> t.hits(flow).forEach(h -> result.add(policyOnly(h.rule()))));
        }
        egressFirewalls.getOrDefault(pod.namespace(), List.of()).forEach(f -> result.add(
                new RuleRef(PolicyKind.EGRESS_FIREWALL, f.namespace(), f.name(), "")));
        return result.stream().distinct().toList();
    }

    private static RuleRef policyOnly(RuleRef ref) {
        return new RuleRef(ref.kind(), ref.namespace(), ref.name(), "");
    }
}
