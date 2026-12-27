package tech.wenisch.napoli.editor;

import tech.wenisch.napoli.editor.PolicyIntent.Peer;
import tech.wenisch.napoli.editor.PolicyIntent.Port;
import tech.wenisch.napoli.editor.PolicyIntent.Rule;
import tech.wenisch.napoli.editor.PolicyIntent.Side;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Between a NetworkPolicy and the form. Reading is strict: anything the form has no field for is
 * named, and the policy is then left to the YAML editor so that nothing is lost on the way back.
 */
public final class IntentTranslator {

    /** @param reasons why the form cannot express the policy; empty when {@code intent} is there */
    public record Reading(PolicyIntent intent, List<String> reasons) {
    }

    private IntentTranslator() {
    }

    public static Reading read(Draft draft) {
        if (!draft.type().group().equals("networking.k8s.io")) {
            return new Reading(null, List.of("The form covers Kubernetes NetworkPolicy only. "
                    + draft.type().apiKind() + " is edited as YAML."));
        }
        Set<String> reasons = new LinkedHashSet<>();
        JsonNode manifest = draft.manifest();
        only(manifest, "the policy", reasons, "apiVersion", "kind", "metadata", "spec");
        JsonNode spec = manifest.path("spec");
        only(spec, "spec", reasons, "podSelector", "policyTypes", "ingress", "egress");

        Map<String, String> pods = labels(spec.path("podSelector"), "podSelector", reasons);
        boolean typed = spec.path("policyTypes").isArray() && !spec.path("policyTypes").isEmpty();
        Set<String> types = new LinkedHashSet<>();
        spec.path("policyTypes").forEach(t -> types.add(t.asString("")));
        if (!Set.of("Ingress", "Egress").containsAll(types)) {
            reasons.add("policyTypes holds something other than Ingress and Egress.");
        }
        boolean restrictsIn = !typed || types.contains("Ingress");
        boolean restrictsOut = typed ? types.contains("Egress") : spec.has("egress");
        if (!restrictsIn && !spec.path("ingress").isEmpty()) {
            reasons.add("It has incoming rules that policyTypes switches off.");
        }
        if (!restrictsOut && !spec.path("egress").isEmpty()) {
            reasons.add("It has outgoing rules that policyTypes switches off.");
        }
        Side ingress = restrictsIn ? side(spec.path("ingress"), "from", reasons) : null;
        Side egress = restrictsOut ? side(spec.path("egress"), "to", reasons) : null;
        return reasons.isEmpty()
                ? new Reading(new PolicyIntent(draft.namespace(), draft.name(), pods, ingress, egress), List.of())
                : new Reading(null, List.copyOf(reasons));
    }

    private static Side side(JsonNode rules, String peersField, Set<String> reasons) {
        List<Rule> result = new ArrayList<>();
        for (JsonNode rule : rules) {
            only(rule, "a rule", reasons, peersField, "ports");
            List<Peer> peers = new ArrayList<>();
            for (JsonNode peer : rule.path(peersField)) {
                only(peer, "a " + peersField + " entry", reasons, "podSelector", "namespaceSelector", "ipBlock");
                if (peer.has("ipBlock")) {
                    if (peer.has("podSelector") || peer.has("namespaceSelector")) {
                        reasons.add("One entry mixes an address block with selectors.");
                    }
                    JsonNode block = peer.path("ipBlock");
                    only(block, "ipBlock", reasons, "cidr", "except");
                    List<String> except = new ArrayList<>();
                    block.path("except").forEach(e -> except.add(e.asString("")));
                    peers.add(new Peer(Peer.Kind.BLOCK, Map.of(), Map.of(), block.path("cidr").asString(""), except));
                } else if (peer.has("namespaceSelector")) {
                    peers.add(new Peer(Peer.Kind.NAMESPACE,
                            labels(peer.path("namespaceSelector"), "namespaceSelector", reasons),
                            labels(peer.path("podSelector"), "podSelector", reasons), null, List.of()));
                } else if (peer.has("podSelector")) {
                    peers.add(new Peer(Peer.Kind.PODS, Map.of(),
                            labels(peer.path("podSelector"), "podSelector", reasons), null, List.of()));
                } else {
                    reasons.add("One entry under " + peersField + " names no one.");
                }
            }
            List<Port> ports = new ArrayList<>();
            for (JsonNode port : rule.path("ports")) {
                only(port, "a port", reasons, "protocol", "port", "endPort");
                ports.add(new Port(port.path("protocol").asString("TCP"), port.path("port").asString(""),
                        port.has("endPort") ? port.path("endPort").asInt() : null));
            }
            result.add(new Rule(peers, ports));
        }
        return new Side(result);
    }

