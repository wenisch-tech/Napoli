package tech.wenisch.napoli.graph;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import tech.wenisch.napoli.model.Coverage;
import tech.wenisch.napoli.model.SnapshotBuilder;
import tech.wenisch.napoli.policy.InternetSpace;
import tech.wenisch.napoli.policy.State;

import java.util.List;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;

/** What counts as a way in from outside, and what policy makes of it. */
class WaysTest {

    private static final String NGINX = "gw:gate:ingress:nginx";
    private static final String ENVOY = "gw:gate:gateway:edge/main";

    // ---- manifests ------------------------------------------------------------------------

    private static String namespace(String name) {
        return """
                ---
                apiVersion: v1
                kind: Namespace
                metadata: {name: %s}
                """.formatted(name);
    }

    private static String pod(String namespace, String name, String labels) {
        return pod(namespace, name, labels, "");
    }

    private static String pod(String namespace, String name, String labels, String portExtra) {
        return """
                ---
                apiVersion: v1
                kind: Pod
                metadata: {name: %s, namespace: %s, labels: {app: %s%s}}
                spec:
                  containers: [{name: main, ports: [{name: http, containerPort: 8080%s}]}]
                status: {phase: Running, podIP: 10.1.0.1}
                """.formatted(name, namespace, name, labels.isEmpty() ? "" : ", " + labels, portExtra);
    }

    private static String service(String namespace, String name, String app, String rest) {
        return """
                ---
                apiVersion: v1
                kind: Service
                metadata: {name: %s, namespace: %s}
                spec: {selector: {app: %s}, ports: [{port: 80, targetPort: http}]%s}
                %s
                """.formatted(name, namespace, app, rest.startsWith("status") ? "" : rest,
                rest.startsWith("status") ? rest : "");
    }

    private static String loadBalancer(String namespace, String name, String app, String ip) {
        return """
                ---
                apiVersion: v1
                kind: Service
                metadata: {name: %s, namespace: %s}
                spec: {type: LoadBalancer, selector: {app: %s}, ports: [{port: 80, targetPort: http}]}
                status: {loadBalancer: {ingress: [{ip: %s}]}}
                """.formatted(name, namespace, app, ip);
    }

    private static String ingress(String namespace, String name, String className, String service, String address) {
        return """
                ---
                apiVersion: networking.k8s.io/v1
                kind: Ingress
                metadata: {name: %s, namespace: %s}
                spec:
                  ingressClassName: %s
                  rules: [{host: %s.example.com, http: {paths: [{path: /, backend: {service: {name: %s, port: {number: 80}}}}]}}]
                %s
                """.formatted(name, namespace, className, name, service,
                address == null ? "" : "status: {loadBalancer: {ingress: [{ip: " + address + "}]}}");
    }

    private static String deny(String namespace, String name) {
        return """
                ---
                apiVersion: networking.k8s.io/v1
                kind: NetworkPolicy
                metadata: {name: %s, namespace: %s}
                spec: {podSelector: {}, policyTypes: [Ingress]}
                """.formatted(name, namespace);
    }

    /** An app behind a Service, and an nginx controller in its own namespace. */
    private static final String APP = namespace("shop") + namespace("ingress") + pod("shop", "web", "")
            + service("shop", "web", "web", "") + pod("ingress", "nginx", "app.kubernetes.io/name: ingress-nginx");

    private static final String GATEWAY = namespace("shop") + namespace("edge") + pod("shop", "web", "")
            + service("shop", "web", "web", "")
            + pod("edge", "proxy", "gateway.envoyproxy.io/owning-gateway-name: main, "
            + "gateway.envoyproxy.io/owning-gateway-namespace: edge")
            + """
            ---
            apiVersion: gateway.networking.k8s.io/v1
            kind: Gateway
            metadata: {name: main, namespace: edge}
            spec: {gatewayClassName: envoy, listeners: [{name: http, port: 80, protocol: HTTP}]}
            """;

    private static String route(String name, String parents, String status) {
        return """
                ---
                apiVersion: gateway.networking.k8s.io/v1
                kind: HTTPRoute
                metadata: {name: %s, namespace: shop}
                spec:
                  parentRefs: [%s]
                  rules: [{backendRefs: [{name: web, port: 80}]}]
                %s
                """.formatted(name, parents, status);
    }

