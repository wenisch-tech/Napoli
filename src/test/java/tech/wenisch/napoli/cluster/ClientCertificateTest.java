package tech.wenisch.napoli.cluster;

import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsParameters;
import com.sun.net.httpserver.HttpsServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.TrustManagerFactory;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.CertificateFactory;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Signs in to a TLS server that demands a client certificate, once per kind of key a kubeconfig can
 * carry. The keys are made by openssl for this run, so none are kept in the repository.
 */
class ClientCertificateTest {

    @TempDir
    static Path dir;
    private static HttpsServer server;

    @BeforeAll
    static void startServer() throws Exception {
        assumeTrue(openssl("version"), "openssl is not installed");
        openssl("req", "-x509", "-newkey", "ec", "-pkeyopt", "ec_paramgen_curve:P-256", "-nodes", "-days", "2",
                "-subj", "/CN=test-ca", "-keyout", "ca.key", "-out", "ca.crt");
        openssl("ecparam", "-genkey", "-name", "prime256v1", "-noout", "-out", "server.key");
        issue("server", "subjectAltName=IP:127.0.0.1");
        openssl("pkcs12", "-export", "-inkey", "server.key", "-in", "server.crt", "-out", "server.p12",
                "-passout", "pass:test");

        KeyStore keys = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(dir.resolve("server.p12"))) {
            keys.load(in, "test".toCharArray());
        }
        KeyManagerFactory keyManagers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keyManagers.init(keys, "test".toCharArray());
        KeyStore trusted = KeyStore.getInstance("PKCS12");
        trusted.load(null, null);
        try (InputStream in = Files.newInputStream(dir.resolve("ca.crt"))) {
            trusted.setCertificateEntry("ca", CertificateFactory.getInstance("X.509").generateCertificate(in));
        }
        TrustManagerFactory trustManagers = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        trustManagers.init(trusted);
        SSLContext tls = SSLContext.getInstance("TLS");
        tls.init(keyManagers.getKeyManagers(), trustManagers.getTrustManagers(), null);

        server = HttpsServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0);
        server.setHttpsConfigurator(new HttpsConfigurator(tls) {
            @Override
            public void configure(HttpsParameters parameters) {
                SSLParameters required = getSSLContext().getDefaultSSLParameters();
                required.setNeedClientAuth(true);
                parameters.setSSLParameters(required);
            }
        });
        server.createContext("/api", exchange -> {
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        server.start();
    }

    @AfterAll
    static void stopServer() {
        if (server != null) {
            server.stop(0);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"rsa-pkcs1", "rsa-pkcs8", "ec-sec1", "ec-pkcs8"})
    void presentsTheClientCertificate(String kind) throws Exception {
        String key = kind + ".key";
        switch (kind) {
            case "rsa-pkcs1" -> openssl("genrsa", "-traditional", "-out", key, "2048");
            case "rsa-pkcs8" -> openssl("genrsa", "-out", key, "2048");
            case "ec-sec1" -> openssl("ecparam", "-genkey", "-name", "prime256v1", "-noout", "-out", key);
            default -> openssl("genpkey", "-algorithm", "EC", "-pkeyopt", "ec_paramgen_curve:P-256", "-out", key);
        }
        issue(kind, "extendedKeyUsage=clientAuth");
        // Kubeconfigs from k3s carry the issuer after the client's own certificate.
        Files.writeString(dir.resolve(kind + "-chain.crt"),
                Files.readString(dir.resolve(kind + ".crt")) + Files.readString(dir.resolve("ca.crt")));

        ClusterTarget target = new ClusterTarget("test", "Test",
                "https://127.0.0.1:" + server.getAddress().getPort(), base64("ca.crt"), false);
        KubernetesApi api = new ClusterClientFactory()
                .connect(target, new ClusterCredentials(null, base64(kind + "-chain.crt"), base64(key)));
        try {
            assertThat(api.get("/api").status()).isEqualTo(200);
        } finally {
            api.close();
        }
    }

    /** Signs a certificate for an existing key with the test CA. */
    private static void issue(String name, String extension) throws Exception {
        Files.writeString(dir.resolve(name + ".ext"), extension + "\n");
        openssl("req", "-new", "-key", name + ".key", "-subj", "/CN=" + name, "-out", name + ".csr");
        openssl("x509", "-req", "-in", name + ".csr", "-CA", "ca.crt", "-CAkey", "ca.key", "-CAcreateserial",
                "-days", "2", "-extfile", name + ".ext", "-out", name + ".crt");
    }

    private static String base64(String file) throws IOException {
        return Base64.getEncoder().encodeToString(Files.readAllBytes(dir.resolve(file)));
    }

    private static boolean openssl(String... arguments) throws InterruptedException {
        List<String> command = new ArrayList<>(List.of("openssl"));
        command.addAll(Arrays.asList(arguments));
        try {
            Process process = new ProcessBuilder(command).directory(dir.toFile())
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start();
            int status = process.waitFor();
            if (status != 0 && !arguments[0].equals("version")) {
                throw new IllegalStateException("openssl " + arguments[0] + " failed with status " + status);
            }
            return status == 0;
        } catch (IOException e) {
            return false;
        }
    }
}
