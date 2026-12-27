package tech.wenisch.napoli.editor;

import java.util.List;
import java.util.Map;

/**
 * A NetworkPolicy in the terms of the form: which pods it applies to and who they may talk to.
 *
 * @param pods    labels a pod must carry for the policy to apply; empty means every pod in the namespace
 * @param ingress null when the policy leaves incoming connections alone
 * @param egress  null when the policy leaves outgoing connections alone
 */
public record PolicyIntent(String namespace, String name, Map<String, String> pods, Side ingress, Side egress) {

    /** Only what the rules allow gets through, so no rules block everything. */
    public record Side(List<Rule> rules) {
    }

    /** No peers means anyone; no ports means every port. */
    public record Rule(List<Peer> peers, List<Port> ports) {
    }

    /**
     * @param namespaceLabels for {@link Kind#NAMESPACE}: which namespaces, empty for all of them
     * @param podLabels       which pods, empty for all of them
     */
    public record Peer(Kind kind, Map<String, String> namespaceLabels, Map<String, String> podLabels, String cidr,
                       List<String> except) {

        public enum Kind {
            /** Pods in the policy's own namespace. */
            PODS,
            NAMESPACE,
            /** Addresses, written as a block. */
            BLOCK
        }
    }

    /** @param port a number, the name of a container port, or empty for every port of the protocol */
    public record Port(String protocol, String port, Integer endPort) {
    }
}
