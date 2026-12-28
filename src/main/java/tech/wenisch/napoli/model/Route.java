package tech.wenisch.napoli.model;

import java.util.List;

/**
 * Anything that brings traffic from outside to a service: an Ingress, an OpenShift Route or a
 * Gateway API route.
 *
 * @param parents   what carries the traffic: an ingress class, a router or the Gateways it attaches to
 * @param paths     what is matched, in words
 * @param addresses where the object reports it is published
 */
public record Route(String kind, String namespace, String name, List<Parent> parents, List<String> hosts,
                    List<String> paths, List<String> addresses, List<Backend> backends) {

    /**
     * @param namespace null for an ingress class or a router
     * @param accepted  false when the parent reports that it refused the route
     */
    public record Parent(String namespace, String name, boolean accepted) {
    }

    /** @param port a service port number or name, possibly null */
    public record Backend(String namespace, String service, String port) {
    }
}
