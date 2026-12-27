package tech.wenisch.napoli.auth;

/**
 * @param method     "token" or "kubeconfig"
 * @param clusterId  a configured cluster, or null to use {@code apiUrl}
 * @param namespaces comma separated, for accounts that may not list namespaces
 */
public record SignInRequest(String method, String clusterId, String apiUrl, String caData, boolean skipTlsVerify,
                            String token, String kubeconfig, String context, String namespaces) {

    @Override
    public String toString() {
        return "SignInRequest[method=" + method + ", clusterId=" + clusterId + "]";
    }
}
