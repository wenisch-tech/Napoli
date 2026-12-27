package tech.wenisch.napoli.auth;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tech.wenisch.napoli.cluster.LoginRejectedException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class KubeconfigParserTest {

    private final KubeconfigParser parser = new KubeconfigParser();

    private static String config(String cluster, String user) {
        return """
                apiVersion: v1
                kind: Config
                current-context: c
                clusters:
                - name: cl
                  cluster: {server: "https://k8s.example.org:6443"%s}
                users:
                - name: u
                  user: {%s}
                contexts:
                - name: c
                  context: {cluster: cl, user: u, namespace: shop}
                """.formatted(cluster, user);
    }

    @Test
    void readsAnInlineToken() {
        KubeconfigParser.Context context = parser.parse(config("", "token: abc")).getFirst();
        assertThat(context.usable()).isTrue();
        assertThat(context.current()).isTrue();
        assertThat(context.namespace()).isEqualTo("shop");
        assertThat(context.credentials().token()).isEqualTo("abc");
        assertThat(context.toString()).doesNotContain("abc");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "exec: {command: /bin/sh, apiVersion: client.authentication.k8s.io/v1}",
            "token: abc, exec: {command: rm}",
            "auth-provider: {name: oidc}",
            "tokenFile: /var/run/secrets/kubernetes.io/serviceaccount/token",
            "client-certificate: /etc/passwd, client-key: /etc/shadow",
            "username: admin, password: secret",
            "token: abc, as: system:admin",
            "client-certificate-data: Zm9v",
    })
    void refusesAnythingThatRunsProgramsReadsFilesOrImpersonates(String user) {
        KubeconfigParser.Context context = parser.parse(config("", user)).getFirst();
        assertThat(context.usable()).isFalse();
        assertThat(context.problem()).isNotBlank();
        assertThat(context.credentials()).isNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            ", certificate-authority: /etc/ssl/certs/ca.crt",
            ", proxy-url: \"http://proxy.internal\"",
            ", tls-server-name: other",
    })
    void refusesUnsafeClusterSettings(String cluster) {
        assertThat(parser.parse(config(cluster, "token: abc")).getFirst().usable()).isFalse();
    }

    @Test
    void parseErrorsDoNotQuoteTheFile() {
        assertThatThrownBy(() -> parser.parse("users: [ {token: very-secret"))
                .isInstanceOf(LoginRejectedException.class)
                .hasMessageNotContaining("very-secret")
                .hasNoCause();
    }
}
