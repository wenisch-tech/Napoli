package tech.wenisch.napoli.model;

import java.util.List;

/**
 * Anything that brings traffic from outside to a service: an Ingress, an OpenShift Route or a
 * Gateway API HTTPRoute.
 *
 * @param via the ingress class or gateway that carries the traffic, possibly null
 */
public record Route(String kind, String namespace, String name, String via, List<String> hosts, List<Backend> backends) {

    /** @param port a service port number or name, possibly null */
    public record Backend(String namespace, String service, String port) {
    }
}
