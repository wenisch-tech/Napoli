package tech.wenisch.napoli.editor;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class IntentTranslatorTest {

    private static String policy(String spec) {
        return """
                apiVersion: networking.k8s.io/v1
                kind: NetworkPolicy
                metadata: {name: test, namespace: shop, labels: {team: shop}}
                """ + spec;
    }

    @Test
    void everyDemoPolicyComesBackFromTheFormUnchanged() throws IOException {
        List<String> policies = Arrays.stream(Files.readString(Path.of("demo/cluster.yaml")).split("(?m)^---\\s*$"))
                .filter(d -> d.contains("kind: NetworkPolicy")).toList();
        assertThat(policies).isNotEmpty();
        for (String yaml : policies) {
            Draft original = Draft.parse(yaml);
            IntentTranslator.Reading reading = IntentTranslator.read(original);
            assertThat(reading.reasons()).as(yaml).isEmpty();
            String written = Draft.YAML.writeValueAsString(
                    IntentTranslator.write(reading.intent(), Optional.of(original.manifest())));
            assertThat(IntentTranslator.read(Draft.parse(written)).intent()).as(written).isEqualTo(reading.intent());
        }
    }

    @Test
    void metadataIsKeptWhenAPolicyIsWrittenBack() {
        Draft original = Draft.parse(policy("spec: {podSelector: {}, policyTypes: [Egress]}"));
        var manifest = IntentTranslator.write(IntentTranslator.read(original).intent(), Optional.of(original.manifest()));
        assertThat(manifest.path("metadata").path("labels").path("team").asString()).isEqualTo("shop");
        assertThat(manifest.path("spec").path("policyTypes").toString()).isEqualTo("[\"Egress\"]");
    }

    @Test
    void portsMayBeNumbersNamesOrRanges() {
        Draft draft = Draft.parse(policy("""
                spec:
                  podSelector: {}
                  ingress:
                  - ports: [{port: 80}, {port: http, protocol: TCP}, {port: 8000, endPort: 8100}, {protocol: UDP}]
                """));
        var reading = IntentTranslator.read(draft);
        String written = Draft.YAML.writeValueAsString(IntentTranslator.write(reading.intent(), Optional.of(draft.manifest())));
        assertThat(written).contains("port: 80\n", "port: http", "endPort: 8100");
        assertThat(IntentTranslator.read(Draft.parse(written)).intent()).isEqualTo(reading.intent());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "spec: {podSelector: {matchExpressions: [{key: a, operator: Exists}]}}",
            "spec: {podSelector: {}, somethingNew: true}",
            "spec: {podSelector: {}, ingress: [{from: [{ipBlock: {cidr: 10.0.0.0/8}, podSelector: {}}]}]}",
            "spec: {podSelector: {}, policyTypes: [Ingress], egress: [{}]}",
            "spec: {podSelector: {}, ingress: [{from: [{}]}]}",
    })
    void whatTheFormCannotHoldIsNamedInsteadOfDropped(String spec) {
        var reading = IntentTranslator.read(Draft.parse(policy(spec)));
        assertThat(reading.intent()).isNull();
        assertThat(reading.reasons()).isNotEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "apiVersion: v1\nkind: Secret\nmetadata: {name: a, namespace: shop}",
            "apiVersion: rbac.authorization.k8s.io/v1\nkind: ClusterRoleBinding\nmetadata: {name: a}",
            "apiVersion: networking.k8s.io/v1\nkind: NetworkPolicy\nmetadata: {name: a}",
            "apiVersion: networking.k8s.io/v1\nkind: NetworkPolicy\nmetadata: {name: ../secrets, namespace: shop}",
            "apiVersion: networking.k8s.io/v1\nkind: NetworkPolicy\nmetadata: {name: a, namespace: shop/../kube-system}",
            "apiVersion: networking.k8s.io/v1/../../v1\nkind: NetworkPolicy\nmetadata: {name: a, namespace: shop}",
            "apiVersion: networking.k8s.io/v1\nkind: NetworkPolicy\nmetadata: {name: a, namespace: shop}\n---\nkind: Secret",
            "apiVersion: networking.k8s.io/v1\nkind: NetworkPolicy\nmetadata: {name: a, namespace: shop}\nspec: {}\nspec: {}",
            "apiVersion: networking.k8s.io/v1\nkind: NetworkPolicy\nmetadata: {name: a, namespace: shop, labels: {a: &x b, c: *x}}",
            "just words",
    })
    void onlyOnePolicyWithAHarmlessAddressIsAccepted(String yaml) {
        assertThatThrownBy(() -> Draft.parse(yaml)).isInstanceOf(EditorException.class);
    }
}
