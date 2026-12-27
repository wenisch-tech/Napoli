package tech.wenisch.napoli.editor;

import tech.wenisch.napoli.model.PolicyKind;

import java.util.List;
import java.util.Optional;

/**
 * The only things the editor can write. An apiVersion and kind that are not listed here never reach
 * the cluster.
 */
public record PolicyType(PolicyKind kind, String group, List<String> versions, String apiKind, String plural) {

    private static final List<PolicyType> ALL = List.of(
            type(PolicyKind.NETWORK_POLICY, "networking.k8s.io", "v1", "NetworkPolicy", "networkpolicies"),
            type(PolicyKind.ADMIN_NETWORK_POLICY, "policy.networking.k8s.io", "v1alpha1", "AdminNetworkPolicy",
                    "adminnetworkpolicies"),
            type(PolicyKind.BASELINE_ADMIN_NETWORK_POLICY, "policy.networking.k8s.io", "v1alpha1",
                    "BaselineAdminNetworkPolicy", "baselineadminnetworkpolicies"),
            type(PolicyKind.CLUSTER_NETWORK_POLICY, "policy.networking.k8s.io", "v1beta1,v1alpha2",
                    "ClusterNetworkPolicy", "clusternetworkpolicies"),
            type(PolicyKind.EGRESS_FIREWALL, "k8s.ovn.org", "v1", "EgressFirewall", "egressfirewalls"),
            type(PolicyKind.CILIUM_NETWORK_POLICY, "cilium.io", "v2", "CiliumNetworkPolicy", "ciliumnetworkpolicies"),
            type(PolicyKind.CILIUM_CLUSTERWIDE_NETWORK_POLICY, "cilium.io", "v2", "CiliumClusterwideNetworkPolicy",
                    "ciliumclusterwidenetworkpolicies"),
            type(PolicyKind.CALICO_NETWORK_POLICY, "projectcalico.org", "v3", "NetworkPolicy", "networkpolicies"),
            type(PolicyKind.CALICO_NETWORK_POLICY, "crd.projectcalico.org", "v1", "NetworkPolicy", "networkpolicies"),
            type(PolicyKind.CALICO_GLOBAL_NETWORK_POLICY, "projectcalico.org", "v3", "GlobalNetworkPolicy",
                    "globalnetworkpolicies"),
            type(PolicyKind.CALICO_GLOBAL_NETWORK_POLICY, "crd.projectcalico.org", "v1", "GlobalNetworkPolicy",
                    "globalnetworkpolicies"));

    private static PolicyType type(PolicyKind kind, String group, String versions, String apiKind, String plural) {
        return new PolicyType(kind, group, List.of(versions.split(",")), apiKind, plural);
    }

    public static Optional<PolicyType> of(String apiVersion, String apiKind) {
        int slash = apiVersion.indexOf('/');
        if (slash < 0) {
            return Optional.empty();
        }
        String group = apiVersion.substring(0, slash);
        String version = apiVersion.substring(slash + 1);
        return ALL.stream()
                .filter(t -> t.group.equals(group) && t.apiKind.equals(apiKind) && t.versions.contains(version))
                .findFirst();
    }

    public boolean namespaced() {
        return kind.namespaced();
    }

    /** The address of the collection, or of one object when a name is given. Names must be validated first. */
    public String path(String apiVersion, String namespace, String name) {
        return "/apis/" + apiVersion + (namespaced() ? "/namespaces/" + namespace : "") + "/" + plural
                + (name == null ? "" : "/" + name);
    }
}
