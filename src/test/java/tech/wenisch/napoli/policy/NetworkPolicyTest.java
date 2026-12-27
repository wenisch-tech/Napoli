package tech.wenisch.napoli.policy;

import org.junit.jupiter.api.Test;
import tech.wenisch.napoli.model.Cni;
import tech.wenisch.napoli.model.PolicyKind;

import static org.assertj.core.api.Assertions.assertThat;
import static tech.wenisch.napoli.policy.Cluster.tcp;
import static tech.wenisch.napoli.policy.State.ALLOWED;
import static tech.wenisch.napoli.policy.State.BLOCKED;
import static tech.wenisch.napoli.policy.State.LIMITED;
import static tech.wenisch.napoli.policy.State.UNKNOWN;

class NetworkPolicyTest {

    private static String policy(String namespace, String name, String spec) {
        return """
                ---
                apiVersion: networking.k8s.io/v1
                kind: NetworkPolicy
                metadata: {name: %s, namespace: %s}
                spec:
                """.formatted(name, namespace) + spec.indent(2);
    }

    private static final String DENY_ALL_SHOP = policy("shop", "deny", """
            podSelector: {}
            policyTypes: [Ingress, Egress]
            """);

    @Test
    void everythingIsAllowedWithoutPolicies() {
        Cluster cluster = Cluster.with("");
        assertThat(cluster.between("web", "db").state()).isEqualTo(ALLOWED);
        assertThat(cluster.toInternet("web").state()).isEqualTo(ALLOWED);
        assertThat(cluster.fromInternet("web").state()).isEqualTo(ALLOWED);
    }

    @Test
    void defaultDenyBlocksBothDirections() {
        Cluster cluster = Cluster.with(DENY_ALL_SHOP);
        assertThat(cluster.between("web", "api").state()).isEqualTo(BLOCKED);
        assertThat(cluster.between("db", "web").state()).isEqualTo(BLOCKED);
        assertThat(cluster.between("web", "db").state()).isEqualTo(BLOCKED);
        assertThat(cluster.toInternet("web").state()).isEqualTo(BLOCKED);
        assertThat(cluster.between("db", "worker").state()).isEqualTo(ALLOWED);
    }

    @Test
    void trafficNeedsEgressAndIngress() {
        String ingressOnly = DENY_ALL_SHOP + policy("shop", "api-from-web", """
                podSelector: {matchLabels: {app: api}}
                ingress:
                - from: [{podSelector: {matchLabels: {app: web}}}]
                  ports: [{port: 9000}]
                """);
        assertThat(Cluster.with(ingressOnly).between("web", "api").state())
                .as("web still has no egress rule").isEqualTo(BLOCKED);

        Outcome both = Cluster.with(ingressOnly + policy("shop", "web-to-api", """
                podSelector: {matchLabels: {app: web}}
                policyTypes: [Egress]
                egress:
                - to: [{podSelector: {matchLabels: {app: api}}}]
                """)).between("web", "api");
        assertThat(both.state()).isEqualTo(LIMITED);
        assertThat(both.known().allowed()).isEqualTo(tcp(9000));
    }

    @Test
    void podSelectorAloneStaysInThePolicyNamespace() {
        Cluster cluster = Cluster.with(policy("data", "db", """
                podSelector: {matchLabels: {app: db}}
                ingress:
                - from: [{podSelector: {}}]
                """));
        assertThat(cluster.between("api", "db").state()).isEqualTo(BLOCKED);
    }

    @Test
    void namespaceAndPodSelectorInOnePeerMustBothMatch() {
        Cluster cluster = Cluster.with(policy("data", "db", """
                podSelector: {}
                ingress:
                - from:
                  - namespaceSelector: {matchLabels: {team: shop}}
                    podSelector: {matchLabels: {app: api}}
                """));
        assertThat(cluster.between("api", "db").state()).isEqualTo(ALLOWED);
        assertThat(cluster.between("web", "db").state()).isEqualTo(BLOCKED);
        assertThat(cluster.between("worker", "db").state()).isEqualTo(BLOCKED);
    }

    @Test
    void separatePeersAreAlternatives() {
        Cluster cluster = Cluster.with(policy("data", "db", """
                podSelector: {}
                ingress:
                - from:
                  - namespaceSelector: {matchLabels: {kubernetes.io/metadata.name: batch}}
                  - podSelector: {matchLabels: {app: nothing}}
                """));
        assertThat(cluster.between("worker", "db").state()).isEqualTo(ALLOWED);
        assertThat(cluster.between("api", "db").state()).isEqualTo(BLOCKED);
    }

    @Test
    void namedAndRangedPorts() {
        Cluster named = Cluster.with(policy("data", "db", """
                podSelector: {}
                ingress:
                - ports: [{port: main}]
                """));
        assertThat(named.between("web", "db").known().allowed()).isEqualTo(tcp(5432));

        Cluster ranged = Cluster.with(policy("data", "db", """
                podSelector: {}
                ingress:
                - ports: [{port: 5000, endPort: 6000, protocol: TCP}]
                """));
        assertThat(ranged.between("web", "db").known().allowed().describe()).isEqualTo("TCP 5000-6000");
    }

