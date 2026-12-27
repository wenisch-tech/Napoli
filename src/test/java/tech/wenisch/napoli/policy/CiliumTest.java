package tech.wenisch.napoli.policy;

import org.junit.jupiter.api.Test;
import tech.wenisch.napoli.model.Cni;

import static org.assertj.core.api.Assertions.assertThat;
import static tech.wenisch.napoli.policy.Cluster.tcp;
import static tech.wenisch.napoli.policy.State.ALLOWED;
import static tech.wenisch.napoli.policy.State.BLOCKED;
import static tech.wenisch.napoli.policy.State.LIMITED;

class CiliumTest {

    private static String cnp(String namespace, String name, String spec) {
        return """
                ---
                apiVersion: cilium.io/v2
                kind: CiliumNetworkPolicy
                metadata: {name: %s, namespace: %s}
                spec:
                """.formatted(name, namespace) + spec.indent(2);
    }

    private static Cluster cilium(String manifests) {
        return Cluster.with(manifests, Cni.CILIUM);
    }

    @Test
    void allowedEndpointsStayInTheNamespaceUnlessNamed() {
        Cluster local = cilium(cnp("data", "db", """
                endpointSelector: {matchLabels: {app: db}}
                ingress:
                - fromEndpoints: [{}]
                """));
        assertThat(local.between("api", "db").state()).isEqualTo(BLOCKED);

        Cluster remote = cilium(cnp("data", "db", """
                endpointSelector: {matchLabels: {app: db}}
                ingress:
                - fromEndpoints:
                  - matchLabels: {app: api, "k8s:io.kubernetes.pod.namespace": shop}
                  toPorts: [{ports: [{port: "5432", protocol: TCP}]}]
                """));
        assertThat(remote.between("api", "db").known().allowed()).isEqualTo(tcp(5432));
        assertThat(remote.between("web", "db").state()).isEqualTo(BLOCKED);
    }

    @Test
    void emptyRuleIsDefaultDeny() {
        Cluster cluster = cilium(cnp("shop", "deny", """
                endpointSelector: {}
                ingress: [{}]
                """));
        assertThat(cluster.between("web", "api").state()).isEqualTo(BLOCKED);
        assertThat(cluster.fromInternet("web").state()).isEqualTo(BLOCKED);
        assertThat(cluster.toInternet("web").state()).isEqualTo(ALLOWED);
    }

    @Test
    void denyWinsOverAllow() {
        Cluster cluster = cilium(cnp("shop", "rules", """
                endpointSelector: {matchLabels: {app: api}}
                ingress:
                - fromEntities: [all]
                ingressDeny:
                - fromEndpoints: [{matchLabels: {app: web}}]
                """));
        assertThat(cluster.between("web", "api").state()).isEqualTo(BLOCKED);
        assertThat(cluster.between("worker", "api").state()).isEqualTo(ALLOWED);
    }

    @Test
    void worldEntityOpensTheInternetOnly() {
        Cluster cluster = cilium(cnp("shop", "out", """
                endpointSelector: {matchLabels: {app: web}}
                egress:
                - toEntities: [world]
                """));
        assertThat(cluster.toInternet("web").state()).isEqualTo(ALLOWED);
        assertThat(cluster.between("web", "api").state()).isEqualTo(BLOCKED);
    }

    @Test
    void cidrRulesNeverSelectPods() {
        Cluster cluster = cilium(cnp("shop", "out", """
                endpointSelector: {matchLabels: {app: web}}
                egress:
                - toCIDR: ["10.0.0.0/8"]
                """));
        assertThat(cluster.between("web", "db").state()).isEqualTo(BLOCKED);
    }

    @Test
    void fqdnAndHttpRulesAreLimited() {
        Cluster fqdn = cilium(cnp("shop", "out", """
                endpointSelector: {}
                egress:
                - toFQDNs: [{matchName: example.org}]
                  toPorts: [{ports: [{port: "443", protocol: TCP}]}]
                """));
        assertThat(fqdn.toInternet("web").state()).isEqualTo(LIMITED);

        Cluster http = cilium(cnp("shop", "in", """
                endpointSelector: {matchLabels: {app: api}}
                ingress:
                - fromEndpoints: [{matchLabels: {app: web}}]
                  toPorts:
                  - ports: [{port: "9000", protocol: TCP}]
                    rules: {http: [{method: GET}]}
                """));
        Outcome outcome = http.between("web", "api");
        assertThat(outcome.state()).isEqualTo(LIMITED);
        assertThat(outcome.known().limited()).isEqualTo(tcp(9000));
    }

    @Test
    void networkPolicyAndCiliumAllowsAddUp() {
        Cluster cluster = cilium(cnp("data", "from-worker", """
                endpointSelector: {}
                ingress:
                - fromEndpoints: [{matchLabels: {"io.kubernetes.pod.namespace": batch}}]
                """) + """
                ---
                apiVersion: networking.k8s.io/v1
                kind: NetworkPolicy
                metadata: {name: from-api, namespace: data}
                spec:
                  podSelector: {}
                  ingress: [{from: [{namespaceSelector: {matchLabels: {team: shop}}}]}]
                """);
        assertThat(cluster.between("worker", "db").state()).isEqualTo(ALLOWED);
        assertThat(cluster.between("api", "db").state()).isEqualTo(ALLOWED);
    }

    @Test
    void clusterwidePolicyAppliesEverywhere() {
        Cluster cluster = cilium("""
                ---
                apiVersion: cilium.io/v2
                kind: CiliumClusterwideNetworkPolicy
                metadata: {name: no-world}
                spec:
                  endpointSelector: {}
                  egressDeny: [{toEntities: [world]}]
                  egress: [{toEntities: [cluster]}]
                """);
        assertThat(cluster.toInternet("db").state()).isEqualTo(BLOCKED);
        assertThat(cluster.between("db", "web").state()).isEqualTo(ALLOWED);
    }
}
