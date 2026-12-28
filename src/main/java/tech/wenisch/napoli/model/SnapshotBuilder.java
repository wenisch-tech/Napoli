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
    private String defaultIngressClass;
    private final List<Gateway> gateways = new ArrayList<>();
    private final Map<String, String> gatewayClasses = new LinkedHashMap<>();
    private final Set<Coverage.Source> missingEverywhere = EnumSet.noneOf(Coverage.Source.class);
    private final Map<String, Set<Coverage.Source>> missingByNamespace = new HashMap<>();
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
            case "networking.k8s.io/IngressClass" -> {
                ingressClasses.put(name, item.path("spec").path("controller").asString(""));
                if (metadata.path("annotations").path("ingressclass.kubernetes.io/is-default-class").asString("")
                        .equals("true")) {
                    defaultIngressClass = name;
                }
            }
            case "route.openshift.io/Route" -> addOpenShiftRoute(namespace, name, item);
            case "gateway.networking.k8s.io/Gateway" -> addGateway(namespace, name, item);
            case "gateway.networking.k8s.io/GatewayClass" ->
                    gatewayClasses.put(name, item.path("spec").path("controllerName").asString(""));
            case "gateway.networking.k8s.io/HTTPRoute", "gateway.networking.k8s.io/GRPCRoute",
                 "gateway.networking.k8s.io/TLSRoute", "gateway.networking.k8s.io/TCPRoute" ->
                    addGatewayRoute(kind, namespace, name, item);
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

    public synchronized SnapshotBuilder missing(Coverage.Source source) {
        missingEverywhere.add(source);
        return this;
    }

    public synchronized SnapshotBuilder missing(Coverage.Source source, String namespace) {
        missingByNamespace.computeIfAbsent(namespace, n -> EnumSet.noneOf(Coverage.Source.class)).add(source);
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
                List.copyOf(routes), Map.copyOf(ingressClasses), defaultIngressClass, List.copyOf(gateways),
                Map.copyOf(gatewayClasses), List.copyOf(nodes), List.copyOf(policies),
                new Coverage(Set.copyOf(unreadableEverywhere), Map.copyOf(unreadableByNamespace), restrictedNamespaces,
                        Set.copyOf(missingEverywhere), Map.copyOf(missingByNamespace)),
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
                            port.path("containerPort").asInt(), protocol,
                            port.hasNonNull("hostPort") ? port.path("hostPort").asInt() : null));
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
        List<String> paths = new ArrayList<>();
        List<Route.Backend> backends = new ArrayList<>();
        ingressBackend(namespace, spec.path("defaultBackend"), "everything else", backends, paths);
        for (JsonNode rule : spec.path("rules")) {
            if (rule.hasNonNull("host")) {
                hosts.add(rule.path("host").asString());
            }
            for (JsonNode path : rule.path("http").path("paths")) {
                ingressBackend(namespace, path.path("backend"),
                        rule.path("host").asString("") + path.path("path").asString("/"), backends, paths);
            }
        }
        List<String> addresses = new ArrayList<>();
        for (JsonNode at : item.path("status").path("loadBalancer").path("ingress")) {
            addresses.add(at.hasNonNull("ip") ? at.path("ip").asString() : at.path("hostname").asString());
        }
        routes.add(new Route("Ingress", namespace, name,
                via == null ? List.of() : List.of(new Route.Parent(null, via, true)), List.copyOf(hosts),
                List.copyOf(paths), List.copyOf(addresses), backends.stream().distinct().toList()));
    }

    private void ingressBackend(String namespace, JsonNode backend, String match, List<Route.Backend> target,
                                List<String> paths) {
        JsonNode service = backend.path("service");
        if (service.hasNonNull("name")) {
            JsonNode port = service.path("port");
            String to = port.hasNonNull("number") ? port.path("number").asString() : port.path("name").asString(null);
            target.add(new Route.Backend(namespace, service.path("name").asString(), to));
            paths.add(match + " to " + service.path("name").asString() + (to == null ? "" : ":" + to));
        }
    }

    private void addOpenShiftRoute(String namespace, String name, JsonNode item) {
        JsonNode spec = item.path("spec");
        String port = spec.path("port").hasNonNull("targetPort")
                ? spec.path("port").path("targetPort").asString() : null;
        List<Route.Backend> backends = new ArrayList<>();
        List<String> paths = new ArrayList<>();
        List<JsonNode> targets = new ArrayList<>();
        targets.add(spec.path("to"));
        spec.path("alternateBackends").forEach(targets::add);
        for (JsonNode to : targets) {
            if (to.hasNonNull("name")) {
                backends.add(new Route.Backend(namespace, to.path("name").asString(), port));
                paths.add(spec.path("host").asString("") + spec.path("path").asString("/") + " to "
                        + to.path("name").asString());
            }
        }
        List<Route.Parent> parents = new ArrayList<>();
        for (JsonNode router : item.path("status").path("ingress")) {
            parents.add(new Route.Parent(null, router.path("routerName").asString("default"),
                    !refused(router.path("conditions"), "Admitted")));
        }
        if (parents.isEmpty()) {
            parents.add(new Route.Parent(null, "default", true));
        }
        routes.add(new Route("Route", namespace, name, List.copyOf(parents),
                spec.hasNonNull("host") ? List.of(spec.path("host").asString()) : List.of(), List.copyOf(paths),
                List.of(), List.copyOf(backends)));
    }

    private void addGateway(String namespace, String name, JsonNode item) {
        JsonNode spec = item.path("spec");
        List<Gateway.Listener> listeners = new ArrayList<>();
        for (JsonNode listener : spec.path("listeners")) {
            listeners.add(new Gateway.Listener(listener.path("name").asString(""), listener.path("port").asInt(),
                    listener.path("protocol").asString(""), listener.path("hostname").asString(null)));
        }
        List<String> addresses = new ArrayList<>();
        item.path("status").path("addresses").forEach(a -> addresses.add(a.path("value").asString()));
        gateways.add(new Gateway(namespace, name, spec.path("gatewayClassName").asString(""),
                List.copyOf(listeners), List.copyOf(addresses)));
    }

    private void addGatewayRoute(String kind, String namespace, String name, JsonNode item) {
        JsonNode spec = item.path("spec");
        List<Route.Parent> parents = new ArrayList<>();
        for (JsonNode parent : spec.path("parentRefs")) {
            // A route may attach to a Service instead, inside a mesh; that is no way in from outside.
            if (!parent.path("kind").asString("Gateway").equals("Gateway")) {
                continue;
            }
            String parentNamespace = parent.path("namespace").asString(namespace);
            String parentName = parent.path("name").asString("");
            boolean accepted = item.path("status").path("parents").valueStream().noneMatch(status -> {
                JsonNode of = status.path("parentRef");
                return of.path("name").asString("").equals(parentName)
                        && of.path("namespace").asString(namespace).equals(parentNamespace)
                        && refused(status.path("conditions"), "Accepted");
            });
            Route.Parent found = new Route.Parent(parentNamespace, parentName, accepted);
            if (!parents.contains(found)) {
                parents.add(found);
            }
        }
        if (parents.isEmpty()) {
            return;
        }
        List<String> hosts = new ArrayList<>();
        spec.path("hostnames").forEach(h -> hosts.add(h.asString()));
        List<String> paths = new ArrayList<>();
        List<Route.Backend> backends = new ArrayList<>();
        for (JsonNode rule : spec.path("rules")) {
            String match = rule.path("matches").valueStream()
                    .map(m -> m.path("path").path("value").asString(""))
                    .filter(v -> !v.isEmpty()).findFirst().orElse("");
            for (JsonNode ref : rule.path("backendRefs")) {
                if (ref.path("kind").asString("Service").equals("Service")) {
                    Route.Backend backend = new Route.Backend(ref.path("namespace").asString(namespace),
                            ref.path("name").asString(), ref.path("port").asString(null));
                    backends.add(backend);
                    paths.add((match.isEmpty() ? "" : match + " ") + "to " + backend.service()
                            + (backend.port() == null ? "" : ":" + backend.port()));
                }
            }
        }
        routes.add(new Route(kind, namespace, name, List.copyOf(parents), List.copyOf(hosts),
                paths.stream().distinct().toList(), List.of(), backends.stream().distinct().toList()));
    }

    private static boolean refused(JsonNode conditions, String type) {
        return conditions.valueStream().anyMatch(c -> c.path("type").asString("").equals(type)
                && c.path("status").asString("").equals("False"));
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
