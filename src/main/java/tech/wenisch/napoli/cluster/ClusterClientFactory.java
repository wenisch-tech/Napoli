package tech.wenisch.napoli.cluster;

import io.fabric8.kubernetes.client.Config;
import io.fabric8.kubernetes.client.ConfigBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientBuilder;
import io.fabric8.kubernetes.client.http.HttpRequest;
import io.fabric8.kubernetes.client.http.HttpResponse;
import io.fabric8.kubernetes.client.jdkhttp.JdkHttpClientFactory;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.Base64;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Builds Kubernetes connections from exactly what was passed in. Nothing is read from the host:
 * no kubeconfig, no service account, no environment variables.
 */
@Component
public class ClusterClientFactory {

    public KubernetesApi connect(ClusterTarget target, ClusterCredentials credentials) {
        KubernetesClient client;
        try {
            Config config = new ConfigBuilder(Config.empty())
                    .withMasterUrl(target.apiUrl())
                    .withCaCertData(target.caData())
                    .withTrustCerts(target.insecureSkipTls())
                    .withDisableHostnameVerification(target.insecureSkipTls())
                    .withOauthToken(credentials.token())
                    .withClientCertData(credentials.clientCertData())
                    .withClientKeyData(credentials.clientKeyData())
                    .withClientKeyAlgo(keyAlgorithm(credentials.clientKeyData()))
                    .withConnectionTimeout(10_000)
                    .withRequestTimeout(30_000)
                    .withRequestRetryBackoffLimit(1)
                    .build();
            client = new KubernetesClientBuilder()
                    .withConfig(config)
                    .withHttpClientFactory(new NoRedirectFactory())
                    .build();
        } catch (RuntimeException e) {
            // Typically a certificate or key that cannot be parsed. The cause can quote key
            // material, so it is deliberately not propagated.
            throw new LoginRejectedException(
                    "The certificate or key could not be read. Client keys must be RSA or ECDSA.");
        }
        return new Fabric8Api(client, target.apiUrl());
    }

    /**
     * The client library takes every key for RSA unless told otherwise. It only looks for itself when it
     * reads a kubeconfig, which Napoli does not let it do. k3s, for one, issues ECDSA keys.
     */
    private static String keyAlgorithm(String clientKeyData) {
        if (clientKeyData == null) {
            return "RSA";
        }
        String pem = new String(Base64.getDecoder().decode(clientKeyData), StandardCharsets.US_ASCII);
        if (pem.contains("BEGIN EC PRIVATE KEY")) {
            return "EC";
        }
        int start = pem.indexOf("-----BEGIN PRIVATE KEY-----");
        int end = pem.indexOf("-----END PRIVATE KEY-----");
        if (start >= 0 && end > start) {
            // PKCS#8 does not name the algorithm in its header, so ask which one can read it.
            byte[] der = Base64.getMimeDecoder().decode(pem.substring(start + 27, end));
            try {
                KeyFactory.getInstance("EC").generatePrivate(new PKCS8EncodedKeySpec(der));
                return "EC";
            } catch (GeneralSecurityException e) {
                return "RSA";
            }
        }
        return "RSA";
    }

    /** A redirect could send the credential to another host. */
    private static final class NoRedirectFactory extends JdkHttpClientFactory {
        @Override
        protected void additionalConfig(java.net.http.HttpClient.Builder builder) {
            super.additionalConfig(builder);
            builder.followRedirects(java.net.http.HttpClient.Redirect.NEVER);
        }
    }

    private record Fabric8Api(KubernetesClient client, String base) implements KubernetesApi {

        @Override
        public Response get(String path) {
            return send(client.getHttpClient().newHttpRequestBuilder().uri(base + path).build());
        }

        @Override
        public Response post(String path, String json) {
            return send(client.getHttpClient().newHttpRequestBuilder()
                    .uri(base + path)
                    .post("application/json", json)
                    .build());
        }

        @Override
        public Response put(String path, String json) {
            return send(client.getHttpClient().newHttpRequestBuilder()
                    .uri(base + path)
                    .put("application/json", json)
                    .build());
        }

        @Override
        public Response delete(String path, String json) {
            return send(client.getHttpClient().newHttpRequestBuilder()
                    .uri(base + path)
                    .delete("application/json", json)
                    .build());
        }

        private Response send(HttpRequest request) {
            try {
                HttpResponse<String> response = client.getHttpClient()
                        .sendAsync(request, String.class)
                        .get(40, TimeUnit.SECONDS);
                return new Response(response.code(), response.body());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new ClusterUnavailableException("Interrupted while contacting the cluster.", e);
            } catch (ExecutionException | TimeoutException e) {
                throw new ClusterUnavailableException("The cluster at " + base + " could not be reached.", e);
            }
        }

        @Override
        public void close() {
            client.close();
        }
    }
}
