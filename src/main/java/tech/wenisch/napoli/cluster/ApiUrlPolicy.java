package tech.wenisch.napoli.cluster;

import org.springframework.stereotype.Component;
import tech.wenisch.napoli.config.NapoliProperties;

import java.net.InetAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.UnknownHostException;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Stream;

/**
 * Guards the addresses Napoli will connect to. A custom API URL is user input that makes the server
 * send requests, so link-local and cloud metadata addresses are always refused.
 */
@Component
public class ApiUrlPolicy {

    private static final Set<String> METADATA_HOSTS = Set.of("metadata.google.internal", "metadata.goog");
    private static final Set<String> METADATA_ADDRESSES = Set.of("100.100.100.200", "fd00:ec2:0:0:0:0:0:254");

    private final boolean allowHttp;

    public ApiUrlPolicy(NapoliProperties properties) {
        this.allowHttp = properties.clusters().allowHttp();
    }

    /** Canonical form used both to connect and to recognise a configured cluster. */
    public String normalize(String url) {
        if (url == null || url.isBlank()) {
            throw new LoginRejectedException("Enter the API server URL.");
        }
        URI uri;
        try {
            uri = new URI(url.trim()).parseServerAuthority();
        } catch (URISyntaxException e) {
            throw new LoginRejectedException("The API server URL is not a valid URL.");
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!(scheme.equals("https") || (allowHttp && scheme.equals("http")))) {
            throw new LoginRejectedException("The API server URL must start with https://.");
        }
        if (uri.getHost() == null || uri.getUserInfo() != null || uri.getQuery() != null || uri.getFragment() != null) {
            throw new LoginRejectedException("The API server URL may only contain a host, port and path.");
        }
        int port = uri.getPort();
        if (port == (scheme.equals("https") ? 443 : 80)) {
            port = -1;
        }
        String path = uri.getRawPath() == null ? "" : uri.getRawPath().replaceAll("/+$", "");
        return scheme + "://" + uri.getHost().toLowerCase(Locale.ROOT) + (port < 0 ? "" : ":" + port) + path;
    }

    /** Applied to addresses that a person typed or uploaded, not to administrator configuration. */
    public void requireReachableTarget(String normalizedUrl) {
        String host = URI.create(normalizedUrl).getHost();
        try {
            if (METADATA_HOSTS.contains(host)
                    || Stream.of(InetAddress.getAllByName(unbracketed(host))).anyMatch(ApiUrlPolicy::forbidden)) {
                throw new LoginRejectedException("That address is not allowed.");
            }
        } catch (UnknownHostException e) {
            throw new LoginRejectedException("The API server host " + host + " cannot be resolved.");
        }
    }

    /** Addresses no request may go to, whoever asks. */
    public static boolean forbidden(InetAddress address) {
        return address.isLinkLocalAddress() || address.isAnyLocalAddress() || address.isMulticastAddress()
                || METADATA_ADDRESSES.contains(address.getHostAddress());
    }

    public static boolean metadataHost(String host) {
        return METADATA_HOSTS.contains(host.toLowerCase(Locale.ROOT));
    }

    private static String unbracketed(String host) {
        return host.replace("[", "").replace("]", "");
    }
}
