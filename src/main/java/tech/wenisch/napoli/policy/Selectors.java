package tech.wenisch.napoli.policy;

import tech.wenisch.napoli.model.Namespace;
import tools.jackson.databind.JsonNode;

import java.util.Map;

/** Kubernetes label selectors. */
public final class Selectors {

    private static final String NAME_LABEL = "kubernetes.io/metadata.name";

    private Selectors() {
    }

    /** A missing or empty selector matches everything; callers decide what an absent field means. */
    public static boolean matches(JsonNode selector, Map<String, String> labels) {
        for (var label : selector.path("matchLabels").properties()) {
            if (!label.getValue().asString("").equals(labels.get(label.getKey()))) {
                return false;
            }
        }
        for (JsonNode expression : selector.path("matchExpressions")) {
            if (!matchesExpression(expression.path("key").asString(""), expression.path("operator").asString(""),
                    expression.path("values"), labels)) {
                return false;
            }
        }
        return true;
    }

    private static boolean matchesExpression(String key, String operator, JsonNode values, Map<String, String> labels) {
        String value = labels.get(key);
        boolean listed = false;
        for (JsonNode candidate : values) {
            listed |= candidate.asString("").equals(value);
        }
        return switch (operator) {
            case "In" -> listed;
            case "NotIn" -> !listed;
            case "Exists" -> value != null;
            case "DoesNotExist" -> value == null;
            default -> false;
        };
    }

    /** Like {@link #matches}, but answers UNKNOWN when the namespace's labels could not be read. */
    public static Match matchesNamespace(JsonNode selector, Namespace namespace) {
        if (namespace.labelsKnown() || onlyUsesName(selector)) {
            return Match.of(matches(selector, namespace.labels()));
        }
        return Match.UNKNOWN;
    }

    private static boolean onlyUsesName(JsonNode selector) {
        for (var label : selector.path("matchLabels").properties()) {
            if (!label.getKey().equals(NAME_LABEL)) {
                return false;
            }
        }
        for (JsonNode expression : selector.path("matchExpressions")) {
            if (!expression.path("key").asString("").equals(NAME_LABEL)) {
                return false;
            }
        }
        return true;
    }
}
