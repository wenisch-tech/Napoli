package tech.wenisch.napoli.policy;

/** One line of the explanation of a verdict. {@code rule} is null for defaults and limits of knowledge. */
public record Reason(Direction direction, Effect effect, PortSet ports, RuleRef rule, String text) {

    public enum Effect { ALLOW, DENY, LIMIT, UNKNOWN }
}
