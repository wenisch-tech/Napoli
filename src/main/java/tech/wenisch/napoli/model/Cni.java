package tech.wenisch.napoli.model;

public enum Cni {
    CALICO("Calico", Enforcement.ENFORCED),
    CILIUM("Cilium", Enforcement.ENFORCED),
    OVN_KUBERNETES("OVN-Kubernetes", Enforcement.ENFORCED),
    OPENSHIFT_SDN("OpenShift SDN", Enforcement.ENFORCED),
    KINDNET("kindnet", Enforcement.UNKNOWN),
    FLANNEL("Flannel", Enforcement.NOT_ENFORCED),
    UNKNOWN("unknown", Enforcement.UNKNOWN);

    public enum Enforcement { ENFORCED, NOT_ENFORCED, UNKNOWN }

    private final String label;
    private final Enforcement enforcement;

    Cni(String label, Enforcement enforcement) {
        this.label = label;
        this.enforcement = enforcement;
    }

    public String label() {
        return label;
    }

    public Enforcement enforcement() {
        return enforcement;
    }
}
