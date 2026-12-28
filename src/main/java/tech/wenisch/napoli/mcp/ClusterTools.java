package tech.wenisch.napoli.mcp;

import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.server.McpStatelessServerFeatures.SyncToolSpecification;
import io.modelcontextprotocol.spec.McpSchema;
import tech.wenisch.napoli.editor.Draft;
import tech.wenisch.napoli.editor.EditorException;
import tech.wenisch.napoli.editor.PolicyPreview;
import tech.wenisch.napoli.editor.PolicyShape;
import tech.wenisch.napoli.editor.PolicyType;
import tech.wenisch.napoli.graph.Views;
import tech.wenisch.napoli.model.ClusterSnapshot;
import tech.wenisch.napoli.model.Pod;
import tech.wenisch.napoli.model.PolicyKind;
import tech.wenisch.napoli.model.PolicyObject;
import tech.wenisch.napoli.policy.State;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.UUID;
import java.util.function.BiFunction;
import java.util.function.Function;

/** The tools. All but one only read, and that one only asks the person. */
final class ClusterTools {

    private static final JsonMapper JSON = new JsonMapper();
    private static final int MAX_ANSWER = 40_000;
    private static final int MAX_LISTED = 200;
    private static final String IDS = "Ids are “internet”, “ns:<namespace>”, “w:<namespace>/<Kind>/<name>” and "
            + "“gw:<key>”, as the other tools return them.";

    private ClusterTools() {
    }

    private interface Tool {
        Object run(ToolScope scope, Map<String, Object> arguments);
    }

    static List<SyncToolSpecification> all(Function<McpTransportContext, ToolScope> scopes) {
        return List.of(
                tool(scopes, "cluster_overview", "The cluster at a glance: network plugin, every namespace with its "
                        + "workloads and whether it is restricted or can reach the internet, the ways in from "
                        + "outside, and what could not be read.", object(), ClusterTools::overview),
                tool(scopes, "get_namespace", "One namespace: its labels, its workloads with pod labels and ports, "
                        + "services, connections and the policies that apply.",
                        object("namespace", "The namespace's name"), ClusterTools::namespace),
                tool(scopes, "list_policies", "Every network policy that could be read, optionally for one "
                        + "namespace.", optional(object(), "namespace", "Only this namespace"), ClusterTools::list),
                tool(scopes, "get_policy", "One policy as YAML, with the tools that manage it.",
                        optional(optional(object("name", "The policy's name"), "namespace",
                                "Its namespace; leave out for cluster-wide kinds"), "kind",
                                "The kind as list_policies gives it; NETWORK_POLICY when left out"),
                        ClusterTools::policy),
                tool(scopes, "connections", "Who can reach a component and what it can reach. " + IDS,
                        object("id", "The component"), ClusterTools::connections),
                tool(scopes, "explain", "Why one component can or cannot reach another, naming the rules. " + IDS,
                        object("from", "The sender", "to", "The receiver"), ClusterTools::explain),
                tool(scopes, "propose_policy", "Ask the person to create or change one policy. This changes "
                        + "nothing: it shows them the YAML and its effect, and they accept or deny it. Returns "
                        + "the effect and warnings so that you can correct a mistake with a new proposal. For a "
                        + "change, give the whole policy; only its spec is taken, the metadata stays as it is.",
                        object("yaml", "One complete policy as YAML, with apiVersion, kind, metadata.name and, "
                                + "for namespaced kinds, metadata.namespace",
                                "operation", "“create” for a new policy, “update” to change an existing one",
                                "summary", "One sentence for the person: what this does and why"),
                        ClusterTools::propose));
    }

    // ---- reading -----------------------------------------------------------------------------

    private static Object overview(ToolScope scope, Map<String, Object> arguments) {
        Views.Overview overview = scope.graph().overview();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("cluster", overview.cluster());
        result.put("namespaces", overview.namespaces().stream().map(n -> {
            Map<String, Object> summary = new LinkedHashMap<>();
            summary.put("name", n.name());
            summary.put("workloads", n.workloads().stream().map(Views.WorkloadName::id).toList());
            summary.put("ingressRestricted", n.ingress());
            summary.put("egressRestricted", n.egress());
            summary.put("canReachInternet", n.internetOut());
            summary.put("reachableFromInternet", n.internetIn() == null ? "nothing exposes it" : n.internetIn());
            if (n.system()) {
                summary.put("system", true);
            }
            if (n.incomplete()) {
                summary.put("incomplete", true);
            }
            return summary;
        }).toList());
        result.put("waysInFromOutside", scope.graph().describeWays(MAX_LISTED));
        result.put("objectsOnTheWaysIn", overview.gateways().stream().limit(MAX_LISTED).toList());
        return result;
    }

