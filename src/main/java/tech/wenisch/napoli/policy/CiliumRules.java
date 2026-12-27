package tech.wenisch.napoli.policy;

import tech.wenisch.napoli.model.Namespace;
import tech.wenisch.napoli.model.Pod;
import tech.wenisch.napoli.model.PolicyObject;
import tech.wenisch.napoli.model.Protocol;
import tech.wenisch.napoli.model.Service;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.BiPredicate;

/**
 * One rule block of a CiliumNetworkPolicy or CiliumClusterwideNetworkPolicy. Allow rules add up,
 * deny rules take precedence over them.
 */
final class CiliumRules {

    private final PolicyObject policy;
    private final JsonNode spec;
    private final List<Service> services;

    private CiliumRules(PolicyObject policy, JsonNode spec, List<Service> services) {
        this.policy = policy;
        this.spec = spec;
        this.services = services;
    }

    static List<CiliumRules> of(PolicyObject policy, List<Service> services) {
        List<CiliumRules> result = new ArrayList<>();
        JsonNode manifest = policy.manifest();
        if (manifest.path("spec").isObject()) {
            result.add(new CiliumRules(policy, manifest.path("spec"), services));
        }
        for (JsonNode spec : manifest.path("specs")) {
            result.add(new CiliumRules(policy, spec, services));
        }
        return result;
    }

    String name() {
        return policy.name();
    }

    RuleRef ref(String rule) {
        return new RuleRef(policy.kind(), policy.namespace(), policy.name(), rule);
    }

    boolean selects(Flow flow) {
        JsonNode selector = spec.path("endpointSelector");
        if (!selector.isObject() || flow.subject().hostNetwork()) {
            return false;
        }
        if (!policy.namespace().isEmpty() && !policy.namespace().equals(flow.subject().namespace())) {
            return false;
        }
        return matchesEndpoint(selector, flow.subject(), flow.namespace()) == Match.FULL;
    }

    /** Whether this block puts a selected pod into default deny for the direction. */
    boolean isolates(Direction direction) {
        String field = direction == Direction.INGRESS ? "ingress" : "egress";
        JsonNode explicit = spec.path("enableDefaultDeny").path(field);
        if (explicit.isBoolean()) {
            return explicit.asBoolean();
        }
        return !spec.path(field).isEmpty() || !spec.path(field + "Deny").isEmpty();
    }

    List<RuleHit> hits(Flow flow) {
        List<RuleHit> hits = new ArrayList<>();
        String field = flow.direction() == Direction.INGRESS ? "ingress" : "egress";
        collect(hits, flow, field, RuleHit.Action.ALLOW);
        collect(hits, flow, field + "Deny", RuleHit.Action.DENY);
        return hits;
    }

    private void collect(List<RuleHit> hits, Flow flow, String field, RuleHit.Action action) {
        int index = 0;
        for (JsonNode rule : spec.path(field)) {
            index++;
            Match match = matchPeers(rule, flow);
            if (match == Match.NONE) {
                continue;
            }
            String label = field.replace("Deny", " deny") + " rule " + index;
            for (RuleHit hit : withPorts(rule, flow, action, match, ref(label))) {
                if (!hit.ports().isEmpty()) {
                    hits.add(hit);
                }
            }
        }
    }

    private List<RuleHit> withPorts(JsonNode rule, Flow flow, RuleHit.Action action, Match match, RuleRef ref) {
        JsonNode toPorts = rule.path("toPorts");
        if (toPorts.isEmpty()) {
            // An ICMP rule opens no TCP, UDP or SCTP port.
            return rule.has("icmps") ? List.of() : List.of(new RuleHit(action, match, PortSet.ALL, ref));
        }
        List<RuleHit> hits = new ArrayList<>();
        for (JsonNode block : toPorts) {
            PortSet ports = PortSet.EMPTY;
            for (JsonNode entry : block.path("ports")) {
                ports = ports.union(port(entry, flow));
            }
            if (block.path("ports").isEmpty()) {
                ports = PortSet.ALL;
            }
            boolean conditional = block.has("rules") || block.has("serverNames") || block.has("terminatingTLS");
            hits.add(new RuleHit(action, conditional ? match.and(Match.PARTIAL) : match, ports, ref));
        }
        return hits;
    }

