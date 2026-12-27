package tech.wenisch.napoli.policy;

import org.junit.jupiter.api.Test;
import tech.wenisch.napoli.model.Cni;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static tech.wenisch.napoli.policy.Cluster.tcp;
import static tech.wenisch.napoli.policy.State.ALLOWED;
import static tech.wenisch.napoli.policy.State.BLOCKED;
import static tech.wenisch.napoli.policy.State.LIMITED;
import static tech.wenisch.napoli.policy.State.UNKNOWN;

class CalicoTest {

    private static String calico(String kind, String namespace, String name, String spec) {
        return """
                ---
                apiVersion: projectcalico.org/v3
                kind: %s
                metadata: {name: %s, namespace: "%s"}
                spec:
                """.formatted(kind, name, namespace) + spec.indent(2);
    }

    private static Cluster cluster(String manifests) {
        return Cluster.with(manifests, Cni.CALICO);
    }

    @Test
    void firstMatchingRuleInOrderDecides() {
        String deny = calico("GlobalNetworkPolicy", "", "deny-web", """
                order: 10
                selector: app == 'db'
                ingress:
                - action: Deny
                  source: {selector: "app == 'web'", namespaceSelector: "team == 'shop'"}
                """);
        String allow = calico("GlobalNetworkPolicy", "", "allow-all", """
                order: 20
                selector: app == 'db'
                ingress:
                - action: Allow
                """);
        Cluster cluster = cluster(allow + deny);
        assertThat(cluster.between("web", "db").state()).isEqualTo(BLOCKED);
        assertThat(cluster.between("api", "db").state()).isEqualTo(ALLOWED);
    }

    @Test
    void selectionWithoutAMatchingRuleDenies() {
        Cluster cluster = cluster(calico("NetworkPolicy", "data", "db", """
                selector: app == 'db'
                ingress:
                - action: Allow
                  protocol: TCP
                  source: {selector: "app == 'api'", namespaceSelector: "projectcalico.org/name == 'shop'"}
                  destination: {ports: [5432]}
                """));
        Outcome outcome = cluster.between("api", "db");
        assertThat(outcome.state()).isEqualTo(LIMITED);
        assertThat(outcome.known().allowed()).isEqualTo(tcp(5432));
        assertThat(cluster.between("web", "db").state()).isEqualTo(BLOCKED);
    }

    @Test
    void sourceSelectorWithoutNamespaceSelectorStaysLocal() {
        Cluster cluster = cluster(calico("NetworkPolicy", "data", "db", """
                selector: all()
                ingress:
                - {action: Allow, source: {selector: "app == 'api'"}}
                """));
        assertThat(cluster.between("api", "db").state()).isEqualTo(BLOCKED);
    }

    @Test
    void passInATierSkipsToTheNext() {
        String tier = """
                ---
                apiVersion: projectcalico.org/v3
                kind: Tier
                metadata: {name: security}
                spec: {order: 100}
                """;
        String pass = calico("GlobalNetworkPolicy", "", "security.pass", """
                tier: security
                selector: all()
                ingress: [{action: Pass}]
                egress: [{action: Pass}]
                """);
        String deny = calico("GlobalNetworkPolicy", "", "deny", """
                selector: app == 'db'
                ingress: [{action: Deny}]
                """);
        assertThat(cluster(tier + pass).between("web", "db").state()).isEqualTo(ALLOWED);
        assertThat(cluster(tier + pass + deny).between("web", "db").state()).isEqualTo(BLOCKED);
    }

    @Test
    void kubernetesPolicySharesTheDefaultTier() {
        Cluster cluster = cluster("""
                ---
                apiVersion: networking.k8s.io/v1
                kind: NetworkPolicy
                metadata: {name: db, namespace: data}
                spec:
                  podSelector: {}
                  ingress: [{from: [{namespaceSelector: {matchLabels: {team: shop}}}]}]
                """ + calico("GlobalNetworkPolicy", "", "late-deny", """
                order: 2000
                selector: app == 'db'
                ingress: [{action: Deny}]
                """));
        assertThat(cluster.between("api", "db").state()).isEqualTo(ALLOWED);
        assertThat(cluster.between("worker", "db").state()).isEqualTo(BLOCKED);
    }

    @Test
    void networkSetsStandForExternalAddresses() {
        Cluster cluster = cluster("""
                ---
                apiVersion: projectcalico.org/v3
                kind: GlobalNetworkSet
                metadata: {name: partner, labels: {role: partner}}
                spec: {nets: ["198.51.100.0/24"]}
                """ + calico("GlobalNetworkPolicy", "", "egress", """
                selector: app == 'web'
                types: [Egress]
                egress:
                - {action: Allow, destination: {selector: "role == 'partner'"}}
                """));
        assertThat(cluster.toAddress("web", "198.51.100.9").state()).isEqualTo(ALLOWED);
        assertThat(cluster.toAddress("web", "203.0.113.9").state()).isEqualTo(BLOCKED);
        assertThat(cluster.toInternet("web").state()).isEqualTo(LIMITED);
    }

    @Test
    void anUnreadableSelectorIsUnknown() {
        Cluster cluster = cluster(calico("GlobalNetworkPolicy", "", "odd", """
                selector: app ~~ 'db'
                ingress: [{action: Allow}]
                """));
        assertThat(cluster.between("web", "db").state()).isEqualTo(UNKNOWN);
    }

    @Test
    void selectorLanguage() {
        Map<String, String> labels = Map.of("app", "db", "env", "prod-eu");
        assertThat(CalicoSelector.parse("app == 'db' && env starts with 'prod'").test(labels)).isTrue();
        assertThat(CalicoSelector.parse("!(app in {'db', 'cache'}) || has(missing)").test(labels)).isFalse();
        assertThat(CalicoSelector.parse("app not in {\"web\"} && env ends with 'eu'").test(labels)).isTrue();
        assertThat(CalicoSelector.parse("env contains 'od-' && app != 'web' && all()").test(labels)).isTrue();
        assertThat(CalicoSelector.parse("app = 'db'")).isNull();
    }
}