    @Test
    void ipBlockWithExceptLimitsTheInternet() {
        Cluster cluster = Cluster.with(policy("shop", "out", """
                podSelector: {matchLabels: {app: web}}
                policyTypes: [Egress]
                egress:
                - to: [{ipBlock: {cidr: 0.0.0.0/0, except: [203.0.113.0/24]}}]
                """));
        assertThat(cluster.toInternet("web").state()).isEqualTo(LIMITED);
        assertThat(cluster.toAddress("web", "203.0.113.7").state()).isEqualTo(BLOCKED);
        assertThat(cluster.toAddress("web", "198.51.100.7").state()).isEqualTo(ALLOWED);
    }

    @Test
    void allOfTheInternetThroughIpBlockCountsAsAllowed() {
        Cluster cluster = Cluster.with(policy("shop", "out", """
                podSelector: {}
                policyTypes: [Egress]
                egress:
                - to: [{ipBlock: {cidr: 0.0.0.0/0}}]
                """));
        assertThat(cluster.toInternet("web").state()).isEqualTo(ALLOWED);
    }

    @Test
    void egressRuleWithoutPeersAllowsDnsOnly() {
        Cluster cluster = Cluster.with(policy("shop", "dns", """
                podSelector: {}
                policyTypes: [Egress]
                egress:
                - ports: [{port: 53, protocol: UDP}, {port: 53, protocol: TCP}]
                """));
        Outcome internet = cluster.toInternet("web");
        assertThat(internet.state()).isEqualTo(LIMITED);
        assertThat(internet.known().allowed().describe()).isEqualTo("TCP 53; UDP 53");
    }

    @Test
    void explanationNamesTheRules() {
        Cluster cluster = Cluster.with(policy("data", "db", """
                podSelector: {}
                ingress:
                - from: [{namespaceSelector: {matchLabels: {team: shop}}}]
                """));
        assertThat(cluster.between("api", "db").reasons())
                .anySatisfy(r -> assertThat(r.rule()).isNotNull()
                        .extracting(RuleRef::describe).isEqualTo("NetworkPolicy data/db, ingress rule 1"));
        assertThat(cluster.between("worker", "db").reasons())
                .anySatisfy(r -> assertThat(r.text()).contains("isolated by db"));
    }

    @Test
    void unreadablePoliciesMakeTheVerdictUnknownButKeepTheVisibleOne() {
        Cluster cluster = Cluster.with("", Cni.UNKNOWN,
                b -> b.unreadable(PolicyKind.NETWORK_POLICY, "data"));
        Outcome outcome = cluster.between("web", "db");
        assertThat(outcome.state()).isEqualTo(UNKNOWN);
        assertThat(outcome.visible().state()).isEqualTo(ALLOWED);
        assertThat(cluster.between("web", "api").state()).isEqualTo(ALLOWED);
    }

    @Test
    void aCertainBlockOnOneSideOutweighsAnUnreadableOtherSide() {
        Cluster cluster = Cluster.with(DENY_ALL_SHOP, Cni.UNKNOWN,
                b -> b.unreadable(PolicyKind.NETWORK_POLICY, "data"));
        assertThat(cluster.between("web", "db").state()).isEqualTo(BLOCKED);
    }

    @Test
    void unknownNamespaceLabelsMakeSelectorsUnknown() {
        Cluster cluster = Cluster.with(Cluster.pod("hidden", "x", "10.1.0.9", 80) + policy("data", "db", """
                podSelector: {}
                ingress:
                - from: [{namespaceSelector: {matchLabels: {team: shop}}}]
                """));
        assertThat(cluster.between("x", "db").state()).isEqualTo(UNKNOWN);
    }

    @Test
    void saysThatAHostNetworkSenderIsWhatCannotBeJudged() {
        Cluster cluster = Cluster.with("""
                apiVersion: v1
                kind: Pod
                metadata: {name: agent, namespace: batch}
                spec: {hostNetwork: true, containers: [{name: main}]}
                status: {phase: Running, podIP: 192.168.0.1}
                ---
                apiVersion: networking.k8s.io/v1
                kind: NetworkPolicy
                metadata: {name: api, namespace: shop}
                spec:
                  podSelector: {matchLabels: {app: api}}
                  ingress: [{from: [{podSelector: {matchLabels: {app: web}}}]}]
                """);

        assertThat(cluster.between("agent", "api").reasons())
                .filteredOn(r -> r.direction() == Direction.INGRESS && r.effect() == Reason.Effect.UNKNOWN)
                .extracting(Reason::text)
                .containsExactly("may or may not cover agent, which uses the host network");
    }
}
