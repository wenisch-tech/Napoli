package tech.wenisch.napoli.model;

import java.util.List;

/** A Gateway API Gateway. */
public record Gateway(String namespace, String name, String gatewayClass, List<Listener> listeners,
                      List<String> addresses) {

    /** @param hostname null when the listener takes any host */
    public record Listener(String name, int port, String protocol, String hostname) {
    }
}
