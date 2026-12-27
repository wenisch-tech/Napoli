package tech.wenisch.napoli.auth;

import org.springframework.stereotype.Component;
import tech.wenisch.napoli.cluster.ClusterCredentials;
import tech.wenisch.napoli.cluster.LoginRejectedException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.dataformat.yaml.YAMLMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * Reads an uploaded kubeconfig. The file is untrusted: a kubeconfig can name programs to run and
 * files to read, and both would happen on Napoli's server. Only inline values are accepted.
 */
@Component
public class KubeconfigParser {

    private static final int MAX_LENGTH = 1_000_000;
    private static final Set<String> CLUSTER_KEYS = Set.of("server", "certificate-authority-data",
            "insecure-skip-tls-verify", "extensions", "disable-compression");
    private static final Set<String> USER_KEYS =
            Set.of("token", "client-certificate-data", "client-key-data", "extensions");

    /**
     * @param problem why the context cannot be used, or null. Unusable contexts carry no credentials.
     */
    public record Context(String name, String server, String namespace, String caData, boolean insecureSkipTls,
                          ClusterCredentials credentials, String problem, boolean current) {
        public boolean usable() {
            return problem == null;
        }
    }

    public List<Context> parse(String content) {
        if (content == null || content.isBlank()) {
            throw new LoginRejectedException("The kubeconfig is empty.");
        }
        if (content.length() > MAX_LENGTH) {
            throw new LoginRejectedException("The kubeconfig is larger than 1 MB.");
        }
        JsonNode root;
        try {
            root = new YAMLMapper().readTree(content);
        } catch (JacksonException e) {
            // Parser messages quote the file, which holds credentials.
            throw new LoginRejectedException("The file is not a valid kubeconfig.");
        }
        if (root == null || !root.path("contexts").isArray() || root.path("contexts").isEmpty()) {
            throw new LoginRejectedException("The file is not a kubeconfig with at least one context.");
        }
        String current = root.path("current-context").asString("");
        List<Context> contexts = new ArrayList<>();
        for (JsonNode entry : root.path("contexts")) {
            contexts.add(context(root, entry, current));
        }
        return contexts;
    }

    private Context context(JsonNode root, JsonNode entry, String current) {
        String name = entry.path("name").asString("");
        JsonNode context = entry.path("context");
        String namespace = context.path("namespace").asString(null);
        JsonNode cluster = named(root.path("clusters"), context.path("cluster").asString(""), "cluster");
        JsonNode user = named(root.path("users"), context.path("user").asString(""), "user");
        String server = cluster.path("server").asString("");

        String problem = null;
        if (server.isEmpty()) {
            problem = "It names no API server.";
        } else if (user.isMissingNode()) {
            problem = "It names no user.";
        } else if (user.has("exec") || user.has("auth-provider")) {
            problem = "It signs in through a program on your computer, which Napoli cannot run. "
                    + "Use a token instead.";
        } else if (cluster.has("certificate-authority") || user.has("client-certificate")
                || user.has("client-key") || user.has("tokenFile")) {
            problem = "It refers to files on your computer. Export it with "
                    + "'kubectl config view --flatten --minify' and try again.";
        } else if (cluster.has("proxy-url")) {
            problem = "It uses a proxy, which is not supported.";
        } else {
            String unsupported = firstOutside(cluster, CLUSTER_KEYS);
            if (unsupported == null) {
                unsupported = firstOutside(user, USER_KEYS);
            }
            if (unsupported != null) {
                problem = "It uses '" + unsupported + "', which is not supported. Use a token or client certificate.";
            }
        }

        String token = text(user, "token");
        String certificate = text(user, "client-certificate-data");
        String key = text(user, "client-key-data");
        if (problem == null && token == null && (certificate == null || key == null)) {
            problem = "It contains neither a token nor a client certificate and key.";
        }
        if (problem != null) {
            return new Context(name, server, namespace, null, false, null, problem, name.equals(current));
        }
        return new Context(name, server, namespace, text(cluster, "certificate-authority-data"),
                cluster.path("insecure-skip-tls-verify").asBoolean(false),
                new ClusterCredentials(token, certificate, key), null, name.equals(current));
    }

    private static String firstOutside(JsonNode node, Set<String> allowed) {
        for (var property : node.properties()) {
            if (!allowed.contains(property.getKey())) {
                return property.getKey();
            }
        }
        return null;
    }

    private static String text(JsonNode node, String field) {
        String value = node.path(field).asString("").strip();
        return value.isEmpty() ? null : value;
    }

    private static JsonNode named(JsonNode list, String name, String field) {
        for (JsonNode item : list) {
            if (item.path("name").asString("").equals(name)) {
                return item.path(field);
            }
        }
        return tools.jackson.databind.node.MissingNode.getInstance();
    }
}
