package tech.wenisch.napoli.graph;

import tech.wenisch.napoli.policy.State;

import java.util.Collection;
import java.util.EnumSet;

final class States {

    private States() {
    }

    /** Summarises several connections: "limited" means some of them get through and some do not. */
    static State combine(Collection<State> states) {
        EnumSet<State> distinct = EnumSet.noneOf(State.class);
        distinct.addAll(states);
        if (distinct.isEmpty()) {
            return State.BLOCKED;
        }
        if (distinct.size() == 1) {
            return distinct.iterator().next();
        }
        return distinct.contains(State.ALLOWED) || distinct.contains(State.LIMITED) ? State.LIMITED : State.UNKNOWN;
    }

    /** What a path amounts to: the least open of its hops. */
    static State worst(Collection<State> states) {
        for (State state : new State[]{State.BLOCKED, State.UNKNOWN, State.LIMITED}) {
            if (states.contains(state)) {
                return state;
            }
        }
        return State.ALLOWED;
    }

    /** The most open of several ways in: one open door is enough to be reachable. */
    static State mostOpen(Collection<State> states) {
        for (State state : new State[]{State.ALLOWED, State.LIMITED, State.UNKNOWN}) {
            if (states.contains(state)) {
                return state;
            }
        }
        return State.BLOCKED;
    }
}
