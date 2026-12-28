package tech.wenisch.napoli.fake;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import tools.jackson.dataformat.yaml.YAMLMapper;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Enough of the Kubernetes API to sign in to, read, and change policies, served from a YAML file
 * over plain HTTP. Token "demo" may do everything; token "team-shop" may only read the namespace
 * shop and write its policies, but not delete them; token "no-routing" may read everything but
 * Services and what publishes them.
 */
public class FakeCluster implements AutoCloseable {

    private static final Map<String, String> PLURALS = Map.ofEntries(
            Map.entry("Namespace", "namespaces"), Map.entry("Pod", "pods"), Map.entry("Service", "services"),
            Map.entry("Node", "nodes"), Map.entry("Ingress", "ingresses"),
            Map.entry("IngressClass", "ingressclasses"), Map.entry("NetworkPolicy", "networkpolicies"),
            Map.entry("EndpointSlice", "endpointslices"), Map.entry("Gateway", "gateways"),
            Map.entry("GatewayClass", "gatewayclasses"), Map.entry("HTTPRoute", "httproutes"),
            Map.entry("TCPRoute", "tcproutes"));

    /** What the token "no-routing" may not read: everything a way in is made of, except pods. */
    private static final Set<String> ROUTING = Set.of("services", "ingresses", "gateways", "httproutes", "tcproutes");

    private final HttpServer server;
    private final List<JsonNode> objects = new ArrayList<>();
    private final JsonMapper json = new JsonMapper();
    public final List<String> requests = new CopyOnWriteArrayList<>();
    private int version = 1;

