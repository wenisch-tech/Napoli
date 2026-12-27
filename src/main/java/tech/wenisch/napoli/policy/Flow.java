package tech.wenisch.napoli.policy;

import tech.wenisch.napoli.model.Cni;
import tech.wenisch.napoli.model.ContainerPort;
import tech.wenisch.napoli.model.Namespace;
import tech.wenisch.napoli.model.Pod;
import tech.wenisch.napoli.model.Protocol;

/** One direction of one connection, seen from the pod whose policies are evaluated. */
record Flow(Direction direction, Pod subject, Namespace namespace, Peer peer, Cni cni) {

    /** The pod that receives the connection, or null when it leaves the cluster or is unidentified. */
    Pod destination() {
        if (direction == Direction.INGRESS) {
            return subject;
        }
        return peer instanceof Peer.PodPeer pod ? pod.pod() : null;
    }

    /** Resolves a named port on the receiving pod; empty when the name cannot be resolved. */
    PortSet namedPort(String name, Protocol protocol) {
        Pod destination = destination();
        PortSet result = PortSet.EMPTY;
        if (destination != null) {
            for (ContainerPort port : destination.ports()) {
                if (name.equals(port.name()) && (protocol == null || protocol == port.protocol())) {
                    result = result.union(PortSet.of(port.protocol(), port.port()));
                }
            }
        }
        return result;
    }
}
