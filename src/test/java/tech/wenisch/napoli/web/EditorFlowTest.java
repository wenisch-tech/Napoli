package tech.wenisch.napoli.web;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import tech.wenisch.napoli.fake.FakeCluster;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** Editing policies, against a simulated cluster that keeps what is written to it. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "napoli.clusters.allow-http=true",
        "napoli.login-attempts-per-minute=1000",
        "server.servlet.session.cookie.secure=false"})
@ExtendWith(OutputCaptureExtension.class)
class EditorFlowTest {

    private static final JsonMapper JSON = new JsonMapper();
    private static final FakeCluster CLUSTER = start();
    private static final String SOURCE =
            "/api/policies/source?apiVersion=networking.k8s.io/v1&kind=NETWORK_POLICY&namespace=shop&name=";

    @LocalServerPort
    private int port;

    private static FakeCluster start() {
        try {
            return FakeCluster.demo();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @AfterAll
    static void stop() {
        CLUSTER.close();
    }

    private static String policy(String name, String marker) {
        return """
                apiVersion: networking.k8s.io/v1
                kind: NetworkPolicy
                metadata: {name: %s, namespace: shop, labels: {note: %s}}
                spec: {podSelector: {matchLabels: {app: web}}, policyTypes: [Ingress]}
                """.formatted(name, marker);
    }

    private static JsonNode body(HttpResponse<String> response, int status) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
        return response.body().isEmpty() ? null : JSON.readTree(response.body());
    }

    private static Map<String, Object> change(String yaml, boolean create) {
        return Map.of("yaml", yaml, "create", create);
    }

    private static long writes() {
        return CLUSTER.requests.stream().filter(r -> r.matches("(POST|PUT|DELETE) .*networkpolicies.*")).count();
    }

    @Test
    void aPolicyCanBeTriedCreatedChangedAndDeleted(CapturedOutput output) throws Exception {
        Browser browser = new Browser(port, CLUSTER.url());
        browser.signIn("demo");

        long before = writes();
        JsonNode effect = body(browser.post("/api/policies/preview",
                Map.of("yaml", policy("lock-web", "secret-marker"))), 200);
        assertThat(effect.path("changes")).isNotNull();
        assertThat(writes()).as("a preview writes nothing, not even a dry run").isEqualTo(before);

        body(browser.post("/api/policies/apply", change(policy("lock-web", "secret-marker"), true)), 200);
        assertThat(CLUSTER.requests).contains(
                "POST /apis/networking.k8s.io/v1/namespaces/shop/networkpolicies (dry run)",
                "POST /apis/networking.k8s.io/v1/namespaces/shop/networkpolicies");
        assertThat(browser.json("/api/policies").toString()).contains("lock-web");
        body(browser.post("/api/policies/apply", change(policy("lock-web", "secret-marker"), true)), 409);

        JsonNode source = browser.json(SOURCE + "lock-web");
        String opened = source.path("yaml").asString();
        assertThat(source.path("intent").path("name").asString()).isEqualTo("lock-web");
        assertThat(opened).contains("resourceVersion", "napoli.wenisch.tech/created-by: napoli");

        String changed = opened.replace("secret-marker", "second");
        body(browser.post("/api/policies/apply", change(changed, false)), 200);
        // The same text again is now based on an old version.
        JsonNode conflict = body(browser.post("/api/policies/apply", change(changed, false)), 409);
        assertThat(conflict.path("message").asString()).contains("changed by someone else");

        String delete = "/api/policies?apiVersion=networking.k8s.io/v1&kind=NETWORK_POLICY&namespace=shop&name=lock-web";
        body(browser.delete(delete + "&resourceVersion=" + source.path("resourceVersion").asString()), 409);
        body(browser.delete(delete + "&resourceVersion="
                + browser.json(SOURCE + "lock-web").path("resourceVersion").asString()), 204);
        assertThat(browser.json("/api/policies").toString()).doesNotContain("lock-web");

        assertThat(output.getAll()).contains("demo-admin created NetworkPolicy shop/lock-web",
                "demo-admin deleted NetworkPolicy shop/lock-web").doesNotContain("secret-marker");
    }

    @Test
    void theFormCanMendATextThatCouldNotBeApplied() throws Exception {
        Browser browser = new Browser(port, CLUSTER.url());
        browser.signIn("demo");
        Map<String, Object> intent = Map.of("namespace", "shop", "name", "fixed", "pods", Map.of(),
                "egress", Map.of("rules", List.of()));
        JsonNode written = body(browser.post("/api/policies/render",
                Map.of("intent", intent, "base", policy("Not A Name", "kept"))), 200);
        assertThat(written.path("yaml").asString()).contains("name: fixed", "note: kept");
        JsonNode read = body(browser.post("/api/policies/parse", Map.of("yaml", written.path("yaml").asString())), 200);
        assertThat(read.path("name").asString()).isEqualTo("fixed");
        assertThat(read.path("intent").path("egress").path("rules").size()).isZero();
    }

    @Test
    void whatTheClusterRefusesIsSaidPlainly() throws Exception {
        Browser browser = new Browser(port, CLUSTER.url());
        browser.signIn("demo");
        JsonNode refused = body(browser.post("/api/policies/apply",
                change(policy("odd", "x").replace("policyTypes", "polcyTypes"), true)), 422);
        assertThat(refused.path("message").asString()).contains("unknown field");
        assertThat(browser.json("/api/policies").toString()).doesNotContain("\"odd\"");
    }

    @Test
    void peopleCanOnlyDoWhatTheirAccountMay() throws Exception {
        Browser browser = new Browser(port, CLUSTER.url());
        body(browser.post("/api/session",
                Map.of("method", "token", "apiUrl", CLUSTER.url(), "token", "team-shop", "namespaces", "shop")), 200);
        JsonNode refused = body(browser.delete("/api/policies?apiVersion=networking.k8s.io/v1&kind=NETWORK_POLICY"
                + "&namespace=shop&name=default-deny&resourceVersion=1"), 403);
        assertThat(refused.path("message").asString()).contains("may not delete");
        body(browser.post("/api/policies/apply",
                change(policy("mine", "x").replace("namespace: shop", "namespace: data"), true)), 403);
    }

    @Test
    void nothingButPoliciesCanBeWritten() throws Exception {
        Browser browser = new Browser(port, CLUSTER.url());
        browser.signIn("demo");
        long before = CLUSTER.requests.size();
        body(browser.post("/api/policies/apply",
                change("apiVersion: v1\nkind: Secret\nmetadata: {name: x, namespace: shop}", true)), 400);
        assertThat(CLUSTER.requests).hasSize((int) before);
    }

    @Test
    void writingNeedsTheCsrfTokenAndASession() throws Exception {
        assertThat(new Browser(port, CLUSTER.url()).post("/api/policies/apply", change(policy("a", "x"), true)).statusCode())
                .isEqualTo(401);
        Browser browser = new Browser(port, CLUSTER.url());
        browser.signIn("demo");
        assertThat(browser.client.send(HttpRequest.newBuilder(browser.uri("/api/policies/apply"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(change(policy("a", "x"), true))))
                .build(), HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(403);
    }
}
