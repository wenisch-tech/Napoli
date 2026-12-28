package tech.wenisch.napoli.web;

import com.sun.net.httpserver.HttpServer;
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
import java.net.CookieManager;
import java.net.HttpCookie;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "napoli.clusters.allow-http=true",
        "napoli.login-attempts-per-minute=1000",
        "server.servlet.session.cookie.secure=false"})
@ExtendWith(OutputCaptureExtension.class)
class SessionFlowTest {

    private static final JsonMapper JSON = new JsonMapper();
    private static final FakeCluster CLUSTER = start();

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

    /** A browser: keeps cookies and sends the CSRF token back. */
    private final class Browser {
        private final CookieManager cookies = new CookieManager();
        private final HttpClient client = HttpClient.newBuilder().cookieHandler(cookies).build();

        HttpResponse<String> get(String path) throws Exception {
            return client.send(HttpRequest.newBuilder(uri(path)).build(), HttpResponse.BodyHandlers.ofString());
        }

        HttpResponse<String> post(String path, Object body) throws Exception {
            get("/api/session/options");
            String csrf = cookies.getCookieStore().getCookies().stream()
                    .filter(c -> c.getName().equals("XSRF-TOKEN"))
                    .map(HttpCookie::getValue).findFirst().orElse("");
            return client.send(HttpRequest.newBuilder(uri(path))
                    .header("Content-Type", "application/json")
                    .header("X-XSRF-TOKEN", csrf)
                    .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)))
                    .build(), HttpResponse.BodyHandlers.ofString());
        }

        HttpResponse<String> signIn(String token) throws Exception {
            return post("/api/session", Map.of("method", "token", "apiUrl", CLUSTER.url(), "token", token));
        }

        JsonNode json(String path) throws Exception {
            HttpResponse<String> response = get(path);
            assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
            return JSON.readTree(response.body());
        }

        private URI uri(String path) {
            return URI.create("http://127.0.0.1:" + port + path);
        }
    }

    private static JsonNode named(JsonNode array, String field, String value) {
        for (JsonNode item : array) {
            if (item.path(field).asString("").equals(value)) {
                return item;
            }
        }
        throw new AssertionError("No " + field + "=" + value + " in " + array);
    }

    @Test
    void apiNeedsASession() throws Exception {
        assertThat(new Browser().get("/api/map").statusCode()).isEqualTo(401);
        assertThat(new Browser().get("/").statusCode()).isEqualTo(302);
    }

    @Test
    void signInNeedsTheCsrfToken() throws Exception {
        Browser browser = new Browser();
        HttpResponse<String> response = browser.client.send(HttpRequest.newBuilder(browser.uri("/api/session"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{}"))
                .build(), HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isIn(401, 403);
    }

    @Test
    void aWrongTokenIsRefusedAndNeverLogged(CapturedOutput output) throws Exception {
        HttpResponse<String> response = new Browser().signIn("wrong-secret-token");
        assertThat(response.statusCode()).isEqualTo(400);
        assertThat(response.body()).contains("did not accept").doesNotContain("wrong-secret-token");
        assertThat(output.getAll()).doesNotContain("wrong-secret-token");
    }

    @Test
    void administratorSeesTheClusterAndWhy() throws Exception {
        Browser browser = new Browser();
        HttpResponse<String> signedIn = browser.signIn("demo");
        assertThat(signedIn.statusCode()).as(signedIn.body()).isEqualTo(200);
        assertThat(signedIn.body()).contains("demo-admin").doesNotContain("Bearer");

        JsonNode map = browser.json("/api/map");
        assertThat(map.path("cluster").path("cni").asString()).isEqualTo("Calico");
        assertThat(named(map.path("namespaces"), "name", "shop").path("ingress").asString()).isEqualTo("ALL");
        assertThat(named(map.path("namespaces"), "name", "legacy").path("ingress").asString()).isEqualTo("NONE");
        assertThat(named(map.path("namespaces"), "name", "shop").path("internetOut").asString()).isEqualTo("BLOCKED");
        assertThat(named(map.path("namespaces"), "name", "shop").path("internetIn").asString()).isEqualTo("ALLOWED");
        assertThat(named(map.path("namespaces"), "name", "payments").path("internetOut").asString())
                .isEqualTo("LIMITED");
        assertThat(named(map.path("gateways"), "name", "Ingress nginx").path("targets").toString())
                .contains("w:shop/Deployment/web");

        // Every way in is the path it takes, and a ClusterIP Service alone is none.
        assertThat(map.path("links").valueStream().filter(l -> l.path("from").asString().equals("internet"))
                .map(l -> l.path("to").asString()))
                .containsExactlyInAnyOrder("gw:in:ingress-nginx/ingress-nginx", "gw:in:legacy/monolith",
                        "gw:in:envoy-gateway-system/envoy-intranet", "gw:in:sandbox/scratch-debug");
        assertThat(named(map.path("gateways"), "id", "gw:gate:ingress:traefik").path("tags").toString())
                .contains("not-exposed");
        assertThat(named(map.path("gateways"), "id", "gw:route:HTTPRoute:shop/api-docs").path("tags").toString())
                .contains("not-accepted");
        assertThat(named(map.path("gateways"), "id", "gw:in:envoy-gateway-system/envoy-intranet").path("tags")
                .toString()).contains("private");
        assertThat(named(map.path("gateways"), "id", "gw:route:TCPRoute:data/postgres").path("tags").toString())
                .contains("blocked");
        assertThat(named(map.path("namespaces"), "name", "data").path("internetIn").asString()).isEqualTo("BLOCKED");

        JsonNode focus = browser.json("/api/focus?id=w:shop/Deployment/api");
        assertThat(named(focus.path("inbound"), "name", "web").path("state").asString()).isEqualTo("LIMITED");
        assertThat(named(focus.path("outbound"), "name", "postgres").path("ports").asString()).isEqualTo("TCP 5432");
        assertThat(named(focus.path("outbound"), "id", "internet").path("state").asString()).isEqualTo("BLOCKED");

        JsonNode why = browser.json("/api/explain?from=w:batch/Deployment/reports&to=w:data/Deployment/postgres");
        assertThat(why.path("state").asString()).isEqualTo("BLOCKED");
        assertThat(why.path("egress").path("lines").toString()).contains("no-egress");
        assertThat(why.path("ingress").path("lines").toString()).contains("postgres");

        // Traffic gets as far as the gateway, and policy stops it behind the route.
        assertThat(browser.json("/api/explain?from=internet&to=gw:gate:gateway:envoy-gateway-system/intranet")
                .path("state").asString()).isEqualTo("ALLOWED");
        for (String beyond : List.of("gw:route:HTTPRoute:payments/checkout", "gw:svc:payments/checkout")) {
            assertThat(browser.json("/api/explain?from=internet&to=" + beyond).path("state").asString())
                    .as(beyond).isEqualTo("BLOCKED");
        }

        assertThat(browser.json("/api/policy?kind=NETWORK_POLICY&namespace=data&name=postgres").path("yaml")
                .asString()).contains("kind: NetworkPolicy");
        var shop = browser.json("/api/namespaces/shop");
        assertThat(shop.path("workloads")).hasSize(3);
        // Connections across the namespace wall are reported per workload.
        assertThat(shop.path("external").valueStream()
                .map(l -> l.path("from").asString() + " > " + l.path("to").asString()))
                .contains("w:shop/Deployment/api > ns:data")
                .noneMatch(l -> l.startsWith("ns:sandbox > w:shop"));
        for (String id : List.of("internet", "ns:shop", "gw:gate:ingress:nginx", "gw:in:legacy/monolith")) {
            assertThat(browser.json("/api/focus?id=" + id).path("id").asString()).isEqualTo(id);
        }
    }

    @Test
    void aNamespaceUserSeesOnlyTheirNamespaceAndUnknownsStayUnknown() throws Exception {
        Browser browser = new Browser();
        HttpResponse<String> signedIn = browser.post("/api/session",
                Map.of("method", "token", "apiUrl", CLUSTER.url(), "token", "team-shop", "namespaces", "shop"));
        assertThat(signedIn.statusCode()).as(signedIn.body()).isEqualTo(200);

        JsonNode map = browser.json("/api/map");
        assertThat(map.path("cluster").path("restricted").asBoolean()).isTrue();
        assertThat(map.path("namespaces")).hasSize(1);
        assertThat(named(map.path("namespaces"), "name", "shop").path("internetOut").asString()).isEqualTo("BLOCKED");
        assertThat(browser.get("/api/namespaces/data").statusCode()).isEqualTo(404);
        // The controller behind shop's Ingress is in a namespace this account cannot see.
        assertThat(named(map.path("namespaces"), "name", "shop").path("internetIn").asString()).isEqualTo("UNKNOWN");
        assertThat(named(map.path("gateways"), "id", "gw:gate:ingress:nginx").path("tags").toString())
                .contains("unseen");
    }

    @Test
    void withoutServicesAndRoutesNothingIsCalledNotExposed() throws Exception {
        Browser browser = new Browser();
        assertThat(browser.signIn("no-routing").statusCode()).isEqualTo(200);

        JsonNode map = browser.json("/api/map");
        assertThat(named(map.path("namespaces"), "name", "shop").path("internetIn").asString()).isEqualTo("UNKNOWN");
        assertThat(named(map.path("namespaces"), "name", "batch").path("internetIn").asString()).isEqualTo("UNKNOWN");
        assertThat(map.path("gateways")).isEmpty();
        assertThat(map.path("cluster").path("warnings").toString())
                .contains("Services", "Ingresses", "Gateways", "Gateway API routes");
    }

    @Test
    void sessionsDoNotShareData() throws Exception {
        Browser admin = new Browser();
        Browser developer = new Browser();
        admin.signIn("demo");
        admin.json("/api/map");
        developer.post("/api/session",
                Map.of("method", "token", "apiUrl", CLUSTER.url(), "token", "team-shop", "namespaces", "shop"));
        assertThat(developer.json("/api/map").path("namespaces")).hasSize(1);
        assertThat(admin.json("/api/map").path("namespaces").size()).isGreaterThan(5);
    }

    @Test
    void signingOutEndsTheSession() throws Exception {
        Browser browser = new Browser();
        browser.signIn("demo");
        browser.get("/api/session/options");
        String csrf = browser.cookies.getCookieStore().getCookies().stream()
                .filter(c -> c.getName().equals("XSRF-TOKEN")).map(HttpCookie::getValue).findFirst().orElseThrow();
        assertThat(browser.client.send(HttpRequest.newBuilder(browser.uri("/api/session"))
                .header("X-XSRF-TOKEN", csrf).DELETE().build(), HttpResponse.BodyHandlers.ofString()).statusCode())
                .isEqualTo(204);
        assertThat(browser.get("/api/map").statusCode()).isEqualTo(401);
    }

    @Test
    void redirectsAreNotFollowedSoTheTokenStaysPut() throws Exception {
        List<String> stolen = new ArrayList<>();
        HttpServer elsewhere = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        elsewhere.createContext("/", exchange -> {
            stolen.add(String.valueOf(exchange.getRequestHeaders().getFirst("Authorization")));
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        HttpServer redirecting = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        redirecting.createContext("/", exchange -> {
            exchange.getResponseHeaders().set("Location",
                    "http://127.0.0.1:" + elsewhere.getAddress().getPort() + exchange.getRequestURI());
            exchange.sendResponseHeaders(307, -1);
            exchange.close();
        });
        elsewhere.start();
        redirecting.start();
        try {
            HttpResponse<String> response = new Browser().post("/api/session", Map.of("method", "token",
                    "apiUrl", "http://127.0.0.1:" + redirecting.getAddress().getPort(), "token", "redirect-me"));
            assertThat(response.statusCode()).isEqualTo(400);
            assertThat(stolen).isEmpty();
        } finally {
            elsewhere.stop(0);
            redirecting.stop(0);
        }
    }

    @Test
    void metadataAddressesAreRefused() throws Exception {
        HttpResponse<String> response = new Browser().post("/api/session",
                Map.of("method", "token", "apiUrl", "https://169.254.169.254", "token", "x"));
        assertThat(response.statusCode()).isEqualTo(400);
        assertThat(response.body()).contains("not allowed");
    }
}
