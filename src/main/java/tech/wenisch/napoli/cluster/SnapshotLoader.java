package tech.wenisch.napoli.cluster;

import org.springframework.stereotype.Component;
import tech.wenisch.napoli.model.ClusterSnapshot;
import tech.wenisch.napoli.model.Coverage;
import tech.wenisch.napoli.model.PolicyKind;
import tech.wenisch.napoli.model.SnapshotBuilder;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.regex.Pattern;

/**
 * Reads a cluster with the signed-in person's permissions. Whatever cannot be read is recorded, so
 * that verdicts depending on it are reported as unknown rather than guessed.
 */
@Component
public class SnapshotLoader {

    private static final JsonMapper JSON = new JsonMapper();
    private static final Pattern NAMESPACE_NAME = Pattern.compile("[a-z0-9]([-a-z0-9]*[a-z0-9])?");

    /**
     * @param policy the kind to report as unreadable when listing fails; null for non-policy resources
     * @param source what to report as missing from the ways in when listing fails, or null
     */
    private record Resource(List<String> groups, List<String> versions, String plural, String kind,
                            boolean namespaced, PolicyKind policy, Coverage.Source source) {
    }

    private static Resource resource(String group, String versions, String plural, String kind, boolean namespaced,
                                     PolicyKind policy) {
        return new Resource(List.of(group), List.of(versions.split(",")), plural, kind, namespaced, policy, null);
    }

    private static Resource way(String group, String versions, String plural, String kind, Coverage.Source source) {
        return new Resource(List.of(group), List.of(versions.split(",")), plural, kind, true, null, source);
    }

    private static Resource calico(String plural, String kind, boolean namespaced, PolicyKind policy) {
        return new Resource(List.of("projectcalico.org", "crd.projectcalico.org"), List.of("v3", "v1"), plural, kind,
                namespaced, policy, null);
    }

    private static final List<Resource> RESOURCES = List.of(
            way("", "v1", "pods", "Pod", Coverage.Source.PODS),
            way("", "v1", "services", "Service", Coverage.Source.SERVICES),
            resource("", "v1", "nodes", "Node", false, null),
            resource("discovery.k8s.io", "v1", "endpointslices", "EndpointSlice", true, null),
            way("networking.k8s.io", "v1", "ingresses", "Ingress", Coverage.Source.INGRESSES),
            resource("networking.k8s.io", "v1", "ingressclasses", "IngressClass", false, null),
            way("route.openshift.io", "v1", "routes", "Route", Coverage.Source.ROUTES),
            way("gateway.networking.k8s.io", "v1,v1beta1", "gateways", "Gateway", Coverage.Source.GATEWAYS),
            resource("gateway.networking.k8s.io", "v1,v1beta1", "gatewayclasses", "GatewayClass", false, null),
            way("gateway.networking.k8s.io", "v1,v1beta1", "httproutes", "HTTPRoute", Coverage.Source.GATEWAY_ROUTES),
            way("gateway.networking.k8s.io", "v1,v1alpha2", "grpcroutes", "GRPCRoute", Coverage.Source.GATEWAY_ROUTES),
            way("gateway.networking.k8s.io", "v1,v1alpha3,v1alpha2", "tlsroutes", "TLSRoute",
                    Coverage.Source.GATEWAY_ROUTES),
            way("gateway.networking.k8s.io", "v1,v1alpha2", "tcproutes", "TCPRoute", Coverage.Source.GATEWAY_ROUTES),
            resource("networking.k8s.io", "v1", "networkpolicies", "NetworkPolicy", true, PolicyKind.NETWORK_POLICY),
            resource("policy.networking.k8s.io", "v1alpha1", "adminnetworkpolicies", "AdminNetworkPolicy", false,
                    PolicyKind.ADMIN_NETWORK_POLICY),
            resource("policy.networking.k8s.io", "v1alpha1", "baselineadminnetworkpolicies",
                    "BaselineAdminNetworkPolicy", false, PolicyKind.BASELINE_ADMIN_NETWORK_POLICY),
            resource("policy.networking.k8s.io", "v1beta1,v1alpha2", "clusternetworkpolicies",
                    "ClusterNetworkPolicy", false, PolicyKind.CLUSTER_NETWORK_POLICY),
            resource("k8s.ovn.org", "v1", "egressfirewalls", "EgressFirewall", true, PolicyKind.EGRESS_FIREWALL),
            resource("cilium.io", "v2", "ciliumnetworkpolicies", "CiliumNetworkPolicy", true,
                    PolicyKind.CILIUM_NETWORK_POLICY),
            resource("cilium.io", "v2", "ciliumclusterwidenetworkpolicies", "CiliumClusterwideNetworkPolicy", false,
                    PolicyKind.CILIUM_CLUSTERWIDE_NETWORK_POLICY),
            calico("networkpolicies", "NetworkPolicy", true, PolicyKind.CALICO_NETWORK_POLICY),
            calico("globalnetworkpolicies", "GlobalNetworkPolicy", false, PolicyKind.CALICO_GLOBAL_NETWORK_POLICY),
            calico("tiers", "Tier", false, PolicyKind.CALICO_TIER),
            calico("networksets", "NetworkSet", true, PolicyKind.CALICO_NETWORK_SET),
            calico("globalnetworksets", "GlobalNetworkSet", false, PolicyKind.CALICO_GLOBAL_NETWORK_SET));

