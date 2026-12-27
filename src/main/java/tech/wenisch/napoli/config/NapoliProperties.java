package tech.wenisch.napoli.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;
import java.util.List;

@ConfigurationProperties("napoli")
public record NapoliProperties(
        @DefaultValue Clusters clusters,
        @DefaultValue Snapshot snapshot,
        @DefaultValue Assistant assistant,
        @DefaultValue List<String> internalCidrs,
        @DefaultValue("10") int loginAttemptsPerMinute) {

    /**
     * @param allowCustom          whether people may sign in to an API server that is not configured
     * @param allowInsecureSkipTls whether TLS verification may be skipped for custom servers
     * @param allowHttp            whether plain-HTTP API servers are accepted; meant for tests only
     */
    public record Clusters(
            @DefaultValue("true") boolean allowCustom,
            @DefaultValue("false") boolean allowInsecureSkipTls,
            @DefaultValue("false") boolean allowHttp,
            @DefaultValue List<Definition> definitions) {
    }

    /**
     * @param allowCustom whether people may enter their own model endpoint
     * @param baseUrl     an endpoint the administrator provides, for example https://host/v1
     * @param model       the model to ask there
     * @param apiKey      its key; never used with any other address
     */
    public record Assistant(
            @DefaultValue("true") boolean allowCustom,
            String baseUrl,
            String model,
            String apiKey) {

        @Override
        public String toString() {
            return "Assistant[allowCustom=" + allowCustom + ", baseUrl=" + baseUrl + ", model=" + model + "]";
        }
    }

    public record Definition(
            String id,
            String name,
            String apiUrl,
            String caData,
            String caFile,
            @DefaultValue("false") boolean insecureSkipTlsVerify) {
    }

    /** @param maxAge how old a cluster snapshot may be before it is loaded again */
    public record Snapshot(@DefaultValue("30s") Duration maxAge) {
    }
}
