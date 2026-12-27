package tech.wenisch.napoli.model;

public enum PolicyKind {
    NETWORK_POLICY("NetworkPolicy", true),
    ADMIN_NETWORK_POLICY("AdminNetworkPolicy", false),
    BASELINE_ADMIN_NETWORK_POLICY("BaselineAdminNetworkPolicy", false),
    CLUSTER_NETWORK_POLICY("ClusterNetworkPolicy", false),
    EGRESS_FIREWALL("EgressFirewall", true),
    CILIUM_NETWORK_POLICY("CiliumNetworkPolicy", true),
    CILIUM_CLUSTERWIDE_NETWORK_POLICY("CiliumClusterwideNetworkPolicy", false),
    CALICO_NETWORK_POLICY("Calico NetworkPolicy", true),
    CALICO_GLOBAL_NETWORK_POLICY("Calico GlobalNetworkPolicy", false),
    CALICO_TIER("Calico Tier", false),
    CALICO_NETWORK_SET("Calico NetworkSet", true),
    CALICO_GLOBAL_NETWORK_SET("Calico GlobalNetworkSet", false);

    private final String label;
    private final boolean namespaced;

    PolicyKind(String label, boolean namespaced) {
        this.label = label;
        this.namespaced = namespaced;
    }

    public String label() {
        return label;
    }

    public boolean namespaced() {
        return namespaced;
    }
}
