package tech.wenisch.napoli.policy;

import tech.wenisch.napoli.model.Namespace;
import tech.wenisch.napoli.model.Pod;
import tech.wenisch.napoli.model.PolicyKind;
import tech.wenisch.napoli.model.PolicyObject;
import tech.wenisch.napoli.model.Protocol;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

/** A Calico NetworkPolicy or GlobalNetworkPolicy: ordered Allow, Deny, Log and Pass rules within a tier. */
final class CalicoRules {

    private final PolicyObject policy;
    private final JsonNode spec;
    private final List<PolicyObject> networkSets;

    CalicoRules(PolicyObject policy, List<PolicyObject> networkSets) {
        this.policy = policy;
        this.spec = policy.manifest().path("spec");
        this.networkSets = networkSets;
    }

    String tier() {
        return spec.path("tier").asString("default");
    }

    double order() {
        return spec.path("order").asDouble(Double.MAX_VALUE);
    }

    String name() {
        return policy.name();
    }

    private boolean global() {
        return policy.kind() == PolicyKind.CALICO_GLOBAL_NETWORK_POLICY;
    }

    RuleRef ref(String rule) {
        return new RuleRef(policy.kind(), policy.namespace(), policy.name(), rule);
    }

    Match selects(Flow flow) {
        // Policies for node interfaces do not govern pods.
        if (spec.path("preDNAT").asBoolean(false) || spec.path("doNotTrack").asBoolean(false)) {
            return Match.NONE;
        }
        if (!global() && !policy.namespace().equals(flow.subject().namespace())) {
            return Match.NONE;
        }
        if (!appliesTo(flow.direction())) {
            return Match.NONE;
        }
        Match match = match(spec.path("selector").asString(""), podLabels(flow.subject()));
        if (global() && spec.has("namespaceSelector")) {
            match = match.and(match(spec.path("namespaceSelector").asString(""), namespaceLabels(flow.namespace())));
        }
        if (spec.has("serviceAccountSelector")) {
            match = match.and(Match.UNKNOWN);
        }
        return match;
    }

    private boolean appliesTo(Direction direction) {
        String wanted = direction == Direction.INGRESS ? "Ingress" : "Egress";
        JsonNode types = spec.path("types");
        if (types.isArray() && !types.isEmpty()) {
            for (JsonNode type : types) {
                if (type.asString("").equals(wanted)) {
                    return true;
                }
            }
            return false;
        }
        boolean ingress = spec.has("ingress");
        boolean egress = spec.has("egress");
        return direction == Direction.INGRESS ? ingress || !egress : egress;
    }

    List<RuleHit> hits(Flow flow, Match subject) {
        boolean ingress = flow.direction() == Direction.INGRESS;
        List<RuleHit> hits = new ArrayList<>();
        int index = 0;
        for (JsonNode rule : spec.path(ingress ? "ingress" : "egress")) {
            index++;
            RuleHit.Action action = switch (rule.path("action").asString("")) {
                case "Allow" -> RuleHit.Action.ALLOW;
                case "Deny" -> RuleHit.Action.DENY;
                case "Pass" -> RuleHit.Action.PASS;
                default -> null; // Log decides nothing
            };
            if (action == null) {
                continue;
            }
            JsonNode source = rule.path("source");
            JsonNode destination = rule.path("destination");
            JsonNode peerSide = ingress ? source : destination;
            JsonNode subjectSide = ingress ? destination : source;

            Match match = subject
                    .and(entity(peerSide, flow, flow.peer()))
                    .and(subjectRestriction(subjectSide, flow));
            if (rule.has("http") && action == RuleHit.Action.ALLOW) {
                match = match.and(Match.PARTIAL);
            }
            if (rule.has("ipVersion") && flow.peer() instanceof Peer.ExternalPeer external
                    && external.range().v6() != (rule.path("ipVersion").asInt() == 6)) {
                match = Match.NONE;
            }
            if (match == Match.NONE) {
                continue;
            }
            PortSet ports = ports(rule, destination, flow);
            if (source.has("ports") || source.has("notPorts")) {
                match = match.and(Match.PARTIAL); // restricted by the client's port
            }
            if (!ports.isEmpty()) {
                String label = (ingress ? "ingress" : "egress") + " rule " + index;
                hits.add(new RuleHit(action, match, ports, ref(label)));
            }
        }
        return hits;
    }

