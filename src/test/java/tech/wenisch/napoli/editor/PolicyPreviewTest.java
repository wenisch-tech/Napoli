package tech.wenisch.napoli.editor;

import org.junit.jupiter.api.Test;
import tech.wenisch.napoli.model.ClusterSnapshot;
import tech.wenisch.napoli.model.SnapshotBuilder;
import tech.wenisch.napoli.policy.InternetSpace;
import tech.wenisch.napoli.policy.State;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;

import static org.assertj.core.api.Assertions.assertThat;

class PolicyPreviewTest {

    private static final ClusterSnapshot DEMO = demo();

    private static ClusterSnapshot demo() {
        try {
            return SnapshotBuilder.fromYaml(Files.readString(Path.of("demo/cluster.yaml"))).build();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static PolicyPreview.Result preview(String namespace, String name, String spec) {
        Draft draft = Draft.parse("""
                apiVersion: networking.k8s.io/v1
                kind: NetworkPolicy
                metadata: {name: %s, namespace: %s}
                spec: %s
                """.formatted(name, namespace, spec));
        return PolicyPreview.of(DEMO, new ArrayList<>(InternetSpace.DEFAULT_INTERNAL),
                new PolicyPreview.Target(draft.type(), namespace, name, draft));
    }

    @Test
    void closingEverythingShowsWhatCloses() {
        var result = preview("legacy", "deny", "{podSelector: {}, policyTypes: [Ingress]}");
        assertThat(result.changes()).isNotEmpty().allMatch(c -> c.effect() == PolicyPreview.Effect.CLOSES
                && c.after() == State.BLOCKED);
        assertThat(result.changes()).anyMatch(c -> c.from().equals("gw:svc:legacy/monolith")
                && c.to().equals("w:legacy/Deployment/monolith"));
        assertThat(result.warnings()).isEmpty();
    }

    @Test
    void losingNameLookupsIsWarnedAboutWithARuleThatMendsIt() {
        var result = preview("legacy", "quiet", "{podSelector: {}, policyTypes: [Egress]}");
        var warning = result.warnings().stream().filter(w -> w.code().equals("DNS")).findFirst().orElseThrow();
        assertThat(warning.text()).contains("monolith");
        assertThat(warning.fix().peers().getFirst().podLabels()).containsEntry("k8s-app", "kube-dns");

        var mended = preview("legacy", "quiet", """
                {podSelector: {}, policyTypes: [Egress], egress: [{to: [{namespaceSelector: {matchLabels:
                {kubernetes.io/metadata.name: kube-system}}, podSelector: {matchLabels: {k8s-app: kube-dns}}}],
                ports: [{protocol: UDP, port: 53}]}]}""");
        assertThat(mended.warnings()).noneMatch(w -> w.code().equals("DNS"));
    }

    @Test
    void aSelectorThatMatchesNothingIsPointedOut() {
        var result = preview("shop", "typo", "{podSelector: {matchLabels: {app: apl}}, policyTypes: [Ingress]}");
        assertThat(result.changes()).isEmpty();
        assertThat(result.warnings()).extracting(PolicyPreview.Warning::code).containsExactly("SELECTS_NOTHING");
    }

    @Test
    void allowingOneSideOnlyIsPointedOut() {
        var result = preview("batch", "to-postgres", """
                {podSelector: {}, policyTypes: [Egress], egress: [{to: [{namespaceSelector: {matchLabels:
                {team: data}}, podSelector: {matchLabels: {app: postgres}}}], ports: [{port: 5432}]}]}""");
        assertThat(result.warnings()).anyMatch(w -> w.code().equals("OTHER_SIDE") && w.text().contains("postgres"));
    }

    @Test
    void removingAPolicyShowsWhatOpensAgain() {
        var result = PolicyPreview.of(DEMO, new ArrayList<>(InternetSpace.DEFAULT_INTERNAL), new PolicyPreview.Target(
                PolicyType.of("networking.k8s.io/v1", "NetworkPolicy").orElseThrow(), "batch", "no-egress", null));
        assertThat(result.changes()).isNotEmpty().allMatch(c -> c.effect() == PolicyPreview.Effect.OPENS);
        assertThat(result.changes()).anyMatch(c -> c.to().equals("internet"));
    }
}