    private static ClusterGraph graph(String yaml, Consumer<SnapshotBuilder> extra) {
        SnapshotBuilder builder = SnapshotBuilder.fromYaml(yaml);
        extra.accept(builder);
        return new ClusterGraph(builder.build(), InternetSpace.DEFAULT_INTERNAL);
    }

    private static ClusterGraph graph(String yaml) {
        return graph(yaml, b -> {
        });
    }

    private static List<String> lines(ClusterGraph graph) {
        return graph.overview().links().stream()
                .filter(l -> l.from().equals("internet") || l.from().startsWith("gw:"))
                .map(l -> l.from() + " > " + l.to()).toList();
    }

    private static State internetIn(ClusterGraph graph, String namespace) {
        return graph.overview().namespaces().stream().filter(n -> n.name().equals(namespace)).findFirst()
                .orElseThrow().internetIn();
    }

    private static Views.Gateway node(ClusterGraph graph, String id) {
        return graph.overview().gateways().stream().filter(g -> g.id().equals(id)).findFirst().orElseThrow();
    }

    // ---- the six rules --------------------------------------------------------------------

    @Test
    void theAddressInTheStatusNamesTheEntranceAndThePathIsDrawnHopByHop() {
        ClusterGraph graph = graph(APP + loadBalancer("ingress", "nginx-lb", "nginx", "203.0.113.10")
                + ingress("shop", "shop", "nginx", "web", "203.0.113.10"));

        assertThat(lines(graph)).containsExactlyInAnyOrder(
                "internet > gw:in:ingress/nginx-lb", "gw:in:ingress/nginx-lb > " + NGINX,
                NGINX + " > gw:route:Ingress:shop/shop", "gw:route:Ingress:shop/shop > gw:svc:shop/web",
                "gw:svc:shop/web > ns:shop");
        assertThat(internetIn(graph, "shop")).isEqualTo(State.ALLOWED);
        assertThat(node(graph, "gw:in:ingress/nginx-lb").tags()).doesNotContain("private");
        assertThat(graph.focus("w:shop/Pod/web").ways()).singleElement()
                .satisfies(w -> assertThat(w.nodes()).endsWith("gw:svc:shop/web", "w:shop/Pod/web"));
        assertThat(graph.focus("ns:shop").ways()).extracting(Views.Way::nodes).containsExactly(List.of("internet",
                "gw:in:ingress/nginx-lb", NGINX, "gw:route:Ingress:shop/shop", "gw:svc:shop/web", "ns:shop"));
    }

    @Test
    void anAddressNoServiceHasIsALoadBalancerOutsideTheCluster() {
        ClusterGraph graph = graph(APP + ingress("shop", "shop", "nginx", "web", "198.51.100.7"));

        assertThat(lines(graph)).contains("internet > gw:in:outside:198.51.100.7",
                "gw:in:outside:198.51.100.7 > " + NGINX);
        assertThat(node(graph, "gw:in:outside:198.51.100.7").tags()).contains("outside");
        assertThat(internetIn(graph, "shop")).isEqualTo(State.ALLOWED);
    }

    @Test
    void aGatewaysProxiesAreKnownByTheirLabels() {
        ClusterGraph graph = graph(GATEWAY + loadBalancer("edge", "main", "proxy", "192.168.1.200")
                + route("web", "{name: main, namespace: edge}", ""));

        assertThat(lines(graph)).contains("internet > gw:in:edge/main", "gw:in:edge/main > " + ENVOY,
                ENVOY + " > gw:route:HTTPRoute:shop/web", "gw:svc:shop/web > ns:shop");
        assertThat(node(graph, "gw:in:edge/main").tags()).contains("private");
        assertThat(node(graph, ENVOY).details()).contains("Runs in edge", "HTTP 80");
    }

    @Test
    void anIngressControllerIsFoundByItsClassAndItsExposedService() {
        ClusterGraph graph = graph(APP + loadBalancer("ingress", "nginx-lb", "nginx", "203.0.113.10")
                + ingress("shop", "shop", "nginx", "web", null));

        assertThat(lines(graph)).contains("internet > gw:in:ingress/nginx-lb", "gw:in:ingress/nginx-lb > " + NGINX);
    }

