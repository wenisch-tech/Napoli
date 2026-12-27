package tech.wenisch.napoli.web;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tech.wenisch.napoli.fake.FakeCluster;
import tech.wenisch.napoli.fake.FakeModel;
import tech.wenisch.napoli.fake.FakeModel.Reply;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** An endpoint the administrator provides, as with the Helm chart: nobody can point Napoli elsewhere. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "napoli.clusters.allow-http=true",
        "napoli.assistant.allow-custom=false",
        "napoli.assistant.model=provided-model",
        "napoli.assistant.api-key=sk-admin-key",
        "server.servlet.session.cookie.secure=false"})
class AssistantProvidedTest {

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

    @DynamicPropertySource
    static void endpoint(DynamicPropertyRegistry registry) {
        registry.add("napoli.assistant.base-url", MODEL::url);
    }

    @AfterAll
    static void stop() {
        CLUSTER.close();
        MODEL.close();
    }

    @Test
    void theAdministratorsEndpointIsUsedAndCannotBeReplaced() throws Exception {
        Browser browser = new Browser(port, CLUSTER.url());
        browser.signIn("demo");

        var state = browser.json("/api/assistant");
        assertThat(state.path("custom").asBoolean()).isFalse();
        assertThat(state.path("provided").asBoolean()).isTrue();
        assertThat(state.toString()).doesNotContain("sk-admin-key");
        assertThat(browser.put("/api/assistant/settings", Map.of("baseUrl", "https://example.com/v1", "model", "x"))
                .statusCode()).isEqualTo(403);

        // Testing with another address tests the provided one, so the key cannot be sent elsewhere.
        assertThat(browser.post("/api/assistant/test", Map.of("baseUrl", "https://example.com/v1", "model", "x"))
                .statusCode()).isEqualTo(200);
        assertThat(browser.post("/api/assistant/messages", Map.of("text", "hi")).body()).contains("Hel");
        assertThat(MODEL.keys).containsOnly("Bearer sk-admin-key");
        assertThat(MODEL.requests.getLast().path("model").asString()).isEqualTo("provided-model");
    }

    @Test
    void someoneWhoIsNotSignedInGetsNothing() throws Exception {
        Browser browser = new Browser(port, CLUSTER.url());
        assertThat(browser.get("/api/assistant").statusCode()).isEqualTo(401);
        assertThat(browser.post("/api/assistant/messages", Map.of("text", "hi")).statusCode()).isEqualTo(401);
    }
}