    private static Map<String, String> labels(JsonNode selector, String where, Set<String> reasons) {
        only(selector, where, reasons, "matchLabels");
        Map<String, String> labels = new LinkedHashMap<>();
        selector.path("matchLabels").properties().forEach(e -> labels.put(e.getKey(), e.getValue().asString("")));
        return labels;
    }

    private static void only(JsonNode node, String where, Set<String> reasons, String... known) {
        if (node.isMissingNode() || node.isNull()) {
            return;
        }
        if (!node.isObject()) {
            reasons.add(where + " is not written as a mapping.");
            return;
        }
        List<String> allowed = List.of(known);
        node.propertyNames().stream().filter(name -> !allowed.contains(name))
                .forEach(name -> reasons.add("The form has no field for " + name + " in " + where + "."));
    }

    // ---- writing --------------------------------------------------------------------------

    /**
     * @param base the policy being edited, whose metadata is kept as it is; empty for a new one
     */
    public static ObjectNode write(PolicyIntent intent, Optional<? extends JsonNode> base) {
        JsonNodeFactory nodes = JsonNodeFactory.instance;
        ObjectNode manifest = nodes.objectNode();
        manifest.put("apiVersion", "networking.k8s.io/v1");
        manifest.put("kind", "NetworkPolicy");
        ObjectNode metadata = base.map(b -> b.path("metadata"))
                .filter(JsonNode::isObject)
                .map(m -> (ObjectNode) m.deepCopy())
                .orElseGet(nodes::objectNode);
        metadata.put("name", intent.name() == null ? "" : intent.name());
        metadata.put("namespace", intent.namespace() == null ? "" : intent.namespace());
        manifest.set("metadata", metadata);

        ObjectNode spec = manifest.putObject("spec");
        spec.set("podSelector", selector(intent.pods()));
        ArrayNode types = spec.putArray("policyTypes");
        if (intent.ingress() != null) {
            types.add("Ingress");
        }
        if (intent.egress() != null) {
            types.add("Egress");
        }
        rules(spec, "ingress", "from", intent.ingress());
        rules(spec, "egress", "to", intent.egress());
        return manifest;
    }

    private static ObjectNode selector(Map<String, String> labels) {
        ObjectNode selector = JsonNodeFactory.instance.objectNode();
        if (labels != null && !labels.isEmpty()) {
            ObjectNode match = selector.putObject("matchLabels");
            labels.forEach(match::put);
        }
        return selector;
    }

    private static void rules(ObjectNode spec, String field, String peersField, Side side) {
        if (side == null || side.rules() == null || side.rules().isEmpty()) {
            return;
        }
        ArrayNode rules = spec.putArray(field);
        for (Rule rule : side.rules()) {
            ObjectNode node = rules.addObject();
            if (rule.peers() != null && !rule.peers().isEmpty()) {
                ArrayNode peers = node.putArray(peersField);
                for (Peer peer : rule.peers()) {
                    peer(peers.addObject(), peer);
                }
            }
            if (rule.ports() != null && !rule.ports().isEmpty()) {
                ArrayNode ports = node.putArray("ports");
                for (Port port : rule.ports()) {
                    ObjectNode entry = ports.addObject();
                    entry.put("protocol", port.protocol() == null ? "TCP" : port.protocol());
                    String value = port.port() == null ? "" : port.port().strip();
                    if (value.matches("\\d{1,5}")) {
                        entry.put("port", Integer.parseInt(value));
                    } else if (!value.isEmpty()) {
                        entry.put("port", value);
                    }
                    if (port.endPort() != null) {
                        entry.put("endPort", port.endPort());
                    }
                }
            }
        }
    }

    private static void peer(ObjectNode node, Peer peer) {
        if (peer.kind() == null) {
            throw new EditorException("Every peer needs a kind.");
        }
        switch (peer.kind()) {
            case PODS -> node.set("podSelector", selector(peer.podLabels()));
            case NAMESPACE -> {
                node.set("namespaceSelector", selector(peer.namespaceLabels()));
                if (peer.podLabels() != null && !peer.podLabels().isEmpty()) {
                    node.set("podSelector", selector(peer.podLabels()));
                }
            }
            case BLOCK -> {
                ObjectNode block = node.putObject("ipBlock");
                block.put("cidr", peer.cidr() == null ? "" : peer.cidr().strip());
                if (peer.except() != null && !peer.except().isEmpty()) {
                    ArrayNode except = block.putArray("except");
                    peer.except().forEach(e -> except.add(e.strip()));
                }
            }
        }
    }
}