    private static Object namespace(ToolScope scope, Map<String, Object> arguments) {
        String name = text(arguments, "namespace");
        Views.NamespaceDetail detail = scope.graph().namespace(name);
        ClusterSnapshot snapshot = scope.snapshot(false);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("name", name);
        var namespace = snapshot.namespaces().get(name);
        result.put("labels", namespace == null ? Map.of() : namespace.labels());
        result.put("workloads", detail.workloads().stream().map(w -> {
            List<Pod> pods = snapshot.pods().stream().filter(p -> ("w:" + p.workloadId()).equals(w.id())).toList();
            Map<String, Object> workload = new LinkedHashMap<>();
            workload.put("id", w.id());
            workload.put("podLabels", pods.isEmpty() ? Map.of() : pods.getFirst().stableLabels());
            workload.put("containerPorts", w.ports());
            workload.put("pods", w.pods().size());
            workload.put("podIps", w.pods().stream().flatMap(p -> p.ips().stream()).limit(8).toList());
            workload.put("ingressRestricted", w.ingressRestricted());
            workload.put("egressRestricted", w.egressRestricted());
            workload.put("canReachInternet", w.internetOut());
            workload.put("reachableFromInternet", w.internetIn() == null ? "nothing exposes it" : w.internetIn());
            workload.put("policies", w.policies());
            return workload;
        }).toList());
        result.put("services", detail.services());
        result.put("connectionsInside", detail.links());
        result.put("connectionsOutside", detail.external());
        return result;
    }

    private static Object list(ToolScope scope, Map<String, Object> arguments) {
        String only = text(arguments, "namespace");
        return scope.snapshot(false).policies().stream()
                .filter(p -> only.isEmpty() || p.namespace().equals(only) || p.namespace().isEmpty())
                .limit(MAX_LISTED)
                .map(p -> Map.of("kind", p.kind().name(), "apiVersion", p.apiVersion(), "namespace", p.namespace(),
                        "name", p.name(), "writable", PolicyType.of(p.apiVersion(), apiKind(p.kind())).isPresent()))
                .toList();
    }

    private static Object policy(ToolScope scope, Map<String, Object> arguments) {
        String kind = text(arguments, "kind");
        PolicyObject policy = find(scope.snapshot(false), kind.isEmpty() ? PolicyKind.NETWORK_POLICY
                : kind(kind), text(arguments, "namespace"), text(arguments, "name"))
                .orElseThrow(() -> new NoSuchElementException("There is no such policy."));
        ObjectNode manifest = Draft.editable(policy.apiVersion(), apiKind(policy.kind()), policy.manifest());
        if (manifest.path("metadata").path("annotations") instanceof ObjectNode annotations) {
            annotations.remove("kubectl.kubernetes.io/last-applied-configuration");
        }
        return Map.of("yaml", Draft.YAML.writeValueAsString(manifest), "managedBy", Draft.managers(manifest));
    }

    private static Object connections(ToolScope scope, Map<String, Object> arguments) {
        Views.Focus focus = scope.graph().focus(text(arguments, "id"));
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("id", focus.id());
        result.put("inbound", open(focus.inbound()));
        result.put("outbound", open(focus.outbound()));
        result.put("blockedFrom", blocked(focus.inbound()));
        result.put("blockedTo", blocked(focus.outbound()));
        result.put("policies", focus.policies());
        return result;
    }

    private static List<Views.Neighbour> open(List<Views.Neighbour> neighbours) {
        return neighbours.stream().filter(n -> n.state() != State.BLOCKED).limit(MAX_LISTED).toList();
    }

    private static List<String> blocked(List<Views.Neighbour> neighbours) {
        return neighbours.stream().filter(n -> n.state() == State.BLOCKED).limit(MAX_LISTED)
                .map(Views.Neighbour::id).toList();
    }

    private static Object explain(ToolScope scope, Map<String, Object> arguments) {
        return scope.graph().explain(text(arguments, "from"), text(arguments, "to"));
    }

    // ---- proposing ---------------------------------------------------------------------------

