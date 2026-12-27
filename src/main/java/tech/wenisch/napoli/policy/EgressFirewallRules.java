package tech.wenisch.napoli.policy;

import tech.wenisch.napoli.model.PolicyKind;
import tech.wenisch.napoli.model.PolicyObject;
import tech.wenisch.napoli.model.Protocol;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;

/** OVN-Kubernetes EgressFirewall: ordered rules for traffic leaving the cluster, first match wins. */
final class EgressFirewallRules {

    private EgressFirewallRules() {
    }

    static List<RuleHit> hits(PolicyObject policy, Flow flow) {
        List<RuleHit> hits = new ArrayList<>();
        if (!(flow.peer() instanceof Peer.ExternalPeer external)) {
            return hits;
        }
        int index = 0;
        for (JsonNode rule : policy.manifest().path("spec").path("egress")) {
            index++;
            JsonNode to = rule.path("to");
            Match match;
            if (to.has("cidrSelector")) {
                IpRange range = IpRange.parse(to.path("cidrSelector").asString(""));
                match = Match.of(range != null && range.contains(external.range()));
            } else if (to.has("dnsName")) {
                match = Match.PARTIAL;
            } else {
                match = Match.NONE; // node selectors address the cluster's own nodes
            }
            if (match == Match.NONE) {
                continue;
            }
            hits.add(new RuleHit(
                    rule.path("type").asString("").equals("Allow") ? RuleHit.Action.ALLOW : RuleHit.Action.DENY,
                    match, ports(rule.path("ports")),
                    new RuleRef(PolicyKind.EGRESS_FIREWALL, policy.namespace(), policy.name(), "rule " + index)));
        }
        return hits;
    }

    private static PortSet ports(JsonNode ports) {
        if (ports.isEmpty()) {
            return PortSet.ALL;
        }
        PortSet result = PortSet.EMPTY;
        for (JsonNode entry : ports) {
            Protocol protocol = Protocol.parse(entry.path("protocol").asString(null));
            if (protocol != null) {
                result = result.union(entry.has("port")
                        ? PortSet.of(protocol, entry.path("port").asInt()) : PortSet.protocol(protocol));
            }
        }
        return result;
    }
}
