package tech.wenisch.napoli.model;

import java.util.List;

public record Endpoint(String namespace, String service, List<String> addresses, String targetPod) {
}
