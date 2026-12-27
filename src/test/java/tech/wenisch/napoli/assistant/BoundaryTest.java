package tech.wenisch.napoli.assistant;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The safeguard, as the compiled code has it: nothing the model drives can reach a connection to a
 * cluster or anything that writes to one.
 */
class BoundaryTest {

    private static final List<String> FORBIDDEN = List.of("napoli/cluster/KubernetesApi",
            "napoli/cluster/ClusterSession", "napoli/cluster/ClusterClientFactory", "napoli/cluster/ClusterRegistry",
            "napoli/cluster/SnapshotLoader", "napoli/editor/PolicyWriter", "napoli/auth/", "napoli/web/",
            "io/fabric8/");

    @Test
    void theAssistantAndItsToolsHaveNoWayToTheCluster() throws IOException {
        List<Path> classes;
        try (Stream<Path> assistant = Files.walk(Path.of("target/classes/tech/wenisch/napoli/assistant"));
             Stream<Path> mcp = Files.walk(Path.of("target/classes/tech/wenisch/napoli/mcp"))) {
            classes = Stream.concat(assistant, mcp).filter(p -> p.toString().endsWith(".class")).toList();
        }
        assertThat(classes).hasSizeGreaterThan(10);
        for (Path compiled : classes) {
            // Every class that is used is named in the file, however it was imported.
            assertThat(new String(Files.readAllBytes(compiled), StandardCharsets.ISO_8859_1))
                    .as(compiled.toString()).doesNotContain(FORBIDDEN);
        }
    }
}
