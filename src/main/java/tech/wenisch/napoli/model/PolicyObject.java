package tech.wenisch.napoli.model;

import tools.jackson.databind.JsonNode;

/**
 * A policy as stored in the cluster. {@code namespace} is empty for cluster-scoped kinds. Lists do not
 * repeat {@code apiVersion} in their items, so it is kept here.
 */
public record PolicyObject(PolicyKind kind, String apiVersion, String namespace, String name, JsonNode manifest) {
}
