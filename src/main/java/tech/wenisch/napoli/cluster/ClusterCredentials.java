package tech.wenisch.napoli.cluster;

/** What a person signed in with. Held in memory only and never printed. */
public record ClusterCredentials(String token, String clientCertData, String clientKeyData) {

    public static ClusterCredentials ofToken(String token) {
        return new ClusterCredentials(token, null, null);
    }

    @Override
    public String toString() {
        return "ClusterCredentials[redacted]";
    }
}