    private PortSet ports(JsonNode rule, JsonNode destination, Flow flow) {
        PortSet protocols = PortSet.ALL;
        JsonNode protocol = rule.path("protocol");
        if (!protocol.isMissingNode()) {
            Protocol parsed = Protocol.parse(protocol.asString());
            protocols = parsed == null ? PortSet.EMPTY : PortSet.protocol(parsed);
        }
        if (rule.has("notProtocol")) {
            Protocol excluded = Protocol.parse(rule.path("notProtocol").asString());
            if (excluded != null) {
                protocols = protocols.minus(PortSet.protocol(excluded));
            }
        }
        if (destination.has("ports")) {
            protocols = protocols.intersect(numbered(destination.path("ports"), flow));
        }
        if (destination.has("notPorts")) {
            protocols = protocols.minus(numbered(destination.path("notPorts"), flow));
        }
        return protocols;
    }

    private static PortSet numbered(JsonNode ports, Flow flow) {
        PortSet result = PortSet.EMPTY;
        for (JsonNode port : ports) {
            String value = port.asString();
            for (Protocol protocol : Protocol.values()) {
                if (value.matches("\\d+")) {
                    result = result.union(PortSet.of(protocol, Integer.parseInt(value)));
                } else if (value.matches("\\d+:\\d+")) {
                    String[] bounds = value.split(":");
                    result = result.union(PortSet.range(protocol, Integer.parseInt(bounds[0]),
                            Integer.parseInt(bounds[1])));
                } else {
                    result = result.union(flow.namedPort(value, protocol));
                }
            }
        }
        return result;
    }

    /** Criteria in a rule that narrow which of the selected pods it covers. */
    private Match subjectRestriction(JsonNode side, Flow flow) {
        if (!(side.has("selector") || side.has("notSelector") || side.has("nets") || side.has("notNets")
                || side.has("serviceAccounts") || side.has("namespaceSelector"))) {
            return Match.FULL;
        }
        return entity(side, flow, new Peer.PodPeer(flow.subject(), flow.namespace()));
    }

    private Match entity(JsonNode entity, Flow flow, Peer peer) {
        boolean bySelector = entity.has("selector") || entity.has("namespaceSelector");
        return switch (peer) {
            case Peer.UnidentifiedPeer ignored -> bySelector || entity.has("nets") || entity.has("notNets")
                    || entity.has("serviceAccounts") || entity.has("services") || entity.has("domains")
                    ? Match.UNKNOWN : Match.FULL;
            case Peer.ExternalPeer external -> external(entity, external.range(), bySelector);
            case Peer.PodPeer pod -> pod(entity, pod, bySelector);
        };
    }

    private Match external(JsonNode entity, IpRange range, boolean bySelector) {
        if (entity.has("serviceAccounts") || entity.has("services")) {
            return Match.NONE;
        }
        Match match = Match.FULL;
        if (bySelector) {
            match = match.and(Match.of(inNetworkSet(entity, range)));
        }
        if (entity.has("nets")) {
            match = match.and(Match.of(inNets(entity.path("nets"), range)));
        }
        if (entity.has("notNets") && inNets(entity.path("notNets"), range)) {
            return Match.NONE;
        }
        if (entity.has("domains")) {
            match = match.and(Match.PARTIAL);
        }
        return match;
    }

