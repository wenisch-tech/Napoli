package tech.wenisch.napoli.model;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * What could not be read. A verdict that depends on unreadable policies is unknown, and so is
 * whether there is a way in when what would make one cannot be read.
 *
 * @param unreadableEverywhere policy kinds that cannot be read at all
 * @param unreadableByNamespace policy kinds that cannot be read in particular namespaces
 * @param restrictedNamespaces true when the list of namespaces itself is limited to what the person may see
 * @param missingEverywhere what ways in are worked out from, and cannot be read at all
 * @param missingByNamespace the same, for particular namespaces
 */
public record Coverage(
        Set<PolicyKind> unreadableEverywhere,
        Map<String, Set<PolicyKind>> unreadableByNamespace,
        boolean restrictedNamespaces,
        Set<Source> missingEverywhere,
        Map<String, Set<Source>> missingByNamespace) {

    /** What ways in from outside the cluster are worked out from. */
    public enum Source {
        PODS("Pods"), SERVICES("Services"), INGRESSES("Ingresses"), ROUTES("Routes"), GATEWAYS("Gateways"),
        GATEWAY_ROUTES("Gateway API routes");

        private final String label;

        Source(String label) {
            this.label = label;
        }

        public String label() {
            return label;
        }
    }

    public static final Coverage COMPLETE = new Coverage(Set.of(), Map.of(), false, Set.of(), Map.of());

    /** Policy kinds that could affect the given namespace but cannot be read. */
    public List<PolicyKind> unreadableFor(String namespace) {
        List<PolicyKind> result = new ArrayList<>(unreadableEverywhere);
        result.addAll(unreadableByNamespace.getOrDefault(namespace, Set.of()));
        result.sort(Enum::compareTo);
        return result;
    }

    public boolean missing(Source source, String namespace) {
        return missingEverywhere.contains(source)
                || missingByNamespace.getOrDefault(namespace, Set.of()).contains(source);
    }

    /** Whether the source could not be read somewhere. */
    public boolean missingAnywhere(Source source) {
        return missingEverywhere.contains(source)
                || missingByNamespace.values().stream().anyMatch(s -> s.contains(source));
    }
}
