package tech.wenisch.napoli.policy;

import tech.wenisch.napoli.model.PolicyKind;

/** Points at the rule that decided something. {@code rule} is empty when the policy as a whole did. */
public record RuleRef(PolicyKind kind, String namespace, String name, String rule) {

    public String describe() {
        return kind.label() + " " + (namespace.isEmpty() ? "" : namespace + "/") + name
                + (rule.isEmpty() ? "" : ", " + rule);
    }
}
