package tech.wenisch.napoli.policy;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;

/**
 * What one side of a connection, or both together, permit.
 *
 * @param known   the verdict, where everything it depends on could be read
 * @param visible what the readable policies alone say; equals {@code known} when nothing is hidden
 */
public record Outcome(Ports known, Ports visible, List<Reason> reasons) {

    /** Four disjoint sets that together cover every port. */
    public record Ports(PortSet allowed, PortSet limited, PortSet blocked, PortSet unknown) {

        public static final Ports ALLOWED = new Ports(PortSet.ALL, PortSet.EMPTY, PortSet.EMPTY, PortSet.EMPTY);
        public static final Ports BLOCKED = new Ports(PortSet.EMPTY, PortSet.EMPTY, PortSet.ALL, PortSet.EMPTY);
        public static final Ports UNKNOWN = new Ports(PortSet.EMPTY, PortSet.EMPTY, PortSet.EMPTY, PortSet.ALL);

        /** Both sides must permit the traffic. A certain block on either side settles it. */
        Ports and(Ports other) {
            PortSet block = blocked.union(other.blocked);
            PortSet doubt = unknown.union(other.unknown).minus(block);
            PortSet limit = limited.union(other.limited).minus(block).minus(doubt);
            return new Ports(PortSet.ALL.minus(block).minus(doubt).minus(limit), limit, block, doubt);
        }

        /** Combines the answers for different addresses: agreement stays, disagreement becomes limited. */
        static Ports across(List<Ports> all) {
            PortSet allow = PortSet.ALL;
            PortSet block = PortSet.ALL;
            PortSet doubt = PortSet.EMPTY;
            for (Ports ports : all) {
                allow = allow.intersect(ports.allowed);
                block = block.intersect(ports.blocked);
                doubt = doubt.union(ports.unknown);
            }
            allow = allow.minus(doubt);
            block = block.minus(doubt);
            return new Ports(allow, PortSet.ALL.minus(allow).minus(block).minus(doubt), block, doubt);
        }

        public State state() {
            return stateFor(PortSet.TCP_UDP);
        }

        /** The verdict when only these ports matter, such as the port a service forwards to. */
        public State stateFor(PortSet relevant) {
            if (!unknown.intersect(relevant).isEmpty()) {
                return State.UNKNOWN;
            }
            if (allowed.covers(relevant)) {
                return State.ALLOWED;
            }
            if (blocked.covers(relevant)) {
                return State.BLOCKED;
            }
            return State.LIMITED;
        }

        /** The ports on which at least some traffic gets through. */
        public PortSet open() {
            return allowed.union(limited);
        }
    }

    public static Outcome of(Ports ports, List<Reason> reasons) {
        return new Outcome(ports, ports, reasons);
    }

    /** For a side that depends on policies Napoli may not read. */
    Outcome withHidden(Reason reason) {
        List<Reason> all = new ArrayList<>(reasons);
        all.add(reason);
        return new Outcome(Ports.UNKNOWN, visible, all);
    }

    public Outcome and(Outcome other) {
        List<Reason> all = new ArrayList<>(reasons);
        all.addAll(other.reasons);
        return new Outcome(known.and(other.known), visible.and(other.visible), all);
    }

    static Outcome across(List<Outcome> outcomes) {
        LinkedHashSet<Reason> all = new LinkedHashSet<>();
        outcomes.forEach(o -> all.addAll(o.reasons));
        return new Outcome(
                Ports.across(outcomes.stream().map(Outcome::known).toList()),
                Ports.across(outcomes.stream().map(Outcome::visible).toList()),
                List.copyOf(all));
    }

    public State state() {
        return known.state();
    }
}
