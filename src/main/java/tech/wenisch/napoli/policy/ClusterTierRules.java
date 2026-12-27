package tech.wenisch.napoli.policy;

import tech.wenisch.napoli.model.PolicyKind;
import tech.wenisch.napoli.model.PolicyObject;
import tech.wenisch.napoli.model.Protocol;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;

/**
 * The cluster-wide tiers of the network policy API: AdminNetworkPolicy and
 * BaselineAdminNetworkPolicy, and their successor ClusterNetworkPolicy.
 */
final class ClusterTierRules {

    private final PolicyObject policy;
    private final JsonNode spec;
    private final boolean baseline;
    private final int priority;

    ClusterTierRules(PolicyObject policy) {
        this.policy = policy;
        this.spec = policy.manifest().path("spec");
        this.baseline = policy.kind() == PolicyKind.BASELINE_ADMIN_NETWORK_POLICY
                || spec.path("tier").asString("").equals("Baseline");
        this.priority = policy.kind() == PolicyKind.BASELINE_ADMIN_NETWORK_POLICY
                ? Integer.MAX_VALUE : spec.path("priority").asInt(0);
    }

    boolean baseline() {
        return baseline;
    }

    int priority() {
        return priority;
    }

    String name() {
        return policy.name();
    }

    private Match selects(Flow flow) {
        JsonNode subject = spec.path("subject");
        if (subject.has("namespaces")) {
            return Selectors.matchesNamespace(subject.path("namespaces"), flow.namespace());
        }
        JsonNode pods = subject.path("pods");
        if (!pods.isObject()) {
            return Match.NONE;
        }
        return Selectors.matchesNamespace(pods.path("namespaceSelector"), flow.namespace())
                .and(Match.of(Selectors.matches(pods.path("podSelector"), flow.subject().labels())));
    }

    List<RuleHit> hits(Flow flow) {
        Match subject = selects(flow);
        if (subject == Match.NONE) {
            return List.of();
        }
        boolean ingress = flow.direction() == Direction.INGRESS;
        List<RuleHit> hits = new ArrayList<>();
        int index = 0;
        for (JsonNode rule : spec.path(ingress ? "ingress" : "egress")) {
            index++;
            Match match = Match.NONE;
            for (JsonNode peer : rule.path(ingress ? "from" : "to")) {
                match = match.or(matchPeer(peer, flow));
            }
            match = match.and(subject);
            if (match == Match.NONE) {
                continue;
            }
            RuleHit.Action action = switch (rule.path("action").asString("")) {
                case "Allow", "Accept" -> RuleHit.Action.ALLOW;
                case "Deny" -> RuleHit.Action.DENY;
                case "Pass" -> RuleHit.Action.PASS;
                default -> null;
            };
            if (action == null) {
                continue;
            }
            String name = rule.path("name").asString("");
            hits.add(new RuleHit(action, match,
                    rule.has("protocols") ? protocols(rule.path("protocols"), flow) : ports(rule.path("ports"), flow),
                    new RuleRef(policy.kind(), "", policy.name(),
                            name.isEmpty() ? (ingress ? "ingress" : "egress") + " rule " + index : "rule " + name)));
        }
        return hits;
    }

    private Match matchPeer(JsonNode peer, Flow flow) {
        return switch (flow.peer()) {
            case Peer.UnidentifiedPeer ignored -> Match.UNKNOWN;
            case Peer.ExternalPeer external -> {
                if (peer.has("networks")) {
                    yield Match.of(inNetworks(peer.path("networks"), external.range()));
                }
                // Domain names stand for some addresses only.
                yield peer.has("domainNames") ? Match.PARTIAL : Match.NONE;
            }
            case Peer.PodPeer pod -> {
                if (peer.has("networks")) {
                    yield Match.of(pod.pod().ips().stream().anyMatch(ip -> {
                        IpRange address = IpRange.parse(ip);
                        return address != null && inNetworks(peer.path("networks"), address);
                    }));
                }
                if (peer.has("nodes")) {
                    yield pod.pod().hostNetwork() ? Match.UNKNOWN : Match.NONE;
                }
                if (pod.pod().hostNetwork()) {
                    yield Match.NONE;
                }
                if (peer.has("namespaces")) {
                    yield Selectors.matchesNamespace(peer.path("namespaces"), pod.namespace());
                }
                if (peer.has("pods")) {
                    yield Selectors.matchesNamespace(peer.path("pods").path("namespaceSelector"), pod.namespace())
                            .and(Match.of(Selectors.matches(
                                    peer.path("pods").path("podSelector"), pod.pod().labels())));
                }
                yield Match.NONE;
            }
        };
    }

    private static boolean inNetworks(JsonNode networks, IpRange range) {
        for (JsonNode network : networks) {
            IpRange cidr = IpRange.parse(network.asString(""));
            if (cidr != null && cidr.contains(range)) {
                return true;
            }
        }
        return false;
    }

    /** AdminNetworkPolicy port list. */
    private static PortSet ports(JsonNode ports, Flow flow) {
        if (ports.isEmpty()) {
            return PortSet.ALL;
        }
        PortSet result = PortSet.EMPTY;
        for (JsonNode entry : ports) {
            if (entry.has("portNumber")) {
                Protocol protocol = Protocol.parse(entry.path("portNumber").path("protocol").asString(null));
                if (protocol != null) {
                    result = result.union(PortSet.of(protocol, entry.path("portNumber").path("port").asInt()));
                }
            } else if (entry.has("portRange")) {
                JsonNode range = entry.path("portRange");
                Protocol protocol = Protocol.parse(range.path("protocol").asString(null));
                if (protocol != null) {
                    result = result.union(PortSet.range(protocol, range.path("start").asInt(),
                            range.path("end").asInt()));
                }
            } else if (entry.has("namedPort")) {
                result = result.union(flow.namedPort(entry.path("namedPort").asString(), null));
            }
        }
        return result;
    }

    /** ClusterNetworkPolicy protocol list. */
    private static PortSet protocols(JsonNode protocols, Flow flow) {
        PortSet result = PortSet.EMPTY;
        for (JsonNode entry : protocols) {
            if (entry.has("destinationNamedPort")) {
                result = result.union(flow.namedPort(entry.path("destinationNamedPort").asString(), null));
                continue;
            }
            for (Protocol protocol : Protocol.values()) {
                JsonNode config = entry.path(protocol.name().toLowerCase(java.util.Locale.ROOT));
                if (!config.isObject()) {
                    continue;
                }
                JsonNode port = config.path("destinationPort");
                if (port.has("number")) {
                    result = result.union(PortSet.of(protocol, port.path("number").asInt()));
                } else if (port.has("range")) {
                    result = result.union(PortSet.range(protocol, port.path("range").path("start").asInt(),
                            port.path("range").path("end").asInt()));
                } else {
                    result = result.union(PortSet.protocol(protocol));
                }
            }
        }
        return result;
    }
}
