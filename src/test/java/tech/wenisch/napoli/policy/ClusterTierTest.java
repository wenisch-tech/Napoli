package tech.wenisch.napoli.policy;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static tech.wenisch.napoli.policy.Cluster.tcp;
import static tech.wenisch.napoli.policy.State.ALLOWED;
import static tech.wenisch.napoli.policy.State.BLOCKED;
import static tech.wenisch.napoli.policy.State.LIMITED;

class ClusterTierTest {

    private static final String DENY_DATA = """
            ---
            apiVersion: networking.k8s.io/v1
            kind: NetworkPolicy
            metadata: {name: deny, namespace: data}
            spec: {podSelector: {}, policyTypes: [Ingress]}
            """;

    private static String anp(String name, int priority, String action) {
        return """
                ---
                apiVersion: policy.networking.k8s.io/v1alpha1
                kind: AdminNetworkPolicy
                metadata: {name: %s}
                spec:
                  priority: %d
                  subject: {namespaces: {matchLabels: {team: data}}}
                  ingress:
                  - action: %s
                    from: [{namespaces: {matchLabels: {team: shop}}}]
                """.formatted(name, priority, action);
    }

    @Test
    void adminAllowOverridesNetworkPolicyDeny() {
        assertThat(Cluster.with(DENY_DATA + anp("a", 10, "Allow")).between("web", "db").state()).isEqualTo(ALLOWED);
    }

    @Test
    void adminDenyOverridesNetworkPolicyAllow() {
        assertThat(Cluster.with(anp("a", 10, "Deny")).between("web", "db").state()).isEqualTo(BLOCKED);
    }

    @Test
    void lowerPriorityNumberWins() {
        assertThat(Cluster.with(anp("allow", 20, "Allow") + anp("deny", 10, "Deny")).between("web", "db").state())
                .isEqualTo(BLOCKED);
    }

    @Test
    void passHandsOverToNetworkPolicy() {
        String manifests = DENY_DATA + anp("pass", 1, "Pass") + anp("allow", 2, "Allow");
        assertThat(Cluster.with(manifests).between("web", "db").state()).isEqualTo(BLOCKED);
    }

    @Test
    void baselineAppliesOnlyWhenNoNetworkPolicyDoes() {
        String baseline = """
                ---
                apiVersion: policy.networking.k8s.io/v1alpha1
                kind: BaselineAdminNetworkPolicy
                metadata: {name: default}
                spec:
                  subject: {namespaces: {}}
                  ingress:
                  - action: Deny
                    from: [{namespaces: {}}]
                """;
        assertThat(Cluster.with(baseline).between("web", "db").state()).isEqualTo(BLOCKED);
        assertThat(Cluster.with(baseline + """
                ---
                apiVersion: networking.k8s.io/v1
                kind: NetworkPolicy
                metadata: {name: open, namespace: data}
                spec: {podSelector: {}, ingress: [{}]}
                """).between("web", "db").state()).isEqualTo(ALLOWED);
    }

    @Test
    void clusterNetworkPolicyProtocolsAndActions() {
        Cluster cluster = Cluster.with(DENY_DATA + """
                ---
                apiVersion: policy.networking.k8s.io/v1beta1
                kind: ClusterNetworkPolicy
                metadata: {name: db-access}
                spec:
                  tier: Admin
                  priority: 5
                  subject: {pods: {namespaceSelector: {}, podSelector: {matchLabels: {app: db}}}}
                  ingress:
                  - name: shop-postgres
                    action: Accept
                    from: [{namespaces: {matchLabels: {team: shop}}}]
                    protocols: [{tcp: {destinationPort: {number: 5432}}}]
                """);
        Outcome outcome = cluster.between("api", "db");
        assertThat(outcome.state()).isEqualTo(LIMITED);
        assertThat(outcome.known().allowed()).isEqualTo(tcp(5432));
        assertThat(cluster.between("worker", "db").state()).isEqualTo(BLOCKED);
    }

    @Test
    void domainNamesLimitTheInternet() {
        Cluster cluster = Cluster.with("""
                ---
                apiVersion: policy.networking.k8s.io/v1beta1
                kind: ClusterNetworkPolicy
                metadata: {name: egress}
                spec:
                  tier: Baseline
                  priority: 5
                  subject: {namespaces: {matchLabels: {team: shop}}}
                  egress:
                  - action: Accept
                    to: [{domainNames: ["api.example.org"]}]
                  - action: Deny
                    to: [{networks: ["0.0.0.0/0"]}]
                """);
        assertThat(cluster.toInternet("web").state()).isEqualTo(LIMITED);
        assertThat(cluster.toInternet("worker").state()).isEqualTo(ALLOWED);
    }
}
