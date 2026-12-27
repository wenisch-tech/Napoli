package tech.wenisch.napoli.model;

import java.util.List;
import java.util.Map;

public record Node(String name, Map<String, String> labels, List<String> ips) {
}