    public FakeCluster(String yaml, int port) throws IOException {
        YAMLMapper mapper = new YAMLMapper();
        for (String document : yaml.split("(?m)^---\\s*$")) {
            JsonNode node = mapper.readTree(document);
            if (node != null && node.isObject()) {
                ((ObjectNode) node.path("metadata")).put("resourceVersion", "1");
                objects.add(node);
            }
        }
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), port), 0);
        server.createContext("/", this::handle);
        server.start();
    }

    public static FakeCluster demo() throws IOException {
        return new FakeCluster(Files.readString(Path.of("demo/cluster.yaml")), 0);
    }

    public String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    private void handle(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        String authorization = exchange.getRequestHeaders().getFirst("Authorization");
        String query = exchange.getRequestURI().getRawQuery();
        requests.add(exchange.getRequestMethod() + " " + path + (query != null && query.contains("dryRun") ? " (dry run)" : ""));
        String user = "Bearer demo".equals(authorization) ? "demo-admin"
                : "Bearer team-shop".equals(authorization) ? "shop-developer"
                : "Bearer no-routing".equals(authorization) ? "policy-reader" : null;
        if (user == null) {
            send(exchange, 401, json.createObjectNode().put("message", "Unauthorized"));
            return;
        }
        boolean limited = user.equals("shop-developer");

        if (path.equals("/apis/authentication.k8s.io/v1/selfsubjectreviews")) {
            ObjectNode review = json.createObjectNode();
            review.putObject("status").putObject("userInfo").put("username", user);
            send(exchange, 201, review);
        } else if (path.equals("/apis/authorization.k8s.io/v1/selfsubjectaccessreviews")) {
            JsonNode asked = json.readTree(exchange.getRequestBody().readAllBytes()).path("spec").path("resourceAttributes");
            ObjectNode review = json.createObjectNode();
            review.putObject("status").put("allowed", !limited || mayWrite(asked.path("namespace").asString(),
                    asked.path("verb").asString()));
            send(exchange, 201, review);
        } else if (!exchange.getRequestMethod().equals("GET") || path.matches(".*/namespaces/[^/]+/networkpolicies/[^/]+")) {
            policy(exchange, path, limited, query == null ? "" : query);
        } else if (path.equals("/apis")) {
            send(exchange, 200, groups());
        } else if (path.matches("/apis/[^/]+/[^/]+")) {
            send(exchange, 200, resources(path.substring("/apis/".length())));
        } else if (user.equals("policy-reader") && ROUTING.contains(path.substring(path.lastIndexOf('/') + 1))) {
            send(exchange, 403, json.createObjectNode().put("message", "Forbidden"));
        } else {
            list(exchange, path, limited);
        }
    }

    private static boolean mayWrite(String namespace, String verb) {
        return namespace.equals("shop") && !verb.equals("delete");
    }

    /** Reading, creating, replacing and deleting one NetworkPolicy. */
    private void policy(HttpExchange exchange, String path, boolean limited, String query) throws IOException {
        var address = java.util.regex.Pattern
                .compile("/apis/networking\\.k8s\\.io/v1/namespaces/([^/]+)/networkpolicies(?:/([^/]+))?").matcher(path);
        if (!address.matches()) {
            refuse(exchange, 404, "the server could not find the requested resource");
            return;
        }
        String method = exchange.getRequestMethod();
        String namespace = address.group(1);
        boolean dryRun = query.contains("dryRun=All");
        JsonNode sent = method.equals("GET") ? null : json.readTree(exchange.getRequestBody().readAllBytes());
        String name = address.group(2) != null ? address.group(2) : sent.path("metadata").path("name").asString();
        String verb = switch (method) {
            case "POST" -> "create";
            case "PUT" -> "update";
            case "DELETE" -> "delete";
            default -> "get";
        };
        if (limited && !(verb.equals("get") ? namespace.equals("shop") : mayWrite(namespace, verb))) {
            refuse(exchange, 403, "Forbidden");
            return;
        }
        int at = -1;
        for (int i = 0; i < objects.size(); i++) {
            JsonNode o = objects.get(i);
            if (o.path("kind").asString().equals("NetworkPolicy")
                    && o.path("metadata").path("namespace").asString().equals(namespace)
                    && o.path("metadata").path("name").asString().equals(name)) {
                at = i;
            }
        }
        if (method.equals("POST") ? at >= 0 : at < 0) {
            refuse(exchange, method.equals("POST") ? 409 : 404,
                    "networkpolicies \"" + name + "\" " + (method.equals("POST") ? "already exists" : "not found"));
            return;
        }
        if (method.equals("GET")) {
            send(exchange, 200, objects.get(at));
            return;
        }
        String current = at < 0 ? "" : objects.get(at).path("metadata").path("resourceVersion").asString();
        String expected = method.equals("DELETE") ? sent.path("preconditions").path("resourceVersion").asString("")
                : sent.path("metadata").path("resourceVersion").asString("");
        if (!method.equals("POST") && !expected.isEmpty() && !expected.equals(current)) {
            refuse(exchange, 409, "the object has been modified");
            return;
        }
        if (!method.equals("DELETE")) {
            for (String field : sent.path("spec").propertyNames()) {
                if (query.contains("fieldValidation=Strict")
                        && !List.of("podSelector", "policyTypes", "ingress", "egress").contains(field)) {
                    refuse(exchange, 400, "strict decoding error: unknown field \"spec." + field + "\"");
                    return;
                }
            }
        }
        if (!dryRun) {
            if (method.equals("DELETE")) {
                objects.remove(at);
            } else {
                ((ObjectNode) sent.path("metadata")).put("resourceVersion", String.valueOf(++version));
                if (method.equals("POST")) {
                    objects.add(sent);
                } else {
                    objects.set(at, sent);
                }
            }
        }
        send(exchange, method.equals("POST") ? 201 : 200, method.equals("DELETE") ? json.createObjectNode() : sent);
    }

    private void refuse(HttpExchange exchange, int status, String message) throws IOException {
        send(exchange, status, json.createObjectNode().put("kind", "Status").put("message", message));
    }

    private ObjectNode groups() {
        Map<String, Set<String>> groups = new TreeMap<>();
        groups.put("networking.k8s.io", new LinkedHashSet<>(List.of("v1")));
        for (JsonNode object : objects) {
            String apiVersion = object.path("apiVersion").asString();
            if (apiVersion.contains("/")) {
                groups.computeIfAbsent(apiVersion.split("/")[0], g -> new LinkedHashSet<>())
                        .add(apiVersion.split("/")[1]);
            }
        }
        ObjectNode result = json.createObjectNode();
        ArrayNode array = result.putArray("groups");
        groups.forEach((name, versions) -> {
            ObjectNode group = array.addObject().put("name", name);
            ArrayNode listed = group.putArray("versions");
            versions.forEach(v -> listed.addObject().put("version", v));
        });
        return result;
    }

    private ObjectNode resources(String groupVersion) {
        Map<String, Boolean> names = new LinkedHashMap<>();
        for (JsonNode object : objects) {
            if (object.path("apiVersion").asString().equals(groupVersion)) {
                String plural = PLURALS.get(object.path("kind").asString());
                if (plural != null) {
                    names.put(plural, true);
                }
            }
        }
        ObjectNode result = json.createObjectNode();
        ArrayNode array = result.putArray("resources");
        names.keySet().forEach(n -> array.addObject().put("name", n));
        return result;
    }

    private void list(HttpExchange exchange, String path, boolean limited) throws IOException {
        String[] parts = path.substring(1).split("/");
        // /api/v1/{plural} or /apis/{group}/{version}/{plural}, optionally within /namespaces/{name}
        int root = parts[0].equals("api") ? 2 : 3;
        String apiVersion = parts[0].equals("api") ? parts[1] : parts[1] + "/" + parts[2];
        boolean namespaced = parts.length >= root + 3 && parts[root].equals("namespaces");
        String namespace = namespaced ? parts[root + 1] : null;
        String plural = parts[parts.length - 1];

        if (parts.length == root + 2 && parts[root].equals("namespaces")) {
            JsonNode found = objects.stream()
                    .filter(o -> o.path("kind").asString().equals("Namespace")
                            && o.path("metadata").path("name").asString().equals(parts[root + 1]))
                    .findFirst().orElse(null);
            boolean visible = found != null && (!limited || parts[root + 1].equals("shop"));
            send(exchange, visible ? 200 : 403, visible ? found : json.createObjectNode());
            return;
        }
        if (limited && !"shop".equals(namespace)) {
            send(exchange, 403, json.createObjectNode().put("message", "Forbidden"));
            return;
        }
        ObjectNode result = json.createObjectNode();
        ArrayNode items = result.putArray("items");
        for (JsonNode object : objects) {
            if (object.path("apiVersion").asString().equals(apiVersion)
                    && plural.equals(PLURALS.get(object.path("kind").asString()))
                    && (namespace == null || object.path("metadata").path("namespace").asString("").equals(namespace))) {
                items.add(object);
            }
        }
        result.putObject("metadata");
        send(exchange, 200, result);
    }

    private void send(HttpExchange exchange, int status, JsonNode body) throws IOException {
        byte[] bytes = json.writeValueAsString(body).getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (var out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    @Override
    public void close() {
        server.stop(0);
    }

    public static void main(String[] args) throws IOException {
        int port = args.length > 1 ? Integer.parseInt(args[1]) : 8001;
        FakeCluster cluster = new FakeCluster(Files.readString(Path.of(args.length > 0 ? args[0] : "demo/cluster.yaml")),
                port);
        System.out.println("Fake cluster on " + cluster.url() + " (token: demo, or team-shop)");
    }
}