    @Test
    void whatNothingExposesIsNoWayIn() {
        ClusterGraph graph = graph(APP + service("ingress", "nginx", "nginx", "")
                + ingress("shop", "shop", "nginx", "web", null));

        assertThat(lines(graph)).noneMatch(l -> l.startsWith("internet"));
        assertThat(node(graph, NGINX).tags()).contains("not-exposed", "closed");
        assertThat(internetIn(graph, "shop")).isNull();
        // The route and its Service are still shown, as what they are.
        assertThat(lines(graph)).contains(NGINX + " > gw:route:Ingress:shop/shop");
        assertThat(graph.explain("internet", "ns:shop").notes()).anyMatch(n -> n.contains("has a way in"));
    }

    @Test
    void anEntranceThatCannotBeReadIsUnknownNotAbsent() {
        ClusterGraph graph = graph(namespace("shop") + pod("shop", "web", "") + service("shop", "web", "web", "")
                        + ingress("shop", "shop", "nginx", "web", null),
                b -> b.missing(Coverage.Source.SERVICES, "ingress").missing(Coverage.Source.PODS, "ingress"));

        assertThat(graph.overview().links()).anyMatch(l -> l.from().equals("internet") && l.to().equals(NGINX)
                && l.state() == State.UNKNOWN);
        assertThat(node(graph, NGINX).tags()).contains("unseen").doesNotContain("not-exposed");
        assertThat(internetIn(graph, "shop")).isEqualTo(State.UNKNOWN);
        assertThat(graph.explain("internet", "ns:shop").state()).isEqualTo(State.UNKNOWN);
        assertThat(graph.overview().cluster().warnings()).anyMatch(w -> w.contains("Services"));
    }

    // ---- what policy makes of the path ----------------------------------------------------

    @Test
    void aLockedDoorAtTheFirstHopBlocksTheWholeWay() {
        ClusterGraph graph = graph(APP + loadBalancer("ingress", "nginx-lb", "nginx", "203.0.113.10")
                + ingress("shop", "shop", "nginx", "web", "203.0.113.10") + deny("ingress", "closed"));

        assertThat(internetIn(graph, "shop")).isEqualTo(State.BLOCKED);
        assertThat(lines(graph)).noneMatch(l -> l.startsWith("internet"));
        var why = graph.explain("internet", "ns:shop");
        assertThat(why.state()).isEqualTo(State.BLOCKED);
        assertThat(why.ingress().pod()).isEqualTo("nginx");
        assertThat(why.notes()).anyMatch(n -> n.contains("first hop"));
        assertThat(node(graph, NGINX).tags()).contains("blocked");
    }

    @Test
    void onlyTheGatewaysOwnControllerCountsAsTheSender() {
        String onlyTraefik = """
                ---
                apiVersion: networking.k8s.io/v1
                kind: NetworkPolicy
                metadata: {name: from-traefik, namespace: shop}
                spec:
                  podSelector: {}
                  ingress: [{from: [{namespaceSelector: {matchLabels: {kubernetes.io/metadata.name: traefik}}}]}]
                """;
        ClusterGraph graph = graph(APP + namespace("traefik")
                + pod("traefik", "traefik", "app.kubernetes.io/name: traefik")
                + loadBalancer("ingress", "nginx-lb", "nginx", "203.0.113.10")
                + loadBalancer("traefik", "traefik-lb", "traefik", "203.0.113.11")
                + ingress("shop", "viaNginx", "nginx", "web", null) + onlyTraefik);

        assertThat(internetIn(graph, "shop")).isEqualTo(State.BLOCKED);
    }

    @Test
    void aRouteHangsOnEveryGatewayItNamesAndOneThatRefusesItLeadsNowhere() {
        String second = pod("edge", "other", "gateway.networking.k8s.io/gateway-name: internal") + """
                ---
                apiVersion: gateway.networking.k8s.io/v1
                kind: Gateway
                metadata: {name: internal, namespace: edge}
                spec: {gatewayClassName: envoy, listeners: [{name: http, port: 80, protocol: HTTP}]}
                """;
        ClusterGraph graph = graph(GATEWAY + second + loadBalancer("edge", "main", "proxy", "203.0.113.5")
                + loadBalancer("edge", "internal", "other", "203.0.113.6")
                + route("both", "{name: main, namespace: edge}, {name: internal, namespace: edge}", """
                status:
                  parents:
                  - parentRef: {name: internal, namespace: edge}
                    conditions: [{type: Accepted, status: "False"}]
                """));

        String route = "gw:route:HTTPRoute:shop/both";
        assertThat(lines(graph)).contains(ENVOY + " > " + route, "gw:gate:gateway:edge/internal > " + route);
        assertThat(graph.focus("ns:shop").ways()).extracting(Views.Way::nodes)
                .allMatch(nodes -> nodes.contains(ENVOY)).isNotEmpty();
    }

