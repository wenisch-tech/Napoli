package tech.wenisch.napoli.policy;

/** How a rule applies to a peer. PARTIAL means some of the traffic, such as certain DNS names or HTTP paths. */
public enum Match {
    NONE, UNKNOWN, PARTIAL, FULL;

    public Match or(Match other) {
        return compareTo(other) >= 0 ? this : other;
    }

    public Match and(Match other) {
        return compareTo(other) <= 0 ? this : other;
    }

    public static Match of(boolean value) {
        return value ? FULL : NONE;
    }
}
