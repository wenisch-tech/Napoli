package tech.wenisch.napoli.fake;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.function.Function;

/**
 * An OpenAI-compatible chat endpoint that says what it is told to, streamed in pieces as real ones do.
 * Run on its own, it plays a small part on the demo cluster.
 */
public class FakeModel implements AutoCloseable {

    public record Call(String name, Map<String, Object> arguments) {
    }

    /**
     * @param redirect where to send the caller instead of answering; null to answer
     * @param hang     whether to go quiet after the text, as a model that is stuck does
     */
    public record Reply(String text, List<Call> calls, String redirect, boolean hang) {

        public static Reply text(String text) {
            return new Reply(text, List.of(), null, false);
        }

        public static Reply call(String name, Map<String, Object> arguments) {
            return new Reply("", List.of(new Call(name, arguments)), null, false);
        }

        public static Reply redirectTo(String address) {
            return new Reply("", List.of(), address, false);
        }

        public static Reply stuckAfter(String text) {
            return new Reply(text, List.of(), null, true);
        }
    }

    private static final JsonMapper JSON = new JsonMapper();

    public final List<JsonNode> requests = new CopyOnWriteArrayList<>();
    public final List<String> keys = new CopyOnWriteArrayList<>();
    private final HttpServer server;
    private volatile Function<JsonNode, Reply> script;

    public FakeModel(int port, Function<JsonNode, Reply> script) throws IOException {
        this.script = script;
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), port), 0);
        server.createContext("/", this::handle);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.start();
    }

    public String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
    }

    /** Answers from now on with these, one for each request. */
    public void play(Reply... replies) {
        var queue = new java.util.concurrent.ConcurrentLinkedQueue<>(List.of(replies));
        requests.clear();
        keys.clear();
        script = request -> {
            Reply next = queue.poll();
            return next == null ? Reply.text("That is all.") : next;
        };
    }

    private void handle(HttpExchange exchange) throws IOException {
        JsonNode request = JSON.readTree(exchange.getRequestBody().readAllBytes());
        requests.add(request);
        String authorization = exchange.getRequestHeaders().getFirst("Authorization");
        keys.add(authorization == null ? "" : authorization);
        Reply reply = script.apply(request);
        if (reply.redirect() != null) {
            exchange.getResponseHeaders().set("Location", reply.redirect());
            exchange.sendResponseHeaders(307, -1);
            exchange.close();
            return;
        }
        exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
        exchange.sendResponseHeaders(200, 0);
        try (OutputStream out = exchange.getResponseBody()) {
            for (String piece : halves(reply.text())) {
                delta(out, JSON.createObjectNode().put("content", piece));
            }
            for (int i = 0; i < reply.calls().size(); i++) {
                Call call = reply.calls().get(i);
                List<String> arguments = halves(JSON.writeValueAsString(call.arguments()));
                for (int part = 0; part < arguments.size(); part++) {
                    ObjectNode delta = JSON.createObjectNode();
                    ObjectNode entry = delta.putArray("tool_calls").addObject().put("index", i);
                    ObjectNode function = entry.putObject("function");
                    if (part == 0) {
                        entry.put("id", "call_" + requests.size() + "_" + i).put("type", "function");
                        function.put("name", call.name());
                    }
                    function.put("arguments", arguments.get(part));
                    delta(out, delta);
                }
            }
            if (reply.hang()) {
                Thread.sleep(30_000);
            }
            out.write("data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static List<String> halves(String text) {
        int middle = text.length() / 2;
        return text.isEmpty() ? List.of() : List.of(text.substring(0, middle), text.substring(middle));
    }

    private static void delta(OutputStream out, ObjectNode delta) throws IOException {
        ObjectNode chunk = JSON.createObjectNode();
        ArrayNode choices = chunk.putArray("choices");
        choices.addObject().put("index", 0).set("delta", delta);
        out.write(("data: " + JSON.writeValueAsString(chunk) + "\n\n").getBytes(StandardCharsets.UTF_8));
        out.flush();
    }

    @Override
    public void close() {
        server.stop(0);
    }

    // ---- the part played on the demo cluster ------------------------------------------------

    private static final String REDIS = """
            apiVersion: networking.k8s.io/v1
            kind: NetworkPolicy
            metadata: {name: redis, namespace: shop}
            spec:
              podSelector: {matchLabels: {app: redis}}
              policyTypes: [Ingress]
              ingress:
              - from:
                - podSelector: {matchLabels: {app: api}}
                - podSelector: {matchLabels: {app: web}}
                ports: [{port: 6379}]
            """;

    private static final String SANDBOX = """
            apiVersion: networking.k8s.io/v1
            kind: NetworkPolicy
            metadata: {name: no-way-out, namespace: sandbox}
            spec:
              podSelector: {}
              policyTypes: [Egress]
            """;

    private static Reply demo(JsonNode request) {
        String asked = "";
        int done = 0;
        boolean tools = false;
        for (JsonNode message : request.path("messages")) {
            if (message.path("role").asString().equals("user")
                    && !message.path("content").asString().startsWith("[Note from Napoli")) {
                asked = message.path("content").asString().toLowerCase();
                done = 0;
            } else if (message.path("role").asString().equals("tool")) {
                done++;
            }
        }
        tools = !request.path("tools").isEmpty();
        if (asked.startsWith("call the ping tool")) {
            return Reply.call("ping", Map.of());
        }
        if (asked.contains("slowly")) {
            return Reply.stuckAfter("Thinking about it");
        }
        if (tools && asked.contains("redis")) {
            return switch (done) {
                case 0 -> Reply.call("get_namespace", Map.of("namespace", "shop"));
                case 1 -> Reply.call("propose_policy", Map.of("yaml", REDIS, "operation", "update",
                        "summary", "Lets the web pods reach redis on 6379, as the api pods already can."));
                default -> Reply.text("I proposed a change to **redis** in `shop`. Note that `web` also needs its "
                        + "own outgoing rule, because its policy limits where it may connect. Review the proposal "
                        + "and accept or deny it.");
            };
        }
        if (tools && asked.contains("sandbox")) {
            return switch (done) {
                case 0 -> Reply.call("get_namespace", Map.of("namespace", "sandbox"));
                case 1 -> Reply.call("propose_policy", Map.of("yaml", SANDBOX, "operation", "create",
                        "summary", "Stops every pod in sandbox from connecting anywhere."));
                default -> Reply.text("This would cut `sandbox` off from everything, including name lookups:\n\n"
                        + "- it can no longer reach the internet\n- nothing changes for incoming connections");
            };
        }
        return Reply.text("I can look at namespaces and propose policies. Try “let web reach redis” or "
                + "“cut sandbox off”.");
    }

    public static void main(String[] args) throws IOException {
        FakeModel model = new FakeModel(args.length > 0 ? Integer.parseInt(args[0]) : 8002, FakeModel::demo);
        System.out.println("Fake model on " + model.url() + " (any model name, no key)");
    }
}