    private static PortSet port(JsonNode entry, Flow flow) {
        String declared = entry.path("protocol").asString("ANY");
        List<Protocol> protocols = new ArrayList<>();
        if (declared.equals("ANY") || declared.isEmpty()) {
            protocols.addAll(List.of(Protocol.values()));
        } else if (Protocol.parse(declared) != null) {
            protocols.add(Protocol.parse(declared));
        }
        String port = entry.path("port").asString("");
        PortSet result = PortSet.EMPTY;
        for (Protocol protocol : protocols) {
            if (port.isEmpty() || port.equals("0")) {
                result = result.union(PortSet.protocol(protocol));
            } else if (port.chars().allMatch(Character::isDigit)) {
                int number = Integer.parseInt(port);
                result = result.union(PortSet.range(protocol, number,
                        Math.max(number, entry.path("endPort").asInt(number))));
            } else {
                result = result.union(flow.namedPort(port, protocol));
            }
        }
        return result;
    }

    private Match matchPeers(JsonNode rule, Flow flow) {
        boolean ingress = flow.direction() == Direction.INGRESS;
        String prefix = ingress ? "from" : "to";
        boolean anyPeerField = false;
        Match best = Match.NONE;

        for (JsonNode selector : rule.path(prefix + "Endpoints")) {
            best = best.or(switch (flow.peer()) {
                case Peer.PodPeer pod -> pod.pod().hostNetwork() ? Match.NONE
                        : matchesPeerEndpoint(selector, pod.pod(), pod.namespace());
                case Peer.ExternalPeer ignored -> Match.NONE;
                case Peer.UnidentifiedPeer ignored -> Match.UNKNOWN;
            });
        }
        for (JsonNode entity : rule.path(prefix + "Entities")) {
            best = best.or(entity(entity.asString(""), flow.peer()));
        }
        for (String field : List.of(prefix + "CIDR", prefix + "CIDRSet")) {
            for (JsonNode cidr : rule.path(field)) {
                best = best.or(cidr(cidr, flow.peer()));
            }
        }
        for (JsonNode ignored : rule.path(prefix + "FQDNs")) {
            best = best.or(flow.peer() instanceof Peer.ExternalPeer ? Match.PARTIAL : Match.NONE);
        }
        for (JsonNode service : rule.path("toServices")) {
            best = best.or(service(service, flow.peer()));
        }
        // Conditions on identity that cannot be established from the cluster's objects.
        for (String field : List.of(prefix + "Requires", prefix + "Groups", prefix + "Nodes")) {
            if (rule.has(field)) {
                best = best.or(Match.UNKNOWN);
            }
        }
        for (String field : List.of("Endpoints", "Entities", "CIDR", "CIDRSet", "FQDNs", "Services", "Requires",
                "Groups", "Nodes")) {
            anyPeerField |= rule.has(prefix + field);
        }
        if (!anyPeerField) {
            // A rule that names only ports admits anyone; an empty rule admits no one.
            return Match.of(rule.has("toPorts") || rule.has("icmps"));
        }
        return best;
    }

    private static Match entity(String entity, Peer peer) {
        return switch (peer) {
            case Peer.PodPeer pod -> switch (entity) {
                case "all", "cluster" -> Match.FULL;
                case "host", "remote-node" -> Match.of(pod.pod().hostNetwork());
                case "kube-apiserver" -> pod.pod().hostNetwork() ? Match.UNKNOWN : Match.NONE;
                default -> Match.NONE;
            };
            case Peer.ExternalPeer external -> switch (entity) {
                case "all", "world" -> Match.FULL;
                case "world-ipv4" -> Match.of(!external.range().v6());
                case "world-ipv6" -> Match.of(external.range().v6());
                default -> Match.NONE;
            };
            case Peer.UnidentifiedPeer ignored -> entity.equals("all") ? Match.FULL : Match.UNKNOWN;
        };
    }

