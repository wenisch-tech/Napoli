package tech.wenisch.napoli.model;

import tools.jackson.databind.JsonNode;
import tools.jackson.dataformat.yaml.YAMLMapper;

import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;

/** Turns Kubernetes manifests into a {@link ClusterSnapshot}. */
public class SnapshotBuilder {

    private static final Pattern CRON_SUFFIX = Pattern.compile("(.+)-\\d{8,}");

    private final Map<String, Namespace> namespaces = new TreeMap<>();
    private final List<Pod> pods = new ArrayList<>();
    private final List<Service> services = new ArrayList<>();
    private final List<Endpoint> endpoints = new ArrayList<>();
    private final List<Route> routes = new ArrayList<>();
    private final Map<String, String> ingressClasses = new LinkedHashMap<>();
    private final List<Node> nodes = new ArrayList<>();
    private final List<PolicyObject> policies = new ArrayList<>();
    private final Set<PolicyKind> unreadableEverywhere = EnumSet.noneOf(PolicyKind.class);
    private final Map<String, Set<PolicyKind>> unreadableByNamespace = new HashMap<>();
    private final Set<String> apiGroups = new HashSet<>();
    private final List<String> warnings = new ArrayList<>();
    private boolean restrictedNamespaces;
    private Cni cni;

    /** Builds a snapshot from a multi-document YAML string; every object carries apiVersion and kind. */
    public static SnapshotBuilder fromYaml(String yaml) {
        SnapshotBuilder builder = new SnapshotBuilder();
        YAMLMapper mapper = new YAMLMapper();
        for (String document : yaml.split("(?m)^---\\s*$")) {
            if (document.isBlank()) {
                continue;
            }
            JsonNode node = mapper.readTree(document);
            if (node != null && node.isObject()) {
                builder.add(node.path("apiVersion").asString(), node.path("kind").asString(), node);
            }
        }
        return builder;
    }

    public synchronized SnapshotBuilder add(String apiVersion, String kind, JsonNode item) {
        JsonNode metadata = item.path("metadata");
        String name = metadata.path("name").asString("");
        String namespace = metadata.path("namespace").asString("");
        String group = apiVersion.contains("/") ? apiVersion.substring(0, apiVersion.indexOf('/')) : "";
        switch (group + "/" + kind) {
            case "/Namespace" -> addNamespace(name, stringMap(metadata.path("labels")), true);
            case "project.openshift.io/Project" -> addNamespace(name, stringMap(metadata.path("labels")), false);
            case "/Pod" -> addPod(namespace, name, item);
            case "/Service" -> addService(namespace, name, item);
            case "/Node" -> addNode(name, item);
            case "discovery.k8s.io/EndpointSlice" -> addEndpointSlice(namespace, item);
            case "networking.k8s.io/Ingress" -> addIngress(namespace, name, item);
            case "networking.k8s.io/IngressClass" ->
                    ingressClasses.put(name, item.path("spec").path("controller").asString(""));
            case "route.openshift.io/Route" -> addOpenShiftRoute(namespace, name, item);
            case "gateway.networking.k8s.io/HTTPRoute" -> addHttpRoute(namespace, name, item);
            case "networking.k8s.io/NetworkPolicy" -> addPolicy(PolicyKind.NETWORK_POLICY, apiVersion, namespace, name, item);
            case "policy.networking.k8s.io/AdminNetworkPolicy" ->
                    addPolicy(PolicyKind.ADMIN_NETWORK_POLICY, apiVersion, "", name, item);
            case "policy.networking.k8s.io/BaselineAdminNetworkPolicy" ->
                    addPolicy(PolicyKind.BASELINE_ADMIN_NETWORK_POLICY, apiVersion, "", name, item);
            case "policy.networking.k8s.io/ClusterNetworkPolicy" ->
                    addPolicy(PolicyKind.CLUSTER_NETWORK_POLICY, apiVersion, "", name, item);
            case "k8s.ovn.org/EgressFirewall" -> addPolicy(PolicyKind.EGRESS_FIREWALL, apiVersion, namespace, name, item);
            case "cilium.io/CiliumNetworkPolicy" -> addPolicy(PolicyKind.CILIUM_NETWORK_POLICY, apiVersion, namespace, name, item);
            case "cilium.io/CiliumClusterwideNetworkPolicy" ->
                    addPolicy(PolicyKind.CILIUM_CLUSTERWIDE_NETWORK_POLICY, apiVersion, "", name, item);
            case "projectcalico.org/NetworkPolicy", "crd.projectcalico.org/NetworkPolicy" ->
                    addCalico(PolicyKind.CALICO_NETWORK_POLICY, apiVersion, namespace, name, item);
            case "projectcalico.org/GlobalNetworkPolicy", "crd.projectcalico.org/GlobalNetworkPolicy" ->
                    addCalico(PolicyKind.CALICO_GLOBAL_NETWORK_POLICY, apiVersion, "", name, item);
            case "projectcalico.org/Tier", "crd.projectcalico.org/Tier" ->
                    addPolicy(PolicyKind.CALICO_TIER, apiVersion, "", name, item);
            case "projectcalico.org/NetworkSet", "crd.projectcalico.org/NetworkSet" ->
                    addPolicy(PolicyKind.CALICO_NETWORK_SET, apiVersion, namespace, name, item);
            case "projectcalico.org/GlobalNetworkSet", "crd.projectcalico.org/GlobalNetworkSet" ->
                    addPolicy(PolicyKind.CALICO_GLOBAL_NETWORK_SET, apiVersion, "", name, item);
            default -> {
            }
        }
        return this;
    }

