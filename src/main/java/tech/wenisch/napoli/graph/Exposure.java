package tech.wenisch.napoli.graph;

import tech.wenisch.napoli.model.Pod;
import tech.wenisch.napoli.policy.Outcome;
import tech.wenisch.napoli.policy.PortSet;
import tech.wenisch.napoli.policy.State;

/**
 * One way traffic from outside reaches a pod.
 *
 * @param relevant the ports the traffic arrives on
 */
record Exposure(String gatewayId, Pod target, Outcome outcome, PortSet relevant) {

    State state() {
        return outcome.known().stateFor(relevant);
    }
}
