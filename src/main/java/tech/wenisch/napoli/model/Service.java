package tech.wenisch.napoli.model;

import java.util.List;
import java.util.Map;

public record Service(
        String namespace,
        String name,
        String type,
        Map<String, String> labels,
        Map<String, String> selector,
        List<ServicePort> ports,
        boolean localTrafficPolicy,
        List<String> externalAddresses) {

    public boolean exposedOutsideCluster() {
        return "LoadBalancer".equals(type) || "NodePort".equals(type) || !externalAddresses.isEmpty();
    }
}