    public synchronized SnapshotBuilder restrictedNamespaces() {
        restrictedNamespaces = true;
        return this;
    }

    public synchronized SnapshotBuilder unreadable(PolicyKind kind) {
        unreadableEverywhere.add(kind);
        return this;
    }

    public synchronized SnapshotBuilder unreadable(PolicyKind kind, String namespace) {
        unreadableByNamespace.computeIfAbsent(namespace, n -> EnumSet.noneOf(PolicyKind.class)).add(kind);
        return this;
    }

    public synchronized SnapshotBuilder apiGroup(String group) {
        apiGroups.add(group);
        return this;
    }

    public synchronized SnapshotBuilder warning(String warning) {
        warnings.add(warning);
        return this;
    }

    public synchronized SnapshotBuilder cni(Cni value) {
        cni = value;
        return this;
    }

    public synchronized ClusterSnapshot build() {
        pods.stream().map(Pod::namespace).distinct().forEach(n -> namespaces.computeIfAbsent(n,
                ns -> new Namespace(ns, Map.of("kubernetes.io/metadata.name", ns), false)));
        pods.sort(java.util.Comparator.comparing(Pod::namespace).thenComparing(Pod::name));
        services.sort(java.util.Comparator.comparing(Service::namespace).thenComparing(Service::name));
        return new ClusterSnapshot(
                new LinkedHashMap<>(namespaces), List.copyOf(pods), List.copyOf(services), List.copyOf(endpoints),
                List.copyOf(routes), Map.copyOf(ingressClasses), List.copyOf(nodes), List.copyOf(policies),
                new Coverage(Set.copyOf(unreadableEverywhere), Map.copyOf(unreadableByNamespace), restrictedNamespaces),
                cni != null ? cni : detectCni(), List.copyOf(warnings), Instant.now());
    }

    private Cni detectCni() {
        Set<Cni> running = EnumSet.noneOf(Cni.class);
        for (Pod pod : pods) {
            switch (pod.labels().getOrDefault("k8s-app", pod.labels().getOrDefault("app", ""))) {
                case "calico-node", "canal" -> running.add(Cni.CALICO);
                case "cilium" -> running.add(Cni.CILIUM);
                case "ovnkube-node" -> running.add(Cni.OVN_KUBERNETES);
                case "kindnet" -> running.add(Cni.KINDNET);
                case "flannel" -> running.add(Cni.FLANNEL);
                default -> {
                }
            }
        }
        // The enum is ordered so that a policy engine wins over the plugin that only moves packets.
        if (!running.isEmpty()) {
            return running.iterator().next();
        }
        if (apiGroups.contains("cilium.io")) {
            return Cni.CILIUM;
        }
        if (apiGroups.contains("k8s.ovn.org")) {
            return Cni.OVN_KUBERNETES;
        }
        if (apiGroups.contains("projectcalico.org") || apiGroups.contains("crd.projectcalico.org")) {
            return Cni.CALICO;
        }
        return Cni.UNKNOWN;
    }

    private void addNamespace(String name, Map<String, String> labels, boolean labelsKnown) {
        Map<String, String> all = new HashMap<>(labels);
        all.put("kubernetes.io/metadata.name", name);
        Namespace existing = namespaces.get(name);
        if (existing == null || !existing.labelsKnown()) {
            namespaces.put(name, new Namespace(name, Map.copyOf(all), labelsKnown));
        }
    }

