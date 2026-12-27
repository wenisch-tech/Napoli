package tech.wenisch.napoli.assistant;

import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * Asks an OpenAI-compatible chat endpoint. Written against the wire format rather than a vendor SDK: the
 * shape is small and stable, and what is in front of a model is often a proxy or a local server.
 */
@Component
public class ModelClient {

    private static final JsonMapper JSON = new JsonMapper();
    private static final Duration ANSWER_WITHIN = Duration.ofMinutes(5);
    private static final int MAX_ANSWER = 200_000;

    public record ToolCall(String id, String name, String arguments) {
    }

    public record Reply(String text, List<ToolCall> calls) {
    }

    private final HttpClient http = HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NEVER)
            .connectTimeout(Duration.ofSeconds(10))
            .build();
    private final ScheduledExecutorService watchdog = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().daemon().name("model-watchdog").factory());
    private final EndpointPolicy policy;

    public ModelClient(EndpointPolicy policy) {
        this.policy = policy;
    }

    /**
     * @param messages the conversation so far, in the endpoint's own form
     * @param tools    the functions the model may ask for
     * @param onText   told about the answer's text as it arrives
     * @param stop     cancels the request
     */
    public Reply chat(Endpoint endpoint, List<ObjectNode> messages, ArrayNode tools, Consumer<String> onText,
                      Stop stop) {
        ObjectNode body = JSON.createObjectNode();
        body.put("model", endpoint.model());
        body.put("stream", true);
        body.putArray("messages").addAll(messages);
        if (!tools.isEmpty()) {
            body.set("tools", tools);
        }
        // Checked again at every request: what a name resolves to can change.
        HttpRequest.Builder request = HttpRequest.newBuilder(
                        URI.create(policy.check(endpoint.baseUrl()) + "/chat/completions"))
                .timeout(ANSWER_WITHIN)
                .header("Content-Type", "application/json")
                .header("Accept", "text/event-stream, application/json")
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)));
        if (!endpoint.apiKey().isEmpty()) {
            try {
                request.header("Authorization", "Bearer " + endpoint.apiKey());
            } catch (IllegalArgumentException e) {
                throw new AssistantException("The API key holds characters a key cannot have.");
            }
        }

        Future<HttpResponse<InputStream>> sent = http.sendAsync(request.build(),
                HttpResponse.BodyHandlers.ofInputStream());
        stop.onStop(() -> sent.cancel(true));
        HttpResponse<InputStream> response;
        try {
            response = sent.get();
        } catch (CancellationException e) {
            throw new Stop.Stopped();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new Stop.Stopped();
        } catch (ExecutionException e) {
            throw new AssistantException("The endpoint cannot be reached: " + reason(e.getCause()));
        }

        try (InputStream in = response.body()) {
            ScheduledFuture<?> limit = watchdog.schedule(() -> close(in), ANSWER_WITHIN.toSeconds(), TimeUnit.SECONDS);
            stop.onStop(() -> close(in));
            try {
                int status = response.statusCode();
                if (status >= 300 && status < 400) {
                    throw new AssistantException("The endpoint answered with a redirect, which Napoli does not "
                            + "follow. Enter the address it leads to.");
                }
                if (status != 200) {
                    throw new AssistantException("The endpoint answered " + status + ". "
                            + complaint(new String(in.readNBytes(4096), StandardCharsets.UTF_8), endpoint));
                }
                boolean events = response.headers().firstValue("Content-Type").orElse("")
                        .startsWith("text/event-stream");
                Reply reply = events ? stream(in, onText) : whole(in, onText);
                stop.check();
                return reply;
            } finally {
                limit.cancel(false);
            }
        } catch (IOException e) {
            stop.check();
            throw new AssistantException("The answer from the endpoint broke off: " + reason(e));
        } catch (JacksonException e) {
            stop.check();
            throw new AssistantException("The endpoint sent something that is not a chat completion. Check that the "
                    + "base URL ends where /chat/completions belongs, often at /v1.");
        }
    }

    private static final class Call {
        String id = "";
        final StringBuilder name = new StringBuilder();
        final StringBuilder arguments = new StringBuilder();
    }

    /** Server-sent events, each carrying a piece of the answer. */
    private static Reply stream(InputStream in, Consumer<String> onText) throws IOException {
        StringBuilder text = new StringBuilder();
        Map<Integer, Call> calls = new TreeMap<>();
        var reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
        int read = 0;
        String line;
        while ((line = reader.readLine()) != null) {
            read += line.length();
            if (read > MAX_ANSWER * 10) {
                throw new AssistantException("The endpoint's answer is too long.");
            }
            if (!line.startsWith("data:")) {
                continue;
            }
            String data = line.substring(5).strip();
            if (data.equals("[DONE]")) {
                break;
            }
            JsonNode chunk = JSON.readTree(data);
            if (chunk.has("error")) {
                throw new AssistantException("The endpoint reported an error: "
                        + shorten(chunk.path("error").path("message").asString("unknown")));
            }
            JsonNode delta = chunk.path("choices").path(0).path("delta");
            String piece = delta.path("content").asString("");
            if (!piece.isEmpty()) {
                text.append(piece);
                onText.accept(piece);
            }
            int position = 0;
            for (JsonNode part : delta.path("tool_calls")) {
                Call call = calls.computeIfAbsent(part.path("index").asInt(position++), i -> new Call());
                if (!part.path("id").asString("").isEmpty()) {
                    call.id = part.path("id").asString("");
                }
                call.name.append(part.path("function").path("name").asString(""));
                call.arguments.append(part.path("function").path("arguments").asString(""));
            }
            if (text.length() > MAX_ANSWER) {
                throw new AssistantException("The endpoint's answer is too long.");
            }
        }
        List<ToolCall> made = new ArrayList<>();
        calls.values().forEach(c -> made.add(call(c.id, c.name.toString(), c.arguments.toString(), made.size())));
        return new Reply(text.toString(), made);
    }

    /** For endpoints that answer in one piece although a stream was asked for. */
    private static Reply whole(InputStream in, Consumer<String> onText) throws IOException {
        byte[] bytes = in.readNBytes(MAX_ANSWER * 10);
        JsonNode message = JSON.readTree(bytes).path("choices").path(0).path("message");
        if (!message.isObject()) {
            throw new AssistantException("The endpoint answered without a message.");
        }
        String text = message.path("content").asString("");
        if (!text.isEmpty()) {
            onText.accept(text);
        }
        List<ToolCall> calls = new ArrayList<>();
        for (JsonNode call : message.path("tool_calls")) {
            JsonNode arguments = call.path("function").path("arguments");
            calls.add(call(call.path("id").asString(""), call.path("function").path("name").asString(""),
                    arguments.isString() ? arguments.asString("") : arguments.toString(), calls.size()));
        }
        return new Reply(text, calls);
    }

    private static ToolCall call(String id, String name, String arguments, int position) {
        // Some local servers give no id, and the answer to a call needs one.
        return new ToolCall(id.isEmpty() ? "call_" + System.nanoTime() + "_" + position : id, name, arguments);
    }

    private static String complaint(String body, Endpoint endpoint) {
        String said = body;
        try {
            JsonNode error = JSON.readTree(body).path("error");
            said = error.isString() ? error.asString("") : error.path("message").asString(body);
        } catch (JacksonException e) {
            // Not JSON; the start of it has to do.
        }
        if (!endpoint.apiKey().isEmpty()) {
            said = said.replace(endpoint.apiKey(), "…");
        }
        return shorten(said);
    }

    private static String shorten(String text) {
        String line = text.replaceAll("\\s+", " ").strip();
        return line.length() > 300 ? line.substring(0, 300) + "…" : line;
    }

    private static String reason(Throwable e) {
        return e == null || e.getMessage() == null ? "no connection" : shorten(e.getMessage());
    }

    private static void close(InputStream in) {
        try {
            in.close();
        } catch (IOException e) {
            // It is being abandoned anyway.
        }
    }
}
