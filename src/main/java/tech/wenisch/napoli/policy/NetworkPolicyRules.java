package tech.wenisch.napoli.policy;

import tech.wenisch.napoli.model.Cni;
import tech.wenisch.napoli.model.PolicyKind;
import tech.wenisch.napoli.model.PolicyObject;
import tech.wenisch.napoli.model.Protocol;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;

/** Standard {@code networking.k8s.io} NetworkPolicy: additive allows, isolation per direction. */
final class NetworkPolicyRules {

    private final PolicyObject policy;
    private final JsonNode spec;

    NetworkPolicyRules(PolicyObject policy) {
        this.policy = policy;
        this.spec = policy.manifest().path("spec");
    }

    String name() {
        return policy.name();
    }

    RuleRef ref(String rule) {
        return new RuleRef(PolicyKind.NETWORK_POLICY, policy.namespace(), policy.name(), rule);
    }

    boolean isolates(Flow flow) {
        if (!policy.namespace().equals(flow.subject().namespace())
                || !Selectors.matches(spec.path("podSelector"), flow.subject().labels())) {
            return false;
        }
        JsonNode types = spec.path("policyTypes");
        String wanted = flow.direction() == Direction.INGRESS ? "Ingress" : "Egress";
        if (types.isArray() && !types.isEmpty()) {
            for (JsonNode type : types) {
                if (type.asString("").equals(wanted)) {
                    return true;
                }
            }
            return false;
        }
        return flow.direction() == Direction.INGRESS || spec.has("egress");
    }

    /** The allow rules that apply to this peer. Only meaningful when {@link #isolates} is true. */
    List<RuleHit> hits(Flow flow) {
        boolean ingress = flow.direction() == Direction.INGRESS;
        List<RuleHit> hits = new ArrayList<>();
        int index = 0;
        for (JsonNode rule : spec.path(ingress ? "ingress" : "egress")) {
            index++;
            Match match = matchPeers(rule.path(ingress ? "from" : "to"), flow);
            if (match == Match.NONE) {
                continue;
            }
            hits.add(new RuleHit(RuleHit.Action.ALLOW, match, ports(rule.path("ports"), flow),
                    ref((ingress ? "ingress" : "egress") + " rule " + index)));
        }
        return hits;
    }

    private Match matchPeers(JsonNode peers, Flow flow) {
        if (peers.isEmpty()) {
            return Match.FULL;
        }
        Match best = Match.NONE;
        for (JsonNode peer : peers) {
            best = best.or(matchPeer(peer, flow));
        }
        return best;
    }

    private Match matchPeer(JsonNode rule, Flow flow) {
        JsonNode block = rule.path("ipBlock");
        return switch (flow.peer()) {
            case Peer.UnidentifiedPeer ignored -> Match.UNKNOWN;
            case Peer.ExternalPeer external -> {
                if (!block.isObject()) {
                    yield Match.NONE;
                }
                yield Match.of(within(block, external.range()));
            }
            case Peer.PodPeer pod -> {
                if (block.isObject()) {
                    // Kubernetes leaves it to the plugin whether blocks match pod addresses; Cilium does not.
                    yield Match.of(flow.cni() != Cni.CILIUM && pod.pod().ips().stream().anyMatch(ip -> {
                        IpRange address = IpRange.parse(ip);
                        return address != null && within(block, address);
                    }));
                }
                if (pod.pod().hostNetwork()) {
                    yield Match.UNKNOWN;
                }
                Match namespace = rule.has("namespaceSelector")
                        ? Selectors.matchesNamespace(rule.path("namespaceSelector"), pod.namespace())
                        : Match.of(pod.pod().namespace().equals(policy.namespace()));
                Match labels = Match.of(!rule.has("podSelector")
                        || Selectors.matches(rule.path("podSelector"), pod.pod().labels()));
                yield namespace.and(labels);
            }
        };
    }

    private static boolean within(JsonNode block, IpRange range) {
        IpRange cidr = IpRange.parse(block.path("cidr").asString(""));
        if (cidr == null || !cidr.contains(range)) {
            return false;
        }
        for (JsonNode except : block.path("except")) {
            IpRange excluded = IpRange.parse(except.asString(""));
            if (excluded != null && excluded.contains(range)) {
                return false;
            }
        }
        return true;
    }

    private static PortSet ports(JsonNode ports, Flow flow) {
        if (ports.isEmpty()) {
            return PortSet.ALL;
        }
        PortSet result = PortSet.EMPTY;
        for (JsonNode entry : ports) {
            Protocol protocol = Protocol.parse(entry.path("protocol").asString(null));
            if (protocol == null) {
                continue;
            }
            JsonNode port = entry.path("port");
            if (port.isMissingNode() || port.isNull()) {
                result = result.union(PortSet.protocol(protocol));
            } else if (port.isNumber()) {
                int end = entry.path("endPort").asInt(port.asInt());
                result = result.union(PortSet.range(protocol, port.asInt(), end));
            } else {
                result = result.union(flow.namedPort(port.asString(), protocol));
            }
        }
        return result;
    }
}