    /** A namespace the person works in but whose object cannot be read. */
    public synchronized SnapshotBuilder namespaceWithoutLabels(String name) {
        addNamespace(name, Map.of(), false);
        return this;
    }

    private void addPod(String namespace, String name, JsonNode item) {
        JsonNode spec = item.path("spec");
        JsonNode status = item.path("status");
        String phase = status.path("phase").asString("");
        if (phase.equals("Succeeded") || phase.equals("Failed")) {
            return;
        }
        Map<String, String> labels = stringMap(item.path("metadata").path("labels"));

        List<String> ips = new ArrayList<>();
        for (JsonNode ip : status.path("podIPs")) {
            ips.add(ip.path("ip").asString());
        }
        if (ips.isEmpty() && status.hasNonNull("podIP")) {
            ips.add(status.path("podIP").asString());
        }

        List<ContainerPort> ports = new ArrayList<>();
        for (JsonNode container : spec.path("containers")) {
            for (JsonNode port : container.path("ports")) {
                Protocol protocol = Protocol.parse(port.path("protocol").asString(null));
                if (protocol != null) {
                    ports.add(new ContainerPort(port.path("name").asString(null),
                            port.path("containerPort").asInt(), protocol));
                }
            }
        }

        boolean ready = false;
        for (JsonNode condition : status.path("conditions")) {
            if (condition.path("type").asString("").equals("Ready")) {
                ready = condition.path("status").asString("").equals("True");
            }
        }

        String kind = "Pod";
        String workload = name;
        for (JsonNode owner : item.path("metadata").path("ownerReferences")) {
            if (!owner.path("controller").asBoolean(false)) {
                continue;
            }
            String ownerKind = owner.path("kind").asString("");
            String ownerName = owner.path("name").asString("");
            if (ownerKind.equals("Node")) {
                break;
            }
            kind = ownerKind;
            workload = ownerName;
            String hash = labels.get("pod-template-hash");
            if (ownerKind.equals("ReplicaSet") && hash != null && ownerName.endsWith("-" + hash)) {
                kind = "Deployment";
                workload = ownerName.substring(0, ownerName.length() - hash.length() - 1);
            } else if (ownerKind.equals("ReplicationController") && labels.containsKey("deploymentconfig")) {
                kind = "DeploymentConfig";
                workload = labels.get("deploymentconfig");
            } else if (ownerKind.equals("Job")) {
                var cron = CRON_SUFFIX.matcher(ownerName);
                if (cron.matches()) {
                    kind = "CronJob";
                    workload = cron.group(1);
                }
            }
        }

        pods.add(new Pod(namespace, name, labels, List.copyOf(ips), spec.path("hostNetwork").asBoolean(false),
                spec.path("serviceAccountName").asString("default"), List.copyOf(ports), kind, workload,
                spec.path("nodeName").asString(null), ready));
    }

    private void addService(String namespace, String name, JsonNode item) {
        JsonNode spec = item.path("spec");
        List<ServicePort> ports = new ArrayList<>();
        for (JsonNode port : spec.path("ports")) {
            Protocol protocol = Protocol.parse(port.path("protocol").asString(null));
            if (protocol == null) {
                continue;
            }
            int number = port.path("port").asInt();
            String target = port.hasNonNull("targetPort") ? port.path("targetPort").asString() : String.valueOf(number);
            ports.add(new ServicePort(port.path("name").asString(null), number, target, protocol,
                    port.hasNonNull("nodePort") ? port.path("nodePort").asInt() : null));
        }
        List<String> external = new ArrayList<>();
        for (JsonNode ip : spec.path("externalIPs")) {
            external.add(ip.asString());
        }
        for (JsonNode ingress : item.path("status").path("loadBalancer").path("ingress")) {
            external.add(ingress.hasNonNull("ip") ? ingress.path("ip").asString() : ingress.path("hostname").asString());
        }
        services.add(new Service(namespace, name, spec.path("type").asString("ClusterIP"),
                stringMap(item.path("metadata").path("labels")), stringMap(spec.path("selector")), List.copyOf(ports),
                spec.path("externalTrafficPolicy").asString("").equals("Local"), List.copyOf(external)));
    }

    private void addNode(String name, JsonNode item) {
        List<String> ips = new ArrayList<>();
        for (JsonNode address : item.path("status").path("addresses")) {
            if (address.path("type").asString("").endsWith("IP")) {
                ips.add(address.path("address").asString());
            }
        }
        nodes.add(new Node(name, stringMap(item.path("metadata").path("labels")), List.copyOf(ips)));
    }

