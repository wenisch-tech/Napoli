package tech.wenisch.napoli.auth;

import org.springframework.stereotype.Service;
import tech.wenisch.napoli.cluster.ApiUrlPolicy;
import tech.wenisch.napoli.cluster.ClusterClientFactory;
import tech.wenisch.napoli.cluster.ClusterCredentials;
import tech.wenisch.napoli.cluster.ClusterRegistry;
import tech.wenisch.napoli.cluster.ClusterSession;
import tech.wenisch.napoli.cluster.ClusterTarget;
import tech.wenisch.napoli.cluster.ClusterUnavailableException;
import tech.wenisch.napoli.cluster.KubernetesApi;
import tech.wenisch.napoli.cluster.LoginRejectedException;
import tech.wenisch.napoli.cluster.SnapshotLoader;
import tech.wenisch.napoli.config.NapoliProperties;
import tools.jackson.databind.json.JsonMapper;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;

/** Turns what a person entered into a verified cluster session. */
@Service
public class SignInService {

    private final ClusterRegistry registry;
    private final ApiUrlPolicy urlPolicy;
    private final ClusterClientFactory clientFactory;
    private final SnapshotLoader loader;
    private final KubeconfigParser kubeconfigParser;
    private final NapoliProperties properties;

    public SignInService(ClusterRegistry registry, ApiUrlPolicy urlPolicy, ClusterClientFactory clientFactory,
                         SnapshotLoader loader, KubeconfigParser kubeconfigParser, NapoliProperties properties) {
        this.registry = registry;
        this.urlPolicy = urlPolicy;
        this.clientFactory = clientFactory;
        this.loader = loader;
        this.kubeconfigParser = kubeconfigParser;
        this.properties = properties;
    }

    private record Resolved(ClusterTarget target, ClusterCredentials credentials, String namespace) {
    }

    public ClusterSession signIn(SignInRequest request) {
        Resolved resolved = switch (request.method() == null ? "" : request.method()) {
            case "token" -> fromToken(request);
            case "kubeconfig" -> fromKubeconfig(request);
            default -> throw new LoginRejectedException("Choose how to sign in.");
        };

        List<String> hints = new ArrayList<>();
        if (resolved.namespace() != null) {
            hints.add(resolved.namespace());
        }
        if (request.namespaces() != null) {
            Arrays.stream(request.namespaces().split("[,\\s]+")).filter(s -> !s.isBlank()).limit(100)
                    .forEach(hints::add);
        }

        KubernetesApi api = clientFactory.connect(resolved.target(), resolved.credentials());
        boolean connected = false;
        try {
            String username = identify(api);
            ClusterSession session = new ClusterSession(api, loader, resolved.target(), username, hints,
                    properties.snapshot().maxAge());
            connected = true;
            return session;
        } catch (ClusterUnavailableException e) {
            throw new LoginRejectedException(e.getMessage() + " Check the address and the CA certificate.");
        } finally {
            if (!connected) {
                api.close();
            }
        }
    }

    private Resolved fromToken(SignInRequest request) {
        String token = request.token() == null ? "" : request.token().strip();
        if (token.startsWith("Bearer ")) {
            token = token.substring(7).strip();
        }
        if (token.isEmpty() || !token.chars().allMatch(c -> c > 32 && c < 127)) {
            throw new LoginRejectedException("Paste a bearer token without spaces or line breaks.");
        }
        ClusterTarget target;
        if (request.clusterId() != null && !request.clusterId().isBlank()) {
            target = registry.byId(request.clusterId())
                    .orElseThrow(() -> new LoginRejectedException("That cluster is not configured."));
        } else {
            target = customTarget(request.apiUrl(), request.caData(), request.skipTlsVerify());
        }
        return new Resolved(target, ClusterCredentials.ofToken(token), null);
    }

    private Resolved fromKubeconfig(SignInRequest request) {
        List<KubeconfigParser.Context> contexts = kubeconfigParser.parse(request.kubeconfig());
        KubeconfigParser.Context context = contexts.stream()
                .filter(c -> request.context() == null || request.context().isBlank()
                        ? c.current() || contexts.size() == 1
                        : c.name().equals(request.context()))
                .findFirst()
                .orElseThrow(() -> new LoginRejectedException("Choose a context from the kubeconfig."));
        if (!context.usable()) {
            throw new LoginRejectedException("The context " + context.name() + " cannot be used. " + context.problem());
        }
        String url = urlPolicy.normalize(context.server());
        // A configured cluster keeps the administrator's CA and TLS settings.
        ClusterTarget target = registry.byUrl(url)
                .orElseGet(() -> customTarget(url, context.caData(), context.insecureSkipTls()));
        return new Resolved(target, context.credentials(), context.namespace());
    }

    private ClusterTarget customTarget(String apiUrl, String caData, boolean skipTls) {
        if (!registry.allowCustom()) {
            throw new LoginRejectedException("This installation only allows its configured clusters.");
        }
        if (skipTls && !properties.clusters().allowInsecureSkipTls()) {
            throw new LoginRejectedException("Skipping TLS verification is turned off by the administrator. "
                    + "Provide the cluster's CA certificate instead.");
        }
        String url = urlPolicy.normalize(apiUrl);
        urlPolicy.requireReachableTarget(url);
        return new ClusterTarget("custom", url.replaceFirst("^https?://", ""), url, normalizeCa(caData), skipTls);
    }

    /** Accepts PEM text or base64 encoded PEM and returns base64 encoded PEM. */
    private static String normalizeCa(String caData) {
        if (caData == null || caData.isBlank()) {
            return null;
        }
        String value = caData.strip();
        if (value.startsWith("-----BEGIN")) {
            return Base64.getEncoder().encodeToString(value.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }
        value = value.replaceAll("\\s", "");
        try {
            Base64.getDecoder().decode(value);
        } catch (IllegalArgumentException e) {
            throw new LoginRejectedException("The CA certificate must be PEM text or base64.");
        }
        return value;
    }

    private String identify(KubernetesApi api) {
        JsonMapper json = new JsonMapper();
        KubernetesApi.Response review = api.post("/apis/authentication.k8s.io/v1/selfsubjectreviews",
                "{\"apiVersion\":\"authentication.k8s.io/v1\",\"kind\":\"SelfSubjectReview\"}");
        if (review.status() == 401) {
            throw new LoginRejectedException("The cluster did not accept that credential.");
        }
        String username = null;
        if (review.ok()) {
            username = json.readTree(review.body()).path("status").path("userInfo").path("username").asString(null);
        } else {
            KubernetesApi.Response openShift = api.get("/apis/user.openshift.io/v1/users/~");
            if (openShift.ok()) {
                username = json.readTree(openShift.body()).path("metadata").path("name").asString(null);
            } else {
                KubernetesApi.Response discovery = api.get("/api");
                if (!discovery.ok()) {
                    throw new LoginRejectedException("The cluster did not accept that credential.");
                }
                username = "signed-in user";
            }
        }
        if (username == null || username.equals("system:anonymous")) {
            throw new LoginRejectedException("The cluster did not accept that credential.");
        }
        return username;
    }
}
