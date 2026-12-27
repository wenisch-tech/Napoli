package tech.wenisch.napoli.editor;

import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonParser;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;
import tools.jackson.dataformat.yaml.YAMLMapper;
import tools.jackson.dataformat.yaml.YAMLParser;
import tools.jackson.dataformat.yaml.YAMLWriteFeature;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/** One policy as somebody wrote it: checked, and safe to build an API address from. */
public record Draft(PolicyType type, String apiVersion, String namespace, String name, ObjectNode manifest) {

    private static final int MAX_LENGTH = 64 * 1024;
    private static final Pattern NAMESPACE = Pattern.compile("[a-z0-9]([-a-z0-9]{0,61}[a-z0-9])?");
    private static final Pattern NAME = Pattern.compile("[a-z0-9]([-a-z0-9.]{0,251}[a-z0-9])?");

    /** Conventional Kubernetes YAML, while strings that look like numbers or booleans stay quoted. */
    public static final YAMLMapper YAML = YAMLMapper.builder()
            .enable(YAMLWriteFeature.MINIMIZE_QUOTES)
            .enable(YAMLWriteFeature.ALWAYS_QUOTE_NUMBERS_AS_STRINGS)
            .disable(YAMLWriteFeature.WRITE_DOC_START_MARKER)
            // A repeated key would silently replace the first one.
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .build();

    /** Put on every policy Napoli creates, so that it can be told apart from those made elsewhere. */
    public static final String CREATED_BY_LABEL = "napoli.wenisch.tech/created-by";

    /** A copy that carries Napoli's label. Labels written as something else are left for the cluster to refuse. */
    public static ObjectNode markCreated(ObjectNode manifest) {
        ObjectNode marked = manifest.deepCopy();
        if (marked.path("metadata") instanceof ObjectNode metadata) {
            JsonNode labels = metadata.path("labels");
            if (labels.isMissingNode() || labels.isNull()) {
                metadata.putObject("labels").put(CREATED_BY_LABEL, "napoli");
            } else if (labels instanceof ObjectNode present) {
                present.put(CREATED_BY_LABEL, "napoli");
            }
        }
        return marked;
    }

    /** An object as read from a cluster, without the fields the server keeps for itself. */
    public static ObjectNode editable(String apiVersion, String apiKind, JsonNode object) {
        // Lists and some API servers leave apiVersion and kind out; editing needs them.
        ObjectNode result = JsonNodeFactory.instance.objectNode();
        result.put("apiVersion", apiVersion);
        result.put("kind", apiKind);
        object.properties().forEach(e -> {
            if (!List.of("apiVersion", "kind", "status").contains(e.getKey())) {
                result.set(e.getKey(), e.getValue().deepCopy());
            }
        });
        if (result.path("metadata") instanceof ObjectNode metadata) {
            metadata.remove(List.of("managedFields", "uid", "creationTimestamp", "generation", "selfLink"));
        }
        return result;
    }

    public static Draft parse(String yaml) {
        ObjectNode manifest = document(yaml);
        String apiVersion = manifest.path("apiVersion").asString("");
        String kind = manifest.path("kind").asString("");
        PolicyType type = PolicyType.of(apiVersion, kind).orElseThrow(() -> new EditorException(
                "Napoli only writes network policies. " + (kind.isEmpty() || apiVersion.isEmpty()
                        ? "This has no apiVersion and kind."
                        : apiVersion + " " + kind + " is not one it knows.")));
        String name = manifest.path("metadata").path("name").asString("");
        String namespace = manifest.path("metadata").path("namespace").asString("");
        requireName(name);
        if (type.namespaced()) {
            requireNamespace(namespace);
        } else if (!namespace.isEmpty()) {
            throw new EditorException(type.apiKind() + " applies to the whole cluster and takes no namespace.");
        }
        return new Draft(type, apiVersion, namespace, name, manifest);
    }

    public static void requireName(String name) {
        if (!NAME.matcher(name).matches()) {
            throw new EditorException("The name must be lower case letters, digits, “-” and “.”, "
                    + "starting and ending with a letter or digit.");
        }
    }

    public static void requireNamespace(String namespace) {
        if (!NAMESPACE.matcher(namespace).matches()) {
            throw new EditorException("A namespaced policy needs the name of an existing namespace.");
        }
    }

    /** The text read as one mapping, without yet asking whether it is a policy that could be applied. */
    public static ObjectNode document(String yaml) {
        if (yaml == null || yaml.isBlank()) {
            throw new EditorException("There is nothing to read.");
        }
        if (yaml.length() > MAX_LENGTH) {
            throw new EditorException("The policy is larger than 64 KiB.");
        }
        try {
            // An alias would be read as the anchor's name instead of what it stands for.
            try (JsonParser parser = YAML.createParser(yaml)) {
                while (parser.nextToken() != null) {
                    if (((YAMLParser) parser).isCurrentAlias()) {
                        throw new EditorException("YAML aliases are not supported. Write the value out.");
                    }
                }
            }
            List<JsonNode> documents = new ArrayList<>();
            try (var values = YAML.readerFor(JsonNode.class).<JsonNode>readValues(yaml)) {
                values.forEachRemaining(node -> {
                    if (node != null && !node.isNull() && !node.isMissingNode()) {
                        documents.add(node);
                    }
                });
            }
            if (documents.size() != 1 || !(documents.getFirst() instanceof ObjectNode manifest)) {
                throw new EditorException("Give exactly one policy: one YAML document.");
            }
            return manifest;
        } catch (JacksonException e) {
            throw new EditorException("This is not valid YAML: " + e.getOriginalMessage()
                    + (e.getLocation() == null ? "" : " (line " + e.getLocation().getLineNr() + ")"));
        }
    }

    /** The tools that would put their own version back over a change made here. */
    public static List<String> managers(JsonNode manifest) {
        JsonNode labels = manifest.path("metadata").path("labels");
        JsonNode annotations = manifest.path("metadata").path("annotations");
        List<String> managers = new ArrayList<>();
        if (annotations.has("argocd.argoproj.io/tracking-id") || labels.has("argocd.argoproj.io/instance")) {
            managers.add("Argo CD");
        }
        if (labels.has("kustomize.toolkit.fluxcd.io/name") || labels.has("helm.toolkit.fluxcd.io/name")) {
            managers.add("Flux");
        }
        if (annotations.has("meta.helm.sh/release-name")
                || labels.path("app.kubernetes.io/managed-by").asString("").equals("Helm")) {
            managers.add("Helm");
        }
        for (JsonNode owner : manifest.path("metadata").path("ownerReferences")) {
            managers.add("the " + owner.path("kind").asString("object") + " " + owner.path("name").asString(""));
        }
        return managers;
    }
}
