package tech.wenisch.napoli.model;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * What could not be read. A verdict that depends on unreadable policies is unknown.
 *
 * @param unreadableEverywhere policy kinds that cannot be read at all
 * @param unreadableByNamespace policy kinds that cannot be read in particular namespaces
 * @param restrictedNamespaces true when the list of namespaces itself is limited to what the person may see
 */
public record Coverage(
        Set<PolicyKind> unreadableEverywhere,
        Map<String, Set<PolicyKind>> unreadableByNamespace,
        boolean restrictedNamespaces) {

    public static final Coverage COMPLETE = new Coverage(Set.of(), Map.of(), false);

    /** Policy kinds that could affect the given namespace but cannot be read. */
    public List<PolicyKind> unreadableFor(String namespace) {
        List<PolicyKind> result = new ArrayList<>(unreadableEverywhere);
        result.addAll(unreadableByNamespace.getOrDefault(namespace, Set.of()));
        result.sort(Enum::compareTo);
        return result;
    }
}