    private static Match cidr(JsonNode rule, Peer peer) {
        return switch (peer) {
            case Peer.PodPeer ignored -> Match.NONE; // CIDR rules never select cluster endpoints.
            case Peer.UnidentifiedPeer ignored -> Match.UNKNOWN;
            case Peer.ExternalPeer external -> {
                if (rule.has("cidrGroupRef") || rule.has("cidrGroupSelector")) {
                    yield Match.UNKNOWN;
                }
                IpRange range = IpRange.parse(rule.isString() ? rule.asString() : rule.path("cidr").asString(""));
                if (range == null || !range.contains(external.range())) {
                    yield Match.NONE;
                }
                for (JsonNode except : rule.path("except")) {
                    IpRange excluded = IpRange.parse(except.asString(""));
                    if (excluded != null && excluded.contains(external.range())) {
                        yield Match.NONE;
                    }
                }
                yield Match.FULL;
            }
        };
    }

    private Match service(JsonNode rule, Peer peer) {
        JsonNode named = rule.path("k8sService");
        if (!(peer instanceof Peer.PodPeer pod) || !named.isObject()) {
            return peer instanceof Peer.PodPeer && !rule.has("k8sServiceSelector") ? Match.NONE : Match.UNKNOWN;
        }
        String namespace = named.path("namespace").asString(
                policy.namespace().isEmpty() ? "default" : policy.namespace());
        String name = named.path("serviceName").asString("");
        for (Service service : services) {
            if (service.namespace().equals(namespace) && service.name().equals(name)) {
                if (service.selector().isEmpty()) {
                    return Match.UNKNOWN;
                }
                return Match.of(pod.pod().namespace().equals(namespace)
                        && pod.pod().labels().entrySet().containsAll(service.selector().entrySet()));
            }
        }
        return Match.NONE;
    }

    /** In a namespaced policy a peer selector stays in the policy's namespace unless it names another. */
    private Match matchesPeerEndpoint(JsonNode selector, Pod pod, Namespace namespace) {
        Match match = matchesEndpoint(selector, pod, namespace);
        if (match != Match.NONE && !policy.namespace().isEmpty() && !namesNamespace(selector)
                && !pod.namespace().equals(policy.namespace())) {
            return Match.NONE;
        }
        return match;
    }

    private static boolean namesNamespace(JsonNode selector) {
        BiPredicate<String, String> namespaceKey = (key, ignored) -> {
            String plain = strip(key);
            return plain.equals("io.kubernetes.pod.namespace") || plain.startsWith("io.cilium.k8s.namespace.labels.");
        };
        for (var label : selector.path("matchLabels").properties()) {
            if (namespaceKey.test(label.getKey(), "")) {
                return true;
            }
        }
        for (JsonNode expression : selector.path("matchExpressions")) {
            if (namespaceKey.test(expression.path("key").asString(""), "")) {
                return true;
            }
        }
        return false;
    }

    private static String strip(String key) {
        return key.replaceFirst("^(k8s|any):", "");
    }

    private static Match matchesEndpoint(JsonNode selector, Pod pod, Namespace namespace) {
        java.util.Map<String, String> labels = new java.util.HashMap<>(pod.labels());
        labels.put("io.kubernetes.pod.namespace", pod.namespace());
        labels.put("io.cilium.k8s.policy.serviceaccount", pod.serviceAccount());
        for (Map.Entry<String, String> label : namespace.labels().entrySet()) {
            labels.put("io.cilium.k8s.namespace.labels." + label.getKey(), label.getValue());
        }

        var normalized = new tools.jackson.databind.json.JsonMapper().createObjectNode();
        var matchLabels = normalized.putObject("matchLabels");
        for (var label : selector.path("matchLabels").properties()) {
            String key = strip(label.getKey());
            if (key.startsWith("reserved:")) {
                return Match.NONE;
            }
            if (key.startsWith("io.cilium.k8s.namespace.labels.") && !namespace.labelsKnown()) {
                return Match.UNKNOWN;
            }
            if (!key.equals("io.cilium.k8s.policy.cluster")) {
                matchLabels.put(key, label.getValue().asString(""));
            }
        }
        var expressions = normalized.putArray("matchExpressions");
        for (JsonNode expression : selector.path("matchExpressions")) {
            var copy = expression.deepCopy();
            ((tools.jackson.databind.node.ObjectNode) copy).put("key", strip(expression.path("key").asString("")));
            expressions.add(copy);
        }
        return Match.of(Selectors.matches(normalized, labels));
    }
}