    /**
     * A web application firewall as a second gateway: it has no address of its own, the first one routes
     * to its Service, and it serves its own Ingresses from there.
     */
    private static final String BEHIND = namespace("edge") + namespace("waf") + namespace("shop")
            + pod("shop", "web", "") + service("shop", "web", "web", "")
            + pod("waf", "bunkerweb", "app.kubernetes.io/name: bunkerweb, bunkerweb.io/component: bunkerweb")
            + pod("waf", "database", "app.kubernetes.io/name: bunkerweb, bunkerweb.io/component: mariadb")
            + service("waf", "bunkerweb-external", "bunkerweb", "")
            + pod("edge", "proxy", "gateway.envoyproxy.io/owning-gateway-name: main, "
            + "gateway.envoyproxy.io/owning-gateway-namespace: edge")
            + loadBalancer("edge", "main", "proxy", "203.0.113.5")
            + """
            ---
            apiVersion: gateway.networking.k8s.io/v1
            kind: Gateway
            metadata: {name: main, namespace: edge}
            spec: {gatewayClassName: envoy, listeners: [{name: http, port: 80, protocol: HTTP}]}
            status: {addresses: [{value: 203.0.113.5}]}
            ---
            apiVersion: gateway.networking.k8s.io/v1
            kind: HTTPRoute
            metadata: {name: front, namespace: edge}
            spec:
              parentRefs: [{name: main}]
              rules: [{backendRefs: [{name: bunkerweb-external, namespace: waf, port: 80}]}]
            """
            + ingress("shop", "shop", "bunkerweb", "web", null);

    private static final String WAF = "gw:gate:ingress:bunkerweb";

    @Test
    void aGatewayBehindAnothersRouteIsReachedThroughIt() {
        ClusterGraph graph = graph(BEHIND);

        assertThat(lines(graph)).contains(
                "gw:gate:gateway:edge/main > gw:route:HTTPRoute:edge/front",
                "gw:route:HTTPRoute:edge/front > " + WAF + "",
                WAF + " > gw:route:Ingress:shop/shop",
                "gw:route:Ingress:shop/shop > gw:svc:shop/web",
                "gw:svc:shop/web > ns:shop");
        assertThat(internetIn(graph, "shop")).isEqualTo(State.ALLOWED);
        assertThat(node(graph, WAF).tags()).doesNotContain("not-exposed", "closed");
        assertThat(node(graph, WAF).tier()).isEqualTo(1);
        assertThat(node(graph, "gw:route:Ingress:shop/shop").tier()).isEqualTo(1);
        // The whole way, object by object.
        assertThat(graph.focus("w:shop/Pod/web").ways()).singleElement().satisfies(way -> assertThat(way.nodes())
                .containsExactly("internet", "gw:in:edge/main", "gw:gate:gateway:edge/main",
                        "gw:route:HTTPRoute:edge/front", "gw:svc:waf/bunkerweb-external", WAF,
                        "gw:route:Ingress:shop/shop", "gw:svc:shop/web", "w:shop/Pod/web"));
    }

    @Test
    void theInnerGatewayIsReachedOnlyByTheRoutesThatAdmitItsHostName() {
        String named = BEHIND.replace("parentRefs: [{name: main}]", "parentRefs: [{name: main}]\n  hostnames: [shop.example.com]");
        ClusterGraph graph = graph(named + """
                ---
                apiVersion: gateway.networking.k8s.io/v1
                kind: HTTPRoute
                metadata: {name: other, namespace: edge}
                spec:
                  parentRefs: [{name: main}]
                  hostnames: [mail.example.com]
                  rules: [{backendRefs: [{name: bunkerweb-external, namespace: waf, port: 80}]}]
                """);

        assertThat(graph.focus("w:shop/Pod/web").ways()).singleElement().satisfies(way -> assertThat(way.nodes())
                .contains("gw:route:HTTPRoute:edge/front").doesNotContain("gw:route:HTTPRoute:edge/other"));
    }

