package tech.wenisch.napoli.policy;

/** A rule that applies to the connection being evaluated, and to which ports. */
public record RuleHit(Action action, Match match, PortSet ports, RuleRef rule) {

    public enum Action { ALLOW, DENY, PASS }
}
