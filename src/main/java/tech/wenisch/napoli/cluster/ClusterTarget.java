package tech.wenisch.napoli.cluster;

/** An API server to connect to. {@code caData} is base64 encoded PEM, or null for the system trust store. */
public record ClusterTarget(String id, String name, String apiUrl, String caData, boolean insecureSkipTls) {
}
