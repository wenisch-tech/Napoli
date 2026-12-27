package tech.wenisch.napoli.assistant;

import org.springframework.stereotype.Component;
import tech.wenisch.napoli.cluster.ApiUrlPolicy;

import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.UnknownHostException;
import java.util.Locale;
import java.util.stream.Stream;

/**
 * Guards where the server sends what it knows about the cluster. Plain HTTP is for a model on this
 * machine or network; link-local and cloud metadata addresses are always refused.
 */
@Component
public class EndpointPolicy {

    /** The base address in one form, checked. */
    public String check(String url) {
        if (url == null || url.isBlank()) {
            throw new AssistantException("Enter the endpoint's base URL, for example https://host/v1.");
        }
        URI uri;
        try {
            uri = new URI(url.trim()).parseServerAuthority();
        } catch (URISyntaxException e) {
            throw new AssistantException("The endpoint is not a valid URL.");
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!scheme.equals("https") && !scheme.equals("http")) {
            throw new AssistantException("The endpoint must start with https:// or http://.");
        }
        if (uri.getHost() == null || uri.getUserInfo() != null || uri.getQuery() != null || uri.getFragment() != null) {
            throw new AssistantException("The endpoint may only contain a host, port and path.");
        }
        String host = uri.getHost().toLowerCase(Locale.ROOT);
        InetAddress[] addresses;
        try {
            addresses = InetAddress.getAllByName(host.replace("[", "").replace("]", ""));
        } catch (UnknownHostException e) {
            throw new AssistantException("The endpoint host " + host + " cannot be resolved.");
        }
        if (ApiUrlPolicy.metadataHost(host) || Stream.of(addresses).anyMatch(ApiUrlPolicy::forbidden)) {
            throw new AssistantException("That address is not allowed.");
        }
        if (scheme.equals("http") && !Stream.of(addresses).allMatch(EndpointPolicy::local)) {
            throw new AssistantException("Use https:// for an endpoint outside your own network.");
        }
        String path = uri.getRawPath() == null ? "" : uri.getRawPath().replaceAll("/+$", "");
        return scheme + "://" + host + (uri.getPort() < 0 ? "" : ":" + uri.getPort()) + path;
    }

    private static boolean local(InetAddress address) {
        byte[] bytes = address.getAddress();
        return address.isLoopbackAddress() || address.isSiteLocalAddress()
                // fc00::/7, the private range of IPv6
                || (address instanceof Inet6Address && (bytes[0] & 0xfe) == 0xfc)
                // 100.64.0.0/10, shared address space, as private overlay networks use it
                || (bytes.length == 4 && (bytes[0] & 0xff) == 100 && (bytes[1] & 0xc0) == 64);
    }
}