    /** @param namespaceHints namespaces the person named, used when namespaces cannot be listed */
    public ClusterSnapshot load(KubernetesApi api, Collection<String> namespaceHints) {
        SnapshotBuilder builder = new SnapshotBuilder();
        Map<String, List<String>> groups = discoverGroups(api);
        groups.keySet().forEach(builder::apiGroup);
        Set<String> namespaces = loadNamespaces(api, groups, namespaceHints, builder);

        Map<String, Set<String>> served = new ConcurrentHashMap<>();
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<?>> tasks = new ArrayList<>();
            for (Resource resource : RESOURCES) {
                tasks.add(executor.submit(() -> loadResource(api, groups, served, namespaces, resource, builder)));
            }
            for (Future<?> task : tasks) {
                task.get();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ClusterUnavailableException("Interrupted while reading the cluster.", e);
        } catch (ExecutionException e) {
            if (e.getCause() instanceof RuntimeException runtime) {
                throw runtime;
            }
            throw new ClusterUnavailableException("Reading the cluster failed.", e);
        }
        return builder.build();
    }

    private Map<String, List<String>> discoverGroups(KubernetesApi api) {
        KubernetesApi.Response response = api.get("/apis");
        requireSession(response);
        if (!response.ok()) {
            throw new ClusterUnavailableException(
                    "The cluster answered " + response.status() + " to API discovery.", null);
        }
        Map<String, List<String>> groups = new LinkedHashMap<>();
        for (JsonNode group : parse(response).path("groups")) {
            List<String> versions = new ArrayList<>();
            group.path("versions").forEach(v -> versions.add(v.path("version").asString()));
            groups.put(group.path("name").asString(), versions);
        }
        return groups;
    }

    private Set<String> loadNamespaces(KubernetesApi api, Map<String, List<String>> groups,
                                       Collection<String> hints, SnapshotBuilder builder) {
        Set<String> names = new TreeSet<>();
        if (list(api, "/api/v1/namespaces", item -> {
            builder.add("v1", "Namespace", item);
            names.add(item.path("metadata").path("name").asString());
        }) == 200) {
            return names;
        }
        builder.restrictedNamespaces();
        if (groups.containsKey("project.openshift.io")) {
            list(api, "/apis/project.openshift.io/v1/projects", item -> {
                builder.add("project.openshift.io/v1", "Project", item);
                names.add(item.path("metadata").path("name").asString());
            });
        }
        hints.stream().filter(h -> NAMESPACE_NAME.matcher(h).matches()).forEach(names::add);
        for (String name : names) {
            KubernetesApi.Response response = api.get("/api/v1/namespaces/" + name);
            if (response.ok()) {
                builder.add("v1", "Namespace", parse(response));
            } else {
                builder.namespaceWithoutLabels(name);
            }
        }
        if (names.isEmpty()) {
            builder.warning("Your account cannot list namespaces. Sign in again and name the namespaces you work in.");
        }
        return names;
    }

