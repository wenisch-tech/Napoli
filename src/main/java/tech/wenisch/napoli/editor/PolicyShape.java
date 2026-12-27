package tech.wenisch.napoli.editor;

import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;

/**
 * Field names a NetworkPolicy does not have. A preview passes over them, so a misspelt {@code from}
 * would look like a rule that lets anyone in; the cluster would refuse it only when it is applied.
 */
public final class PolicyShape {

    private PolicyShape() {
    }

    /** Empty for other kinds, which the cluster alone can check. */
    public static List<String> unknownFields(Draft draft) {
        List<String> unknown = new ArrayList<>();
        if (!draft.type().group().equals("networking.k8s.io")) {
            return unknown;
        }
        only(draft.manifest(), "", unknown, "apiVersion", "kind", "metadata", "spec");
        JsonNode spec = draft.manifest().path("spec");
        only(spec, "spec.", unknown, "podSelector", "policyTypes", "ingress", "egress");
        selector(spec.path("podSelector"), "spec.podSelector.", unknown);
        rules(spec.path("ingress"), "spec.ingress.", "from", unknown);
        rules(spec.path("egress"), "spec.egress.", "to", unknown);
        return unknown;
    }

    private static void rules(JsonNode rules, String at, String peers, List<String> unknown) {
        for (JsonNode rule : rules) {
            only(rule, at, unknown, peers, "ports");
            for (JsonNode peer : rule.path(peers)) {
                only(peer, at + peers + ".", unknown, "podSelector", "namespaceSelector", "ipBlock");
                selector(peer.path("podSelector"), at + peers + ".podSelector.", unknown);
                selector(peer.path("namespaceSelector"), at + peers + ".namespaceSelector.", unknown);
                only(peer.path("ipBlock"), at + peers + ".ipBlock.", unknown, "cidr", "except");
            }
            for (JsonNode port : rule.path("ports")) {
                only(port, at + "ports.", unknown, "protocol", "port", "endPort");
            }
        }
    }

    private static void selector(JsonNode selector, String at, List<String> unknown) {
        only(selector, at, unknown, "matchLabels", "matchExpressions");
        for (JsonNode expression : selector.path("matchExpressions")) {
            only(expression, at + "matchExpressions.", unknown, "key", "operator", "values");
        }
    }

    private static void only(JsonNode node, String at, List<String> unknown, String... known) {
        List<String> allowed = List.of(known);
        node.propertyNames().stream().filter(name -> !allowed.contains(name))
                .forEach(name -> unknown.add(at + name));
    }
}
