package tech.wenisch.napoli.cluster;

import org.springframework.stereotype.Component;
import tech.wenisch.napoli.config.NapoliProperties;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Optional;

/** The clusters an administrator configured. */
@Component
public class ClusterRegistry {

    private final List<ClusterTarget> clusters = new ArrayList<>();
    private final boolean allowCustom;

    public ClusterRegistry(NapoliProperties properties, ApiUrlPolicy urlPolicy) {
        this.allowCustom = properties.clusters().allowCustom();
        for (NapoliProperties.Definition definition : properties.clusters().definitions()) {
            if (definition.id() == null || definition.id().isBlank()) {
                throw new IllegalStateException("Every napoli.clusters.definitions entry needs an id");
            }
            clusters.add(new ClusterTarget(
                    definition.id(),
                    definition.name() == null ? definition.id() : definition.name(),
                    urlPolicy.normalize(definition.apiUrl()),
                    caData(definition),
                    definition.insecureSkipTlsVerify()));
        }
    }

    private static String caData(NapoliProperties.Definition definition) {
        if (definition.caData() != null && !definition.caData().isBlank()) {
            return definition.caData().replaceAll("\\s", "");
        }
        if (definition.caFile() == null || definition.caFile().isBlank()) {
            return null;
        }
        try {
            return Base64.getEncoder().encodeToString(Files.readAllBytes(Path.of(definition.caFile())));
        } catch (IOException e) {
            throw new IllegalStateException("Cannot read the CA file of cluster " + definition.id(), e);
        }
    }

    public List<ClusterTarget> clusters() {
        return List.copyOf(clusters);
    }

    public boolean allowCustom() {
        return allowCustom;
    }

    public Optional<ClusterTarget> byId(String id) {
        return clusters.stream().filter(c -> c.id().equals(id)).findFirst();
    }

    public Optional<ClusterTarget> byUrl(String normalizedUrl) {
        return clusters.stream().filter(c -> c.apiUrl().equals(normalizedUrl)).findFirst();
    }
}