    private void loadResource(KubernetesApi api, Map<String, List<String>> groups, Map<String, Set<String>> served,
                              Set<String> namespaces, Resource resource, SnapshotBuilder builder) {
        String group = null;
        String version = null;
        boolean unsupportedVersion = false;
        for (String candidate : resource.groups()) {
            if (candidate.isEmpty()) {
                group = candidate;
                version = "v1";
                break;
            }
            if (!groups.containsKey(candidate)) {
                continue;
            }
            for (String v : resource.versions()) {
                if (groups.get(candidate).contains(v)
                        && served(api, served, candidate + "/" + v).contains(resource.plural())) {
                    group = candidate;
                    version = v;
                    break;
                }
            }
            if (group != null) {
                break;
            }
            unsupportedVersion |= groups.get(candidate).stream().noneMatch(resource.versions()::contains);
        }
        if (group == null) {
            if (unsupportedVersion && resource.policy() != null) {
                builder.unreadable(resource.policy()).warning(resource.kind()
                        + " is served only in a version Napoli does not understand, so results are marked unknown.");
            }
            return;
        }

        String apiVersion = group.isEmpty() ? version : group + "/" + version;
        String root = group.isEmpty() ? "/api/v1" : "/apis/" + apiVersion;
        int status = list(api, root + "/" + resource.plural(),
                item -> builder.add(apiVersion, resource.kind(), item));
        if (status == 200 || status == 404) {
            return;
        }
        if (status != 403) {
            builder.warning("Reading " + resource.plural() + " failed with status " + status + ".");
        }
        if (!resource.namespaced() || namespaces.isEmpty()) {
            if (resource.policy() != null) {
                builder.unreadable(resource.policy());
            }
            if (resource.source() != null) {
                builder.missing(resource.source());
            }
            return;
        }
        for (String namespace : namespaces) {
            int inNamespace = list(api, root + "/namespaces/" + namespace + "/" + resource.plural(),
                    item -> builder.add(apiVersion, resource.kind(), item));
            if (inNamespace != 200 && inNamespace != 404) {
                if (resource.policy() != null) {
                    builder.unreadable(resource.policy(), namespace);
                }
                if (resource.source() != null) {
                    builder.missing(resource.source(), namespace);
                }
            }
        }
        // Namespaces outside the visible set may hold policies too.
        if (resource.policy() != null) {
            builder.warning("Showing " + resource.kind() + " objects only for the namespaces you can read.");
        }
    }

    private Set<String> served(KubernetesApi api, Map<String, Set<String>> cache, String groupVersion) {
        return cache.computeIfAbsent(groupVersion, key -> {
            KubernetesApi.Response response = api.get("/apis/" + key);
            requireSession(response);
            Set<String> names = new TreeSet<>();
            if (response.ok()) {
                parse(response).path("resources").forEach(r -> names.add(r.path("name").asString()));
            }
            return names;
        });
    }

    /** Lists with pagination and returns the status of the last request. */
    private int list(KubernetesApi api, String path, java.util.function.Consumer<JsonNode> consumer) {
        String token = "";
        do {
            String query = "?limit=500" + (token.isEmpty() ? ""
                    : "&continue=" + URLEncoder.encode(token, StandardCharsets.UTF_8));
            KubernetesApi.Response response = api.get(path + query);
            requireSession(response);
            if (!response.ok()) {
                return response.status();
            }
            JsonNode body = parse(response);
            body.path("items").forEach(consumer);
            token = body.path("metadata").path("continue").asString("");
        } while (!token.isEmpty());
        return 200;
    }

    private static void requireSession(KubernetesApi.Response response) {
        if (response.status() == 401) {
            throw new SessionExpiredException();
        }
    }

    private static JsonNode parse(KubernetesApi.Response response) {
        try {
            return JSON.readTree(response.body());
        } catch (JacksonException e) {
            throw new ClusterUnavailableException("The cluster sent an answer that is not JSON.", e);
        }
    }
}
