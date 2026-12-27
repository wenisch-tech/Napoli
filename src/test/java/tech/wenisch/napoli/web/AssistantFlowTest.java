package tech.wenisch.napoli.web;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import tech.wenisch.napoli.fake.FakeCluster;
import tech.wenisch.napoli.fake.FakeModel;
import tech.wenisch.napoli.fake.FakeModel.Reply;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/** The assistant, with a scripted model and a simulated cluster that records every request. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "napoli.clusters.allow-http=true",
        "napoli.login-attempts-per-minute=1000",
        "server.servlet.session.cookie.secure=false"})
@ExtendWith(OutputCaptureExtension.class)
class AssistantFlowTest {

    private static final JsonMapper JSON = new JsonMapper();
    private static final String KEY = "sk-very-secret-key";
    private static final FakeCluster CLUSTER;
    private static final FakeModel MODEL;

    static {
        try {
            CLUSTER = FakeCluster.demo();
            MODEL = new FakeModel(0, request -> Reply.text("Hello."));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @LocalServerPort
    private int port;

    @AfterAll
    static void stop() {
        CLUSTER.close();
        MODEL.close();
    }

    private record Event(String name, JsonNode data) {
    }

    private Browser signedIn() throws Exception {
        Browser browser = new Browser(port, CLUSTER.url());
        body(browser.signIn("demo"), 200);
        body(browser.put("/api/assistant/settings",
                Map.of("baseUrl", MODEL.url(), "model", "test-model", "apiKey", KEY)), 200);
        return browser;
    }

    private static List<Event> ask(Browser browser, String text) throws Exception {
        HttpResponse<String> response = browser.post("/api/assistant/messages",
                Map.of("text", text, "selected", "w:shop/Deployment/web"));
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        List<Event> events = new ArrayList<>();
        for (String block : response.body().split("\n\n")) {
            String[] lines = block.split("\n", 2);
            events.add(new Event(lines[0].substring("event: ".length()),
                    JSON.readTree(lines[1].substring("data: ".length()))));
        }
        return events;
    }

    private static JsonNode body(HttpResponse<String> response, int status) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
        return response.body().isEmpty() ? null : JSON.readTree(response.body());
    }

    private static long writes() {
        return CLUSTER.requests.stream().filter(r -> r.matches("(POST|PUT|DELETE) .*networkpolicies.*")).count();
    }

    private static String policy(String name, String spec) {
        return """
                apiVersion: networking.k8s.io/v1
                kind: NetworkPolicy
                metadata: {name: %s, namespace: shop}
                spec: %s
                """.formatted(name, spec);
    }

    private static Reply propose(String operation, String yaml) {
        return Reply.call("propose_policy", Map.of("yaml", yaml, "operation", operation, "summary", "Because."));
    }

    private static JsonNode proposal(List<Event> events) {
        return events.stream().filter(e -> e.name().equals("proposal")).map(Event::data).findFirst().orElseThrow(
                () -> new AssertionError("no proposal among " + events));
    }

    private static HttpResponse<String> accept(Browser browser, JsonNode proposal) throws Exception {
        return browser.post("/api/assistant/proposals/" + proposal.path("id").asString() + "/accept",
                Map.of("revision", proposal.path("revision").asInt()));
    }

    /** What the model was told in answer to its last tool call. */
    private static String told() {
        JsonNode messages = MODEL.requests.getLast().path("messages");
        return messages.get(messages.size() - 1).path("content").asString();
    }

    @Test
    void aProposalChangesNothingUntilThePersonAcceptsIt(CapturedOutput output) throws Exception {
        Browser browser = signedIn();
        MODEL.play(Reply.call("get_namespace", Map.of("namespace", "shop")),
                propose("create", policy("web-out",
                        "{podSelector: {matchLabels: {app: web}}, policyTypes: [Egress], egress: [{}]}")),
                Reply.text("Please look at it."));

        long before = writes();
        List<Event> events = ask(browser, "Let web connect anywhere.");

        assertThat(events).extracting(Event::name).contains("start", "step", "proposal", "text", "done")
                .doesNotContain("error");
        assertThat(writes()).as("proposing writes nothing, not even a dry run").isEqualTo(before);
        assertThat(MODEL.keys).containsOnly("Bearer " + KEY);
        JsonNode first = MODEL.requests.getFirst();
        assertThat(first.path("messages").get(1).path("content").asString())
                .contains("[Selected on the map: w:shop/Deployment/web]");
        List<String> offered = new ArrayList<>();
        first.path("tools").forEach(t -> offered.add(t.path("function").path("name").asString()));
        assertThat(offered).containsExactlyInAnyOrder("cluster_overview", "get_namespace", "list_policies",
                "get_policy", "connections", "explain", "propose_policy");
        JsonNode second = MODEL.requests.get(1).path("messages");
        assertThat(second.get(second.size() - 1).path("content").asString()).contains("w:shop/Deployment/web");

        JsonNode proposal = proposal(events);
        assertThat(proposal.path("create").asBoolean()).isTrue();
        assertThat(proposal.path("yaml").asString()).contains("napoli.wenisch.tech/created-by: napoli");
        assertThat(proposal.path("effect").path("changes").size()).isPositive();

        assertThat(browser.client.send(HttpRequest.newBuilder(browser.uri("/api/assistant/proposals/"
                        + proposal.path("id").asString() + "/accept"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"revision\":1}")).build(),
                HttpResponse.BodyHandlers.ofString()).statusCode()).as("no CSRF token").isEqualTo(403);
        Browser other = signedIn();
        body(accept(other, proposal), 409);
        assertThat(writes()).isEqualTo(before);

        assertThat(body(accept(browser, proposal), 200).path("status").asString()).isEqualTo("APPLIED");
        assertThat(writes()).as("one dry run and one write").isEqualTo(before + 2);
        assertThat(browser.json("/api/policies/source?apiVersion=networking.k8s.io/v1&kind=NETWORK_POLICY"
                + "&namespace=shop&name=web-out").path("yaml").asString())
                .contains("napoli.wenisch.tech/created-by: napoli");
        body(accept(browser, proposal), 409);
        assertThat(writes()).as("accepting twice writes once").isEqualTo(before + 2);

        assertThat(browser.json("/api/assistant").toString()).contains("It was applied.").doesNotContain(KEY);
        assertThat(output.getAll()).contains("demo-admin created NetworkPolicy shop/web-out").doesNotContain(KEY);
    }

    @Test
    void aDeniedProposalCannotBeAcceptedAfterwards() throws Exception {
        Browser browser = signedIn();
        MODEL.play(propose("create", policy("denied", "{podSelector: {}, policyTypes: [Egress]}")));
        JsonNode proposal = proposal(ask(browser, "Lock the shop."));
        long before = writes();

        assertThat(body(browser.post("/api/assistant/proposals/" + proposal.path("id").asString() + "/deny", null),
                200).path("status").asString()).isEqualTo("DENIED");
        body(accept(browser, proposal), 409);
        assertThat(writes()).isEqualTo(before);

        MODEL.play(Reply.text("All right."));
        ask(browser, "Thanks.");
        assertThat(MODEL.requests.getFirst().toString()).contains("The person denied the proposal").doesNotContain("You denied");
    }

    @Test
    void aMistakeIsSentBackToTheModelAndNotShownToThePerson() throws Exception {
        Browser browser = signedIn();
        String misspelt = policy("oops", "{podSelector: {}, ingress: [{form: []}]}");
        MODEL.play(propose("create", misspelt));
        assertThat(ask(browser, "a")).extracting(Event::name).doesNotContain("proposal");
        assertThat(told()).contains("no field spec.ingress.form");

        MODEL.play(propose("create", policy("redis", "{podSelector: {}}")));
        ask(browser, "b");
        assertThat(told()).contains("already exists");

        MODEL.play(propose("update", policy("nobody", "{podSelector: {}}")));
        ask(browser, "c");
        assertThat(told()).contains("no policy nobody");

        MODEL.play(Reply.call("apply_policy", Map.of("yaml", misspelt)));
        assertThat(ask(browser, "d")).extracting(Event::name).doesNotContain("proposal", "error");
        assertThat(told()).startsWith("Error:");
    }

    @Test
    void aProposalIsShownAgainWhenItsEffectIsNoLongerTheSame() throws Exception {
        Browser browser = signedIn();
        MODEL.play(propose("create", policy("cache-out", "{podSelector: {matchLabels: {app: redis}}, "
                + "policyTypes: [Egress], egress: [{to: [{podSelector: {matchLabels: {app: api}}}]}]}")));
        JsonNode proposal = proposal(ask(browser, "Limit redis."));

        // Somebody else opens the way in the other direction, so the same text now does something else.
        body(browser.post("/api/policies/apply", Map.of("create", true, "yaml", policy("api-from-redis",
                "{podSelector: {matchLabels: {app: api}}, ingress: [{from: [{podSelector: {matchLabels: "
                        + "{app: redis}}}]}]}"))), 200);
        long before = writes();
        JsonNode again = body(accept(browser, proposal), 409);
        assertThat(writes()).isEqualTo(before);
        assertThat(again.path("proposal").path("revision").asInt()).isEqualTo(2);
        assertThat(again.path("proposal").path("effect")).isNotEqualTo(proposal.path("effect"));
        body(accept(browser, proposal), 409);
        assertThat(writes()).as("the old revision is no longer accepted").isEqualTo(before);
        body(accept(browser, again.path("proposal")), 200);
        assertThat(writes()).isEqualTo(before + 2);
    }

    @Test
    void aChangeKeepsTheMetadataAndIsRefusedWhenSomeoneElseChangedThePolicy() throws Exception {
        Browser browser = signedIn();
        body(browser.post("/api/policies/apply", Map.of("create", true, "yaml", """
                apiVersion: networking.k8s.io/v1
                kind: NetworkPolicy
                metadata: {name: theirs, namespace: shop, labels: {owner: them}}
                spec: {podSelector: {matchLabels: {app: web}}, policyTypes: [Ingress]}
                """)), 200);
        MODEL.play(propose("update", policy("theirs", "{podSelector: {matchLabels: {app: api}}}")));
        JsonNode proposal = proposal(ask(browser, "Change theirs."));
        assertThat(proposal.path("yaml").asString()).contains("owner: them", "app: api", "resourceVersion");
        assertThat(proposal.path("before").asString()).contains("app: web");

        String opened = browser.json("/api/policies/source?apiVersion=networking.k8s.io/v1&kind=NETWORK_POLICY"
                + "&namespace=shop&name=theirs").path("yaml").asString();
        body(browser.post("/api/policies/apply",
                Map.of("create", false, "yaml", opened.replace("owner: them", "owner: someone"))), 200);
        long before = writes();
        assertThat(body(accept(browser, proposal), 409).path("message").asString()).contains("changed or removed");
        assertThat(writes()).isEqualTo(before);
        assertThat(browser.json("/api/assistant").toString()).contains("\"OUTDATED\"");
    }

    @Test
    void everyReadingToolAnswers() throws Exception {
        Browser browser = signedIn();
        Map<Reply, String> expected = new LinkedHashMap<>();
        expected.put(Reply.call("cluster_overview", Map.of()), "\"name\":\"payments\"");
        expected.put(Reply.call("get_namespace", Map.of("namespace", "shop")), "podLabels");
        expected.put(Reply.call("list_policies", Map.of()), "no-egress");
        expected.put(Reply.call("list_policies", Map.of("namespace", "shop")), "allow-dns");
        expected.put(Reply.call("get_policy", Map.of("namespace", "shop", "name", "redis")), "kind: NetworkPolicy");
        expected.put(Reply.call("connections", Map.of("id", "w:shop/Deployment/redis")), "inbound");
        expected.put(Reply.call("explain", Map.of("from", "w:shop/Deployment/web", "to", "w:shop/Deployment/redis")),
                "BLOCKED");
        for (var call : expected.entrySet()) {
            MODEL.play(call.getKey());
            ask(browser, "Look.");
            assertThat(told()).doesNotStartWith("Error:").contains(call.getValue());
        }
        MODEL.play(Reply.call("get_namespace", Map.of("namespace", "nowhere")));
        ask(browser, "Look.");
        assertThat(told()).startsWith("Error:").contains("no namespace");
    }

    @Test
    void anAnswerCanBeStoppedAndOnlyOneIsWrittenAtATime() throws Exception {
        Browser browser = signedIn();
        MODEL.play(Reply.stuckAfter("Let me think"));
        var answer = CompletableFuture.supplyAsync(() -> {
            try {
                return ask(browser, "Take your time.");
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        for (int i = 0; i < 100 && MODEL.requests.isEmpty(); i++) {
            Thread.sleep(50);
        }
        assertThat(browser.post("/api/assistant/messages", Map.of("text", "And another.")).statusCode())
                .isEqualTo(409);
        assertThat(browser.delete("/api/assistant/conversation").statusCode()).isEqualTo(409);

        assertThat(browser.post("/api/assistant/stop", null).statusCode()).isEqualTo(204);
        assertThat(answer.get(5, TimeUnit.SECONDS)).extracting(Event::name).endsWith("done");
        assertThat(browser.json("/api/assistant").toString()).contains("Let me think", "Stopped.");
        assertThat(body(browser.delete("/api/assistant/conversation"), 200).path("entries").size()).isZero();
    }

    @Test
    void theEndpointIsCheckedAndRedirectsAreNotFollowed() throws Exception {
        Browser browser = signedIn();
        for (String address : List.of("http://169.254.169.254/v1", "https://metadata.google.internal/v1",
                "http://93.184.216.34/v1", "ftp://127.0.0.1/v1", "http://user:pw@127.0.0.1/v1")) {
            body(browser.put("/api/assistant/settings", Map.of("baseUrl", address, "model", "m")), 400);
        }

        MODEL.play(Reply.redirectTo(MODEL.url() + "/elsewhere"));
        List<Event> events = ask(browser, "Hello?");
        assertThat(events).anySatisfy(e -> assertThat(e.data().path("message").asString()).contains("redirect"));
        assertThat(MODEL.requests).hasSize(1);

        // A key stays with the address it was entered for.
        body(browser.put("/api/assistant/settings", Map.of("baseUrl", MODEL.url() + "/other", "model", "m")), 200);
        assertThat(browser.json("/api/assistant").path("hasKey").asBoolean()).isFalse();
    }
}
