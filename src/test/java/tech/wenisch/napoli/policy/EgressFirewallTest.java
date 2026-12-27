package tech.wenisch.napoli.policy;

import org.junit.jupiter.api.Test;
import tech.wenisch.napoli.model.Cni;

import static org.assertj.core.api.Assertions.assertThat;
import static tech.wenisch.napoli.policy.State.ALLOWED;
import static tech.wenisch.napoli.policy.State.BLOCKED;
import static tech.wenisch.napoli.policy.State.LIMITED;

class EgressFirewallTest {

    private static String firewall(String rules) {
        return """
                ---
                apiVersion: k8s.ovn.org/v1
                kind: EgressFirewall
                metadata: {name: default, namespace: shop}
                spec:
                  egress:
                """ + rules.indent(2);
    }

    @Test
    void denyAllClosesTheInternetButNotTheCluster() {
        Cluster cluster = Cluster.with(firewall("""
                - {type: Deny, to: {cidrSelector: 0.0.0.0/0}}
                """), Cni.OVN_KUBERNETES);
        assertThat(cluster.toInternet("web").state()).isEqualTo(BLOCKED);
        assertThat(cluster.between("web", "db").state()).isEqualTo(ALLOWED);
        assertThat(cluster.toInternet("db").state()).isEqualTo(ALLOWED);
    }

    @Test
    void firstMatchingRuleWins() {
        Cluster cluster = Cluster.with(firewall("""
                - {type: Allow, to: {cidrSelector: 198.51.100.0/24}}
                - {type: Deny, to: {cidrSelector: 0.0.0.0/0}}
                """), Cni.OVN_KUBERNETES);
        assertThat(cluster.toAddress("web", "198.51.100.4").state()).isEqualTo(ALLOWED);
        assertThat(cluster.toAddress("web", "203.0.113.4").state()).isEqualTo(BLOCKED);
        assertThat(cluster.toInternet("web").state()).isEqualTo(LIMITED);
    }

    @Test
    void dnsNameAllowanceIsLimited() {
        Cluster cluster = Cluster.with(firewall("""
                - {type: Allow, to: {dnsName: example.org}, ports: [{protocol: TCP, port: 443}]}
                - {type: Deny, to: {cidrSelector: 0.0.0.0/0}}
                """), Cni.OVN_KUBERNETES);
        assertThat(cluster.toInternet("web").state()).isEqualTo(LIMITED);
    }

    @Test
    void firewallAndNetworkPolicyMustBothAllow() {
        Cluster cluster = Cluster.with(firewall("""
                - {type: Allow, to: {cidrSelector: 0.0.0.0/0}}
                """) + """
                ---
                apiVersion: networking.k8s.io/v1
                kind: NetworkPolicy
                metadata: {name: deny, namespace: shop}
                spec: {podSelector: {}, policyTypes: [Egress]}
                """, Cni.OVN_KUBERNETES);
        assertThat(cluster.toInternet("web").state()).isEqualTo(BLOCKED);
    }
}
