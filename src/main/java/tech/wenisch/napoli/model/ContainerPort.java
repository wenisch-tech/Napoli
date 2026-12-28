package tech.wenisch.napoli.model;

/** @param hostPort the port on the node that leads here, or null */
public record ContainerPort(String name, int port, Protocol protocol, Integer hostPort) {
}
