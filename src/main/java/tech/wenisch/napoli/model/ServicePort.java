package tech.wenisch.napoli.model;

/** @param targetPort a port number or a container port name */
public record ServicePort(String name, int port, String targetPort, Protocol protocol, Integer nodePort) {
}