    private static Object propose(ToolScope scope, Map<String, Object> arguments) {
        String operation = text(arguments, "operation");
        if (!operation.equals("create") && !operation.equals("update")) {
            throw new EditorException("operation must be “create” or “update”.");
        }
        boolean create = operation.equals("create");
        Draft asked = Draft.parse(text(arguments, "yaml"));
        List<String> unknown = PolicyShape.unknownFields(asked);
        if (!unknown.isEmpty()) {
            throw new EditorException("A NetworkPolicy has no field " + String.join(", ", unknown) + ".");
        }
        ClusterSnapshot snapshot = scope.snapshot(true);
        PolicyKind kind = asked.type().kind();
        var existing = find(snapshot, kind, asked.namespace(), asked.name());
        if (create && existing.isPresent()) {
            throw new EditorException(asked.name() + " already exists. Use operation “update”, or another name.");
        }
        if (!create && existing.isEmpty()) {
            throw new EditorException("There is no policy " + asked.name() + " to change. Use operation “create”.");
        }
        if (asked.type().namespaced() && !snapshot.namespaces().containsKey(asked.namespace())) {
            throw new EditorException("There is no namespace " + asked.namespace() + ".");
        }

        ObjectNode manifest;
        String before = null;
        List<String> managedBy = List.of();
        if (create) {
            // Only what describes the policy is taken: no owners, finalizers or server fields.
            manifest = asked.manifest().deepCopy();
            manifest.remove("status");
            if (manifest.path("metadata") instanceof ObjectNode metadata) {
                metadata.retain(List.of("name", "namespace", "labels", "annotations"));
            }
            manifest = Draft.markCreated(manifest);
        } else {
            PolicyObject current = existing.get();
            ObjectNode base = Draft.editable(current.apiVersion(), asked.type().apiKind(), current.manifest());
            manifest = base.deepCopy();
            for (String field : List.of("spec", "specs")) {
                if (asked.manifest().has(field)) {
                    manifest.set(field, asked.manifest().get(field).deepCopy());
                } else {
                    manifest.remove(field);
                }
            }
            if (manifest.equals(base)) {
                throw new EditorException("This is what the policy already says. There is nothing to change.");
            }
            before = Draft.YAML.writeValueAsString(base);
            managedBy = Draft.managers(base);
        }
        String yaml = Draft.YAML.writeValueAsString(manifest);
        Draft draft = Draft.parse(yaml);
        PolicyPreview.Result effect = PolicyPreview.of(snapshot, scope.internalCidrs(),
                new PolicyPreview.Target(draft.type(), draft.namespace(), draft.name(), draft));
        String summary = text(arguments, "summary").strip();
        Proposal proposal = new Proposal(UUID.randomUUID().toString(), 1, create, kind.name(), kind.label(),
                draft.apiVersion(), draft.namespace(), draft.name(),
                summary.length() > 400 ? summary.substring(0, 400) + "…" : summary, yaml, before, effect,
                managedBy, Proposal.Status.PENDING);
        scope.propose(proposal);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("status", "Shown to the person. NOTHING has been changed; only they can accept it.");
        result.put("connectionsThatWouldChange", effect.total());
        result.put("changes", effect.changes().stream().limit(40).toList());
        result.put("warnings", effect.warnings());
        return result;
    }

    // ---- plumbing ----------------------------------------------------------------------------

    private static java.util.Optional<PolicyObject> find(ClusterSnapshot snapshot, PolicyKind kind,
                                                         String namespace, String name) {
        return snapshot.policies().stream()
                .filter(p -> p.kind() == kind && p.namespace().equals(namespace) && p.name().equals(name))
                .findFirst();
    }

    private static PolicyKind kind(String name) {
        try {
            return PolicyKind.valueOf(name);
        } catch (IllegalArgumentException e) {
            throw new EditorException("There is no kind " + name + ". Use the kind as list_policies gives it.");
        }
    }

    private static String apiKind(PolicyKind kind) {
        return switch (kind) {
            case CALICO_NETWORK_POLICY -> "NetworkPolicy";
            case CALICO_GLOBAL_NETWORK_POLICY -> "GlobalNetworkPolicy";
            default -> kind.label();
        };
    }

    private static String text(Map<String, Object> arguments, String name) {
        Object value = arguments.get(name);
        return value == null ? "" : value.toString();
    }

    /** A schema of required text arguments, given as name and description in turn. */
    private static Map<String, Object> object(String... properties) {
        Map<String, Object> described = new LinkedHashMap<>();
        List<String> required = new ArrayList<>();
        for (int i = 0; i < properties.length; i += 2) {
            described.put(properties[i], Map.of("type", "string", "description", properties[i + 1]));
            required.add(properties[i]);
        }
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", described);
        schema.put("required", required);
        return schema;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> optional(Map<String, Object> schema, String name, String description) {
        ((Map<String, Object>) schema.get("properties"))
                .put(name, Map.of("type", "string", "description", description));
        return schema;
    }

    private static SyncToolSpecification tool(Function<McpTransportContext, ToolScope> scopes, String name,
                                              String description, Map<String, Object> schema, Tool tool) {
        BiFunction<McpTransportContext, McpSchema.CallToolRequest, McpSchema.CallToolResult> handler =
                (context, request) -> {
                    try {
                        String answer = JSON.writeValueAsString(tool.run(scopes.apply(context),
                                request.arguments() == null ? Map.of() : request.arguments()));
                        if (answer.length() > MAX_ANSWER) {
                            answer = answer.substring(0, MAX_ANSWER)
                                    + "… (cut short: ask about one namespace or component)";
                        }
                        return result(answer, false);
                    } catch (EditorException | NoSuchElementException e) {
                        return result(e.getMessage(), true);
                    }
                };
        return new SyncToolSpecification(McpSchema.Tool.builder(name, schema).description(description).build(),
                handler);
    }

    private static McpSchema.CallToolResult result(String text, boolean failed) {
        return McpSchema.CallToolResult.builder().addTextContent(text).isError(failed).build();
    }
}