    private void addEndpointSlice(String namespace, JsonNode item) {
        String service = item.path("metadata").path("labels").path("kubernetes.io/service-name").asString(null);
        if (service == null) {
            return;
        }
        for (JsonNode endpoint : item.path("endpoints")) {
            List<String> addresses = new ArrayList<>();
            for (JsonNode address : endpoint.path("addresses")) {
                addresses.add(address.asString());
            }
            JsonNode target = endpoint.path("targetRef");
            endpoints.add(new Endpoint(namespace, service, List.copyOf(addresses),
                    target.path("kind").asString("").equals("Pod") ? target.path("name").asString(null) : null));
        }
    }

    private void addIngress(String namespace, String name, JsonNode item) {
        JsonNode spec = item.path("spec");
        String via = spec.path("ingressClassName").asString(
                item.path("metadata").path("annotations").path("kubernetes.io/ingress.class").asString(null));
        List<String> hosts = new ArrayList<>();
        List<Route.Backend> backends = new ArrayList<>();
        ingressBackend(namespace, spec.path("defaultBackend"), backends);
        for (JsonNode rule : spec.path("rules")) {
            if (rule.hasNonNull("host")) {
                hosts.add(rule.path("host").asString());
            }
            for (JsonNode path : rule.path("http").path("paths")) {
                ingressBackend(namespace, path.path("backend"), backends);
            }
        }
        routes.add(new Route("Ingress", namespace, name, via, List.copyOf(hosts),
                backends.stream().distinct().toList()));
    }

    private void ingressBackend(String namespace, JsonNode backend, List<Route.Backend> target) {
        JsonNode service = backend.path("service");
        if (service.hasNonNull("name")) {
            JsonNode port = service.path("port");
            target.add(new Route.Backend(namespace, service.path("name").asString(), port.hasNonNull("number")
                    ? port.path("number").asString() : port.path("name").asString(null)));
        }
    }

    private void addOpenShiftRoute(String namespace, String name, JsonNode item) {
        JsonNode spec = item.path("spec");
        String port = spec.path("port").hasNonNull("targetPort")
                ? spec.path("port").path("targetPort").asString() : null;
        List<Route.Backend> backends = new ArrayList<>();
        List<JsonNode> targets = new ArrayList<>();
        targets.add(spec.path("to"));
        spec.path("alternateBackends").forEach(targets::add);
        for (JsonNode to : targets) {
            if (to.hasNonNull("name")) {
                backends.add(new Route.Backend(namespace, to.path("name").asString(), port));
            }
        }
        routes.add(new Route("Route", namespace, name, "openshift-router",
                spec.hasNonNull("host") ? List.of(spec.path("host").asString()) : List.of(), List.copyOf(backends)));
    }

    private void addHttpRoute(String namespace, String name, JsonNode item) {
        JsonNode spec = item.path("spec");
        String via = null;
        for (JsonNode parent : spec.path("parentRefs")) {
            via = parent.path("namespace").asString(namespace) + "/" + parent.path("name").asString("");
            break;
        }
        List<String> hosts = new ArrayList<>();
        spec.path("hostnames").forEach(h -> hosts.add(h.asString()));
        List<Route.Backend> backends = new ArrayList<>();
        for (JsonNode rule : spec.path("rules")) {
            for (JsonNode ref : rule.path("backendRefs")) {
                if (ref.path("kind").asString("Service").equals("Service")) {
                    backends.add(new Route.Backend(ref.path("namespace").asString(namespace),
                            ref.path("name").asString(), ref.path("port").asString(null)));
                }
            }
        }
        routes.add(new Route("HTTPRoute", namespace, name, via, List.copyOf(hosts),
                backends.stream().distinct().toList()));
    }

    private void addPolicy(PolicyKind kind, String apiVersion, String namespace, String name, JsonNode item) {
        policies.add(new PolicyObject(kind, apiVersion, namespace, name, item));
    }

    private void addCalico(PolicyKind kind, String apiVersion, String namespace, String name, JsonNode item) {
        // Calico mirrors Kubernetes policies under these prefixes; they are evaluated from the originals.
        if (name.startsWith("knp.") || name.startsWith("kanp.") || name.startsWith("kbanp.")
                || name.startsWith("kcnp.") || name.startsWith("ossg.")) {
            return;
        }
        addPolicy(kind, apiVersion, namespace, name, item);
    }

    private static Map<String, String> stringMap(JsonNode node) {
        Map<String, String> result = new LinkedHashMap<>();
        for (var entry : node.properties()) {
            result.put(entry.getKey(), entry.getValue().asString(""));
        }
        return result;
    }
}
