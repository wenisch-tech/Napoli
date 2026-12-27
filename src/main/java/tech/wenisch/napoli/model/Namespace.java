package tech.wenisch.napoli.model;

import java.util.Map;

/** @param labelsKnown false when the person may work in the namespace but may not read its object */
public record Namespace(String name, Map<String, String> labels, boolean labelsKnown) {
}