    private Match pod(JsonNode entity, Peer.PodPeer peer, boolean bySelector) {
        Pod pod = peer.pod();
        Match match = Match.FULL;
        String namespaceSelector = entity.path("namespaceSelector").asString("");
        if (entity.has("namespaceSelector")) {
            if (namespaceSelector.contains("global()")) {
                return Match.NONE;
            }
            match = peer.namespace().labelsKnown()
                    ? match(namespaceSelector, namespaceLabels(peer.namespace())) : Match.UNKNOWN;
        } else if ((bySelector || entity.has("notSelector")) && !global()) {
            match = Match.of(pod.namespace().equals(policy.namespace()));
        }
        if (entity.has("selector")) {
            match = match.and(match(entity.path("selector").asString(""), podLabels(pod)));
        }
        if (entity.has("notSelector")) {
            Match excluded = match(entity.path("notSelector").asString(""), podLabels(pod));
            match = match.and(excluded == Match.FULL ? Match.NONE
                    : excluded == Match.NONE ? Match.FULL : Match.UNKNOWN);
        }
        if (entity.has("nets")) {
            match = match.and(Match.of(pod.ips().stream().anyMatch(ip -> inNets(entity.path("nets"), IpRange.parse(ip)))));
        }
        if (entity.has("notNets") && pod.ips().stream().anyMatch(ip -> inNets(entity.path("notNets"), IpRange.parse(ip)))) {
            return Match.NONE;
        }
        JsonNode accounts = entity.path("serviceAccounts");
        if (accounts.has("names")) {
            boolean listed = false;
            for (JsonNode name : accounts.path("names")) {
                listed |= name.asString("").equals(pod.serviceAccount());
            }
            match = match.and(Match.of(listed));
        }
        if (accounts.has("selector") || entity.has("services")) {
            match = match.and(Match.UNKNOWN);
        }
        if (entity.has("domains")) {
            return Match.NONE;
        }
        return match;
    }

    private boolean inNetworkSet(JsonNode entity, IpRange range) {
        Predicate<Map<String, String>> selector = CalicoSelector.parse(entity.path("selector").asString(""));
        if (selector == null) {
            return false;
        }
        boolean globalOnly = entity.path("namespaceSelector").asString("").contains("global()");
        for (PolicyObject set : networkSets) {
            boolean globalSet = set.kind() == PolicyKind.CALICO_GLOBAL_NETWORK_SET;
            boolean inScope = entity.has("namespaceSelector")
                    ? (globalOnly ? globalSet : !globalSet)
                    : (global() || set.namespace().equals(policy.namespace()) || globalSet && global());
            if (!inScope) {
                continue;
            }
            Map<String, String> labels = new HashMap<>();
            for (var label : set.manifest().path("metadata").path("labels").properties()) {
                labels.put(label.getKey(), label.getValue().asString(""));
            }
            if (selector.test(labels) && inNets(set.manifest().path("spec").path("nets"), range)) {
                return true;
            }
        }
        return false;
    }

    private static boolean inNets(JsonNode nets, IpRange range) {
        if (range == null) {
            return false;
        }
        for (JsonNode net : nets) {
            IpRange cidr = IpRange.parse(net.asString(""));
            if (cidr != null && cidr.contains(range)) {
                return true;
            }
        }
        return false;
    }

    private static Match match(String expression, Map<String, String> labels) {
        Predicate<Map<String, String>> selector = CalicoSelector.parse(expression);
        return selector == null ? Match.UNKNOWN : Match.of(selector.test(labels));
    }

    private static Map<String, String> podLabels(Pod pod) {
        Map<String, String> labels = new HashMap<>(pod.labels());
        labels.put("projectcalico.org/namespace", pod.namespace());
        labels.put("projectcalico.org/orchestrator", "k8s");
        labels.put("projectcalico.org/serviceaccount", pod.serviceAccount());
        return labels;
    }

    private static Map<String, String> namespaceLabels(Namespace namespace) {
        Map<String, String> labels = new HashMap<>(namespace.labels());
        labels.put("projectcalico.org/name", namespace.name());
        return labels;
    }
}
