package tech.wenisch.napoli.policy;

import java.util.ArrayList;
import java.util.List;

/**
 * Collects how successive tiers of rules dispose of the ports of one connection. A port is decided
 * once; rules that apply only to some traffic, or that cannot be evaluated, are noted separately and
 * matter only if the final decision disagrees with them.
 */
final class Decisions {

    private final Direction direction;
    /** What to say about a rule that may or may not apply. */
    private final String doubt;
    private final List<Reason> reasons = new ArrayList<>();
    private PortSet undecided = PortSet.ALL;
    private PortSet allowed = PortSet.EMPTY;
    private PortSet denied = PortSet.EMPTY;
    private PortSet partialAllow = PortSet.EMPTY;
    private PortSet partialDeny = PortSet.EMPTY;
    private PortSet unknownAllow = PortSet.EMPTY;
    private PortSet unknownDeny = PortSet.EMPTY;

    Decisions(Direction direction) {
        this(direction, "uses a condition Napoli cannot evaluate");
    }

    Decisions(Direction direction, String doubt) {
        this.direction = direction;
        this.doubt = doubt;
    }

    PortSet undecided() {
        return undecided;
    }

    void allow(PortSet ports, RuleRef rule, String text) {
        PortSet decided = ports.intersect(undecided);
        if (decided.isEmpty()) {
            return;
        }
        allowed = allowed.union(decided);
        undecided = undecided.minus(decided);
        reasons.add(new Reason(direction, Reason.Effect.ALLOW, decided, rule, text));
    }

    void deny(PortSet ports, RuleRef rule, String text) {
        PortSet decided = ports.intersect(undecided);
        if (decided.isEmpty()) {
            return;
        }
        denied = denied.union(decided);
        undecided = undecided.minus(decided);
        reasons.add(new Reason(direction, Reason.Effect.DENY, decided, rule, text));
    }

    /** A rule that applies to part of the traffic, or possibly to it. It does not decide the ports. */
    void note(RuleHit hit, PortSet ports) {
        PortSet noted = ports.intersect(undecided);
        if (noted.isEmpty() || hit.match() == Match.NONE) {
            return;
        }
        boolean allows = hit.action() != RuleHit.Action.DENY;
        boolean denies = hit.action() != RuleHit.Action.ALLOW;
        // A conditional pass leaves open which later rules apply.
        boolean unknown = hit.match() == Match.UNKNOWN || hit.action() == RuleHit.Action.PASS;
        if (unknown) {
            unknownAllow = allows ? unknownAllow.union(noted) : unknownAllow;
            unknownDeny = denies ? unknownDeny.union(noted) : unknownDeny;
            reasons.add(new Reason(direction, Reason.Effect.UNKNOWN, noted, hit.rule(), doubt));
        } else {
            partialAllow = allows ? partialAllow.union(noted) : partialAllow;
            partialDeny = denies ? partialDeny.union(noted) : partialDeny;
            reasons.add(new Reason(direction, Reason.Effect.LIMIT, noted, hit.rule(),
                    (allows ? "allows" : "denies") + " only some of the traffic, by name, address or request"));
        }
    }

    /** Rules in order of precedence: the first that fully matches a port decides it, PASS skips the rest. */
    void ordered(List<RuleHit> hits) {
        PortSet passed = PortSet.EMPTY;
        for (RuleHit hit : hits) {
            PortSet ports = hit.ports().minus(passed);
            if (hit.match() != Match.FULL) {
                note(hit, ports);
                continue;
            }
            switch (hit.action()) {
                case ALLOW -> allow(ports, hit.rule(), "allows");
                case DENY -> deny(ports, hit.rule(), "denies");
                case PASS -> passed = passed.union(ports);
            }
        }
        lastPassed = passed;
    }

    private PortSet lastPassed = PortSet.EMPTY;

    /** Ports that a pass rule in the last ordered tier sent onwards. */
    PortSet lastPassed() {
        return lastPassed;
    }

    Outcome finish(String defaultText) {
        allow(undecided, null, defaultText);
        PortSet limited = partialAllow.intersect(denied).union(partialDeny.intersect(allowed));
        PortSet unknown = unknownAllow.intersect(denied).union(unknownDeny.intersect(allowed))
                .union(unknownAllow.intersect(unknownDeny));
        limited = limited.minus(unknown);
        Outcome.Ports ports = new Outcome.Ports(
                allowed.minus(limited).minus(unknown), limited, denied.minus(limited).minus(unknown), unknown);
        // Explanations of rules that turned out not to matter are dropped.
        PortSet settled = unknown;
        PortSet restricted = limited;
        return Outcome.of(ports, reasons.stream()
                .filter(r -> r.effect() != Reason.Effect.UNKNOWN || !r.ports().intersect(settled).isEmpty())
                .filter(r -> r.effect() != Reason.Effect.LIMIT || !r.ports().intersect(restricted).isEmpty())
                .toList());
    }
}
