package tech.wenisch.napoli.model;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/** Everything read from a cluster at one moment. */
public record ClusterSnapshot(
        Map<String, Namespace> namespaces,
        List<Pod> pods,
        List<Service> services,
        List<Endpoint> endpoints,
        List<Route> routes,
        Map<String, String> ingressClasses,
        String defaultIngressClass,
        List<Gateway> gateways,
        Map<String, String> gatewayClasses,
        List<Node> nodes,
        List<PolicyObject> policies,
        Coverage coverage,
        Cni cni,
        List<String> warnings,
        Instant takenAt) {

    public List<PolicyObject> policies(PolicyKind kind) {
        return policies.stream().filter(p -> p.kind() == kind).toList();
    }
}