    @Test
    void aLockedDoorOnEitherSideOfTheInnerGatewayBlocksTheWholeWay() {
        ClusterGraph beyond = graph(BEHIND + deny("shop", "closed"));
        assertThat(internetIn(beyond, "shop")).isEqualTo(State.BLOCKED);
        assertThat(beyond.explain("internet", "gw:route:Ingress:shop/shop").state()).isEqualTo(State.BLOCKED);
        assertThat(beyond.explain("internet", WAF).state()).isEqualTo(State.ALLOWED);

        ClusterGraph before = graph(BEHIND + deny("waf", "closed"));
        assertThat(internetIn(before, "shop")).isEqualTo(State.BLOCKED);
        assertThat(before.explain("internet", WAF).state()).isEqualTo(State.BLOCKED);
        assertThat(before.explain("internet", "w:shop/Pod/web").state()).isEqualTo(State.BLOCKED);
        assertThat(lines(before)).noneMatch(line -> line.contains("> " + WAF));
    }

    @Test
    void aGatewayThatDoesNotExistLeadsNowhereAndOneThatCannotBeReadIsUnknown() {
        String yaml = namespace("shop") + pod("shop", "web", "") + service("shop", "web", "web", "")
                + route("web", "{name: main, namespace: shop}", "");

        ClusterGraph missing = graph(yaml);
        assertThat(node(missing, "gw:gate:gateway:shop/main").tags()).contains("missing", "closed");
        assertThat(internetIn(missing, "shop")).isNull();

        ClusterGraph unreadable = graph(yaml, b -> b.missing(Coverage.Source.GATEWAYS, "shop")
                .missing(Coverage.Source.SERVICES, "edge"));
        assertThat(node(unreadable, "gw:gate:gateway:shop/main").tags()).contains("unreadable", "unseen");
        assertThat(internetIn(unreadable, "shop")).isEqualTo(State.UNKNOWN);
    }

    // ---- other entrances ------------------------------------------------------------------

    @Test
    void aClusterServiceAloneIsNoWayInButANodePortAndAHostPortAre() {
        ClusterGraph graph = graph(namespace("a") + namespace("b") + namespace("c")
                + pod("a", "quiet", "") + service("a", "quiet", "quiet", "")
                + pod("b", "debug", "") + service("b", "debug", "debug", ", type: NodePort")
                + pod("c", "agent", "", ", hostPort: 9100")
                + """
                ---
                apiVersion: v1
                kind: Node
                metadata: {name: one}
                status: {addresses: [{type: InternalIP, address: 10.0.0.5}]}
                """);

        assertThat(internetIn(graph, "a")).isNull();
        assertThat(lines(graph)).contains("internet > gw:in:b/debug", "gw:in:b/debug > gw:svc:b/debug",
                "gw:svc:b/debug > ns:b", "internet > gw:in:host:c/Pod/agent", "gw:in:host:c/Pod/agent > ns:c");
        assertThat(node(graph, "gw:in:b/debug").kind()).isEqualTo("NodePort");
        assertThat(node(graph, "gw:in:b/debug").tags()).contains("private");
        assertThat(node(graph, "gw:in:host:c/Pod/agent").kind()).isEqualTo("Host port");
    }

    @ParameterizedTest
    @EnumSource(Coverage.Source.class)
    void nothingIsCalledNotExposedWhileSomethingCouldNotBeRead(Coverage.Source source) {
        if (source == Coverage.Source.GATEWAYS) {
            return; // A Gateway matters only through the routes that name it, which are checked above.
        }
        ClusterGraph graph = graph(namespace("shop") + pod("shop", "web", ""), b -> b.missing(source, "shop"));
        assertThat(internetIn(graph, "shop")).isEqualTo(State.UNKNOWN);
        assertThat(graph.namespace("shop").workloads().getFirst().internetIn()).isEqualTo(State.UNKNOWN);
    }
}
