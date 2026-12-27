package tech.wenisch.napoli.policy;

import tech.wenisch.napoli.model.Namespace;
import tech.wenisch.napoli.model.Pod;

/** The other end of a connection, seen from the pod whose policies are being evaluated. */
public sealed interface Peer {

    record PodPeer(Pod pod, Namespace namespace) implements Peer {
    }

    /** Addresses outside the cluster that every rule treats alike. */
    record ExternalPeer(IpRange range) implements Peer {
    }

    /**
     * Something whose identity Napoli cannot tell, such as traffic behind a load balancer that
     * rewrites source addresses. Only rules that accept anyone certainly apply to it.
     */
    record UnidentifiedPeer() implements Peer {
    }
}
