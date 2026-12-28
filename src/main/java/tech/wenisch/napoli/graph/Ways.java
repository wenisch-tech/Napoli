package tech.wenisch.napoli.graph;

import tech.wenisch.napoli.model.ClusterSnapshot;
import tech.wenisch.napoli.model.ContainerPort;
import tech.wenisch.napoli.model.Coverage;
import tech.wenisch.napoli.model.Gateway;
import tech.wenisch.napoli.model.Node;
import tech.wenisch.napoli.model.Pod;
import tech.wenisch.napoli.model.Route;
import tech.wenisch.napoli.model.Service;
import tech.wenisch.napoli.model.ServicePort;
import tech.wenisch.napoli.policy.IpRange;
import tech.wenisch.napoli.policy.Outcome;
import tech.wenisch.napoli.policy.PolicyEvaluator;
import tech.wenisch.napoli.policy.PortSet;
import tech.wenisch.napoli.policy.State;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;

/**
 * The ways in from outside the cluster, each as the path it takes: an entrance (a Service or node
 * port that is reachable from outside), the gateway behind it, a route, a Service and the pods.
 *
 * <p>A way in exists only where an object creates one. Where that object cannot be read, the way is
 * kept and reported as unknown rather than dropped.
 */
final class Ways {

    private static final Set<String> CONTROLLER_APPS = Set.of("ingress-nginx", "traefik", "haproxy-ingress",
            "kubernetes-ingress", "contour", "envoy", "envoy-gateway", "kong", "nginx-gateway-fabric",
            "nginx-ingress", "bunkerweb");
    private static final String ROUTER_LABEL = "ingresscontroller.operator.openshift.io/deployment-ingresscontroller";

    /** The first hop, from outside into the pods that take the traffic in. */
    record Entry(Outcome outcome, PortSet relevant, Pod into, State state) {
    }

    /**
     * One pod reached along one path.
     *
     * @param path   node ids from the entrance, or from the gateway when nothing is known to publish it
     * @param entry  the hop into the gateway's pods; null when the outcome already is the first hop
     * @param first  the verdict of the first hop, which the links before the routes carry
     * @param open   false when the path leads nowhere from outside
     * @param via    the way into the pods of the innermost gateway, when that gateway stands behind
     *               another one; null otherwise
     */
    record Way(List<String> path, Pod target, Entry entry, State first, Outcome outcome, PortSet relevant,
               boolean open, Way via) {

        State state() {
            State last = outcome.known().stateFor(relevant);
            if (entry != null) {
                last = States.worst(List.of(first, last));
            }
            return via == null ? last : States.worst(List.of(via.state(), last));
        }
    }

    /** What leads up to a gateway: the nodes, and what policy makes of getting that far. */
    private record Prefix(List<String> path, Entry entry, State first, Way via) {
    }

    /** A gateway whose entrances are known but whose routes are still to be followed. */
    private record Pending(Item item, Proxy proxy, List<Route> routes, Gateway api) {
    }

    record Edge(String from, String to) {
    }

    private static final class Item {
        final String id;
        final Views.Level level;
        final String kind;
        final String name;
        final String namespace;
        /** How many gateways stand before this one on the way in. */
        int tier;
        final Set<String> hosts = new LinkedHashSet<>();
        final Set<String> addresses = new LinkedHashSet<>();
        final Set<String> tags = new LinkedHashSet<>();
        final Set<String> details = new LinkedHashSet<>();

        Item(String id, Views.Level level, String kind, String name, String namespace) {
            this.id = id;
            this.level = level;
            this.kind = kind;
            this.name = name;
            this.namespace = namespace;
        }
    }

    /**
     * What stands behind a gateway.
     *
     * @param entrances the nodes outside traffic arrives at, empty when none was found
     * @param pods      the pods that send the traffic on
     */
    private record Proxy(List<String> entrances, List<Pod> pods) {
    }

    private final ClusterSnapshot snapshot;
    private final PolicyEvaluator evaluator;
    private final Map<String, Map<String, List<Pod>>> workloads;
    private final List<IpRange> internal;
    private final Map<String, Item> items = new LinkedHashMap<>();
    private final List<Way> ways = new ArrayList<>();
    private final Set<Edge> edges = new LinkedHashSet<>();
    private final Map<String, Entry> entries = new LinkedHashMap<>();
    /** Services already standing for a gateway, which therefore are not entrances of their own. */
    private final Set<String> taken = new LinkedHashSet<>();
    private final List<Pending> pending = new ArrayList<>();

    Ways(ClusterSnapshot snapshot, PolicyEvaluator evaluator, Map<String, Map<String, List<Pod>>> workloads,
         List<String> internalCidrs) {
        this.snapshot = snapshot;
        this.evaluator = evaluator;
        this.workloads = workloads;
        this.internal = internalCidrs.stream().map(IpRange::parseRequired).toList();
        buildGateways();
        buildServices();
        buildHostPorts();
    }

    List<Way> all() {
        return ways;
    }

    Set<Edge> edges() {
        return edges;
    }

    boolean has(String id) {
        return items.containsKey(id);
    }

    String name(String id) {
        Item item = items.get(id);
        return item == null ? id : label(item);
    }

    Views.Level level(String id) {
        Item item = items.get(id);
        return item == null ? null : item.level;
    }

    boolean tagged(String id, String tag) {
        Item item = items.get(id);
        return item != null && item.tags.contains(tag);
    }

    /** The last gateway a path goes through, or what it starts at when it goes through none. */
    String head(Way way) {
        return way.path().stream().filter(id -> level(id) == Views.Level.GATEWAY).reduce((a, b) -> b)
                .orElse(way.path().getFirst());
    }

    /** Whether a node is a gateway that stands behind another one. */
    boolean inner(String id) {
        Item item = items.get(id);
        return item != null && item.level == Views.Level.GATEWAY && item.tier > 0;
    }

    List<Views.Gateway> views() {
        Map<String, Set<String>> targets = new LinkedHashMap<>();
        Map<String, List<State>> states = new LinkedHashMap<>();
        ways.forEach(way -> way.path().forEach(id -> {
            targets.computeIfAbsent(id, k -> new LinkedHashSet<>()).add("w:" + way.target().workloadId());
            if (way.open()) {
                states.computeIfAbsent(id, k -> new ArrayList<>()).add(way.state());
            }
        }));
        return items.values().stream()
                .sorted(java.util.Comparator.comparing((Item i) -> i.level).thenComparing(i -> i.id))
                .map(item -> {
                    Set<String> tags = new LinkedHashSet<>(item.tags);
                    tags.remove("open");
                    if (states.getOrDefault(item.id, List.of()).stream().allMatch(s -> s == State.BLOCKED)
                            && states.containsKey(item.id)) {
                        tags.add("blocked");
                    }
                    return new Views.Gateway(item.id, item.level, item.kind, item.name, item.namespace,
                            List.copyOf(item.hosts), List.copyOf(item.addresses), List.copyOf(tags),
                            List.copyOf(item.details),
                            List.copyOf(targets.getOrDefault(item.id, Set.of())), item.tier);
                })
                .toList();
    }

    // ---- gateways -------------------------------------------------------------------------

    private void buildGateways() {
        Map<String, List<Route>> ingresses = new TreeMap<>();
        Map<String, List<Route>> routers = new TreeMap<>();
        Map<String, List<Route>> attached = new TreeMap<>();
        snapshot.gateways().forEach(g -> attached.put(g.namespace() + "/" + g.name(), new ArrayList<>()));
        for (Route route : snapshot.routes()) {
            switch (route.kind()) {
                case "Ingress" -> ingresses.computeIfAbsent(route.parents().isEmpty()
                        ? Objects.toString(snapshot.defaultIngressClass(), "default")
                        : route.parents().getFirst().name(), k -> new ArrayList<>()).add(route);
                case "Route" -> route.parents().forEach(p ->
                        routers.computeIfAbsent(p.name(), k -> new ArrayList<>()).add(route));
                default -> route.parents().forEach(p ->
                        attached.computeIfAbsent(p.namespace() + "/" + p.name(), k -> new ArrayList<>()).add(route));
            }
        }
        ingresses.forEach((name, routes) -> ingressGateway(name, routes, ingresses.size() == 1));
        routers.forEach(this::routerGateway);
        attached.forEach(this::apiGateway);
        follow();
    }

    /**
     * Follows the routes of every gateway. Those with an address of their own come first; one without
     * may stand behind them, its pods behind a Service that another gateway's route names, and is
     * followed once that way to it is known.
     */
    private void follow() {
        List<Pending> waiting = new ArrayList<>();
        for (Pending gateway : pending) {
            if (gateway.proxy().entrances().isEmpty()) {
                waiting.add(gateway);
            } else {
                attach(gateway, List.of());
            }
        }
        boolean progress = true;
        while (progress) {
            progress = false;
            for (Pending gateway : List.copyOf(waiting)) {
                Set<String> behind = gateway.proxy().pods().stream().map(Pod::workloadId).collect(Collectors.toSet());
                List<Way> feeders = ways.stream()
                        .filter(w -> w.open() && level(w.path().getLast()) == Views.Level.SERVICE
                                && behind.contains(w.target().workloadId()))
                        .toList();
                if (!feeders.isEmpty()) {
                    waiting.remove(gateway);
                    attach(gateway, feeders);
                    progress = true;
                }
            }
        }
        for (Pending gateway : waiting) {
            if (!gateway.item().tags.contains("missing")) {
                gateway.item().tags.add(entrancesReadable() ? "not-exposed" : "unseen");
                tagPrivate(gateway.item());
            }
            attach(gateway, List.of());
        }
    }

    private void ingressGateway(String className, List<Route> routes, boolean only) {
        Item item = add("gw:gate:ingress:" + className, Views.Level.GATEWAY, "Ingress",
                className.equals("default") ? "Ingress" : "Ingress " + className, "");
        String controller = snapshot.ingressClasses().get(className);
        if (controller != null) {
            item.details.add("Controller " + controller);
        }
        List<Pod> pods = controllers(appsFor(className, controller), className);
        if (pods.isEmpty() && only) {
            // One ingress class and something that looks like a controller: they belong together.
            pods = controllers(CONTROLLER_APPS, className);
        }
        List<String> addresses = routes.stream().flatMap(r -> r.addresses().stream()).distinct().toList();
        pending.add(new Pending(item, proxy(item, addresses, pods, List.of()), routes, null));
    }

    private void routerGateway(String router, List<Route> routes) {
        Item item = add("gw:gate:router:" + router, Views.Level.GATEWAY, "Router", "OpenShift router", "");
        List<Pod> pods = snapshot.pods().stream()
                .filter(p -> router.equals(p.labels().get(ROUTER_LABEL))
                        || router.equals("default") && p.labels().containsKey(ROUTER_LABEL))
                .toList();
        pending.add(new Pending(item, proxy(item, List.of(), pods, List.of()), routes, null));
    }

    private void apiGateway(String key, List<Route> routes) {
        String namespace = key.substring(0, key.indexOf('/'));
        String name = key.substring(key.indexOf('/') + 1);
        Gateway gateway = snapshot.gateways().stream()
                .filter(g -> g.namespace().equals(namespace) && g.name().equals(name)).findFirst().orElse(null);
        Item item = add("gw:gate:gateway:" + key, Views.Level.GATEWAY, "Gateway", name, namespace);
        String className = gateway == null ? null : gateway.gatewayClass();
        if (gateway == null) {
            boolean unreadable = snapshot.coverage().missing(Coverage.Source.GATEWAYS, namespace)
                    || snapshot.coverage().restrictedNamespaces();
            item.tags.add(unreadable ? "unreadable" : "missing");
        } else {
            gateway.listeners().forEach(l -> {
                item.details.add(l.protocol() + " " + l.port() + (l.hostname() == null ? "" : " " + l.hostname()));
                if (l.hostname() != null) {
                    item.hosts.add(l.hostname());
                }
            });
            if (className != null && !className.isEmpty()) {
                item.details.add("Class " + className);
            }
        }
        String controller = className == null ? null : snapshot.gatewayClasses().get(className);

        List<Pod> pods = snapshot.pods().stream().filter(p -> belongsTo(p.labels(), p.namespace(), namespace, name))
                .toList();
        List<Service> labelled = snapshot.services().stream()
                .filter(s -> belongsTo(s.labels(), s.namespace(), namespace, name)).toList();
        if (pods.isEmpty() && labelled.isEmpty() && className != null) {
            pods = controllers(appsFor(className, controller), className);
        }
        List<String> addresses = gateway == null ? List.of() : gateway.addresses();
        // Routes pointing at a Gateway that does not exist lead nowhere.
        Proxy proxy = item.tags.contains("missing")
                ? new Proxy(List.of(), List.of()) : proxy(item, addresses, pods, labelled);
        pending.add(new Pending(item, proxy, routes, gateway));
    }

    private static boolean belongsTo(Map<String, String> labels, String namespace, String gatewayNamespace,
                                     String gateway) {
        if (gateway.equals(labels.get("gateway.envoyproxy.io/owning-gateway-name"))
                && gatewayNamespace.equals(labels.get("gateway.envoyproxy.io/owning-gateway-namespace"))) {
            return true;
        }
        return namespace.equals(gatewayNamespace)
                && (gateway.equals(labels.get("gateway.networking.k8s.io/gateway-name"))
                || gateway.equals(labels.get("io.cilium.gateway/owning-gateway")));
    }

    private static Set<String> appsFor(String className, String controller) {
        String text = (className + " " + Objects.toString(controller, "")).toLowerCase();
        if (text.contains("ingress-nginx") || className.equals("nginx") && controller == null) {
            return Set.of("ingress-nginx");
        }
        if (text.contains("traefik")) {
            return Set.of("traefik");
        }
        if (text.contains("haproxy")) {
            return Set.of("haproxy-ingress", "kubernetes-ingress", "haproxy");
        }
        if (text.contains("kong")) {
            return Set.of("kong");
        }
        if (text.contains("contour")) {
            return Set.of("contour", "envoy");
        }
        if (text.contains("envoyproxy") || text.contains("envoy")) {
            return Set.of("envoy");
        }
        if (text.contains("nginx")) {
            return Set.of("nginx-gateway-fabric", "nginx-ingress");
        }
        if (text.contains("bunkerweb")) {
            return Set.of("bunkerweb");
        }
        return Set.of();
    }

    /** Pods of a controller, known by their application label. */
    private List<Pod> controllers(Set<String> apps, String className) {
        return snapshot.pods().stream()
                .filter(p -> apps.contains(p.labels().getOrDefault("app.kubernetes.io/name", ""))
                        || className.equals(p.labels().get("app.kubernetes.io/name")))
                .filter(p -> !"admission-webhook".equals(p.labels().get("app.kubernetes.io/component")))
                // BunkerWeb gives its database and its own controller the same name as what forwards.
                .filter(p -> "bunkerweb".equals(p.labels().getOrDefault("bunkerweb.io/component", "bunkerweb")))
                .toList();
    }

    // ---- which entrance serves a gateway -----------------------------------------------------

    private Proxy proxy(Item gateway, List<String> addresses, List<Pod> candidates, List<Service> labelled) {
        List<Service> exposed = snapshot.services().stream().filter(Service::exposedOutsideCluster).toList();
        List<Pod> pods = new ArrayList<>(candidates);
        List<Service> services = new ArrayList<>();
        List<String> entrances = new ArrayList<>();
        gateway.addresses.addAll(addresses);

        // The address the object reports belongs to a Service.
        List<Service> published = exposed.stream()
                .filter(s -> s.externalAddresses().stream().anyMatch(addresses::contains)).toList();
        if (!published.isEmpty()) {
            services.addAll(published);
            Set<Pod> behind = new LinkedHashSet<>();
            published.forEach(s -> behind.addAll(backends(s)));
            if (!behind.isEmpty()) {
                pods = new ArrayList<>(behind);
            }
        }
        boolean outside = published.isEmpty() && !addresses.isEmpty() && entrancesReadable()
                && addresses.stream().noneMatch(this::isNodeAddress);
        if (!outside) {
            // Proxy Services and pods that say which gateway they serve.
            List<Pod> serving = pods;
            exposed.stream()
                    .filter(s -> !services.contains(s))
                    .filter(s -> labelled.contains(s) || backends(s).stream().anyMatch(serving::contains))
                    .forEach(services::add);
        }
        for (Service service : services) {
            String id = entrance(service);
            taken.add(service.namespace() + "/" + service.name());
            entrances.add(id);
            entries.put(id, entry(pods, service));
        }
        if (outside) {
            String id = "gw:in:outside:" + addresses.getFirst();
            Item item = add(id, Views.Level.ENTRANCE, "External load balancer", addresses.getFirst(), "");
            item.addresses.addAll(addresses);
            item.tags.add("outside");
            tagPrivate(item);
            entrances.add(id);
            entries.put(id, direct(pods));
        } else {
            for (Pod pod : distinctWorkloads(pods)) {
                if (pod.hostNetwork() || pod.ports().stream().anyMatch(p -> p.hostPort() != null)) {
                    String id = hostEntrance(pod);
                    entrances.add(id);
                    // Network policies generally do not cover the host network: the router takes it in.
                    entries.put(id, pod.hostNetwork()
                            ? new Entry(Outcome.of(Outcome.Ports.ALLOWED, List.of()), PortSet.TCP_UDP, pod, State.ALLOWED)
                            : direct(List.of(pod)));
                }
            }
        }
        List<Pod> found = pods;
        found.stream().map(Pod::namespace).distinct().findFirst()
                .ifPresent(n -> gateway.details.add("Runs in " + n));
        return new Proxy(entrances, found);
    }

    private boolean entrancesReadable() {
        Coverage coverage = snapshot.coverage();
        return !coverage.restrictedNamespaces() && !coverage.missingAnywhere(Coverage.Source.SERVICES)
                && !coverage.missingAnywhere(Coverage.Source.PODS);
    }

    private boolean isNodeAddress(String address) {
        return snapshot.nodes().stream().anyMatch(n -> n.ips().contains(address));
    }

    /** Whether outside traffic gets into the pods behind a Service. */
    private Entry entry(List<Pod> pods, Service service) {
        Entry best = null;
        for (Pod pod : distinctWorkloads(backends(service).stream().filter(pods::contains).toList())) {
            for (ServicePort port : service.ports()) {
                PortSet target = targetPort(pod, port);
                if (target.isEmpty()) {
                    continue;
                }
                Outcome outcome = pod.hostNetwork() ? Outcome.of(Outcome.Ports.ALLOWED, List.of())
                        : service.localTrafficPolicy() ? evaluator.fromInternet(pod) : evaluator.fromUnidentified(pod);
                best = moreOpen(best, new Entry(outcome, target, pod, outcome.known().stateFor(target)));
            }
        }
        if (best != null) {
            return best;
        }
        // A Service without a backend of its own, as some gateway implementations create, takes it in.
        // Where the pods behind it cannot be read, what they accept is not known.
        boolean hidden = snapshot.coverage().missing(Coverage.Source.PODS, service.namespace());
        return new Entry(Outcome.of(hidden ? Outcome.Ports.UNKNOWN : Outcome.Ports.ALLOWED, List.of()),
                PortSet.TCP_UDP, null, hidden ? State.UNKNOWN : State.ALLOWED);
    }

    private Entry direct(List<Pod> pods) {
        Entry best = null;
        for (Pod pod : distinctWorkloads(pods)) {
            PortSet target = PortSet.EMPTY;
            for (ContainerPort port : pod.ports()) {
                target = target.union(PortSet.of(port.protocol(), port.port()));
            }
            if (target.isEmpty()) {
                target = PortSet.TCP_UDP;
            }
            Outcome outcome = pod.hostNetwork() ? Outcome.of(Outcome.Ports.ALLOWED, List.of())
                    : evaluator.fromUnidentified(pod);
            best = moreOpen(best, new Entry(outcome, target, pod, outcome.known().stateFor(target)));
        }
        return best != null ? best
                : new Entry(Outcome.of(Outcome.Ports.ALLOWED, List.of()), PortSet.TCP_UDP, null, State.ALLOWED);
    }

    private static Entry moreOpen(Entry a, Entry b) {
        if (a == null) {
            return b;
        }
        return States.mostOpen(List.of(a.state(), b.state())) == a.state() ? a : b;
    }

    // ---- routes ------------------------------------------------------------------------------

    private void attach(Pending pending, List<Way> feeders) {
        Item gateway = pending.item();
        Proxy proxy = pending.proxy();
        Gateway api = pending.api();
        List<Route> routes = pending.routes();
        boolean unseen = gateway.tags.contains("unseen");
        boolean reachable = !proxy.entrances().isEmpty() || !feeders.isEmpty() || unseen;
        if (!reachable) {
            gateway.tags.add("closed");
        }
        List<Prefix> prefixes = new ArrayList<>();
        for (String entrance : proxy.entrances()) {
            Entry entry = entries.get(entrance);
            prefixes.add(new Prefix(List.of(entrance, gateway.id), entry, entry.state(), null));
            edges.add(new Edge("internet", entrance));
            edges.add(new Edge(entrance, gateway.id));
        }
        if (unseen && feeders.isEmpty()) {
            Entry unknown = new Entry(Outcome.of(Outcome.Ports.UNKNOWN, List.of()), PortSet.TCP_UDP, null,
                    State.UNKNOWN);
            prefixes.add(new Prefix(List.of(gateway.id), unknown, State.UNKNOWN, null));
            edges.add(new Edge("internet", gateway.id));
        }
        for (Way feeder : feeders) {
            List<String> path = new ArrayList<>(feeder.path());
            path.add(gateway.id);
            prefixes.add(new Prefix(path, feeder.entry(), feeder.first(), feeder));
            // Drawn from what names the Service, so that the line still leads inwards.
            edges.add(new Edge(feeder.path().get(feeder.path().size() - 2), gateway.id));
            gateway.tier = Math.max(gateway.tier,
                    (int) feeder.path().stream().filter(id -> level(id) == Views.Level.GATEWAY).count());
            gateway.details.add("Behind " + name(feeder.path().getLast()) + " in " + feeder.target().namespace());
        }
        // The gateway's own pods are reached from outside as well. Behind another gateway they are
        // already at the end of the way that feeds it.
        for (String entrance : proxy.entrances()) {
            Entry entry = entries.get(entrance);
            for (Pod pod : proxy.pods()) {
                PortSet target = entry.relevant();
                Outcome outcome = entry.into() != null && entry.into().workloadId().equals(pod.workloadId())
                        && !pod.hostNetwork() ? entry.outcome() : evaluator.fromUnidentified(pod);
                ways.add(new Way(List.of(entrance, gateway.id), pod, null,
                        outcome.known().stateFor(target), outcome, target, true, null));
            }
        }

        for (Route route : routes.stream().distinct().toList()) {
            String id = "gw:route:" + route.kind() + ":" + route.namespace() + "/" + route.name();
            Item item = add(id, Views.Level.ROUTE, route.kind(), route.name(), route.namespace());
            item.tier = gateway.tier;
            item.hosts.addAll(route.hosts());
            item.details.addAll(route.paths());
            gateway.hosts.addAll(route.hosts());
            boolean accepted = api == null || route.parents().stream()
                    .filter(p -> Objects.equals(p.namespace(), api.namespace()) && p.name().equals(api.name()))
                    .allMatch(Route.Parent::accepted);
            if (!accepted) {
                item.tags.add("not-accepted");
            }
            if (!accepted || !reachable) {
                item.tags.add("closed");
            }
            edges.add(new Edge(gateway.id, id));
            boolean open = accepted && reachable;
            List<Prefix> through = byHost(prefixes, route.hosts());
            for (Route.Backend backend : route.backends()) {
                backend(proxy, id, backend,
                        open ? through : List.of(new Prefix(List.of(gateway.id), null, State.BLOCKED, null)), open);
            }
        }
    }

    /**
     * A gateway behind another one picks its route by the host name asked for, so only the ways whose
     * own route admits that name lead on to it. When none of them names it, all are kept: a way is
     * not dropped on a guess.
     */
    private List<Prefix> byHost(List<Prefix> prefixes, List<String> hosts) {
        List<Prefix> meeting = prefixes.stream().filter(prefix -> prefix.via() == null || meet(prefix.via().path()
                        .stream().map(items::get).filter(i -> i.level == Views.Level.ROUTE)
                        .reduce((a, b) -> b).map(i -> i.hosts).orElse(Set.of()), hosts))
                .toList();
        return meeting.isEmpty() ? prefixes : meeting;
    }

    private static boolean meet(Collection<String> outer, Collection<String> inner) {
        return outer.isEmpty() || inner.isEmpty()
                || outer.stream().anyMatch(o -> inner.stream().anyMatch(i -> covers(o, i) || covers(i, o)));
    }

    private static boolean covers(String pattern, String host) {
        return pattern.equalsIgnoreCase(host)
                || pattern.startsWith("*.") && host.toLowerCase(Locale.ROOT)
                .endsWith(pattern.substring(1).toLowerCase(Locale.ROOT));
    }

    private void backend(Proxy proxy, String routeId, Route.Backend backend, List<Prefix> prefixes,
                         boolean open) {
        String serviceId = "gw:svc:" + backend.namespace() + "/" + backend.service();
        Service service = service(backend.namespace(), backend.service());
        if (service == null) {
            if (snapshot.coverage().missing(Coverage.Source.SERVICES, backend.namespace())
                    || !snapshot.namespaces().containsKey(backend.namespace())) {
                add(serviceId, Views.Level.SERVICE, "Service", backend.service(), backend.namespace())
                        .tags.add("unreadable");
                edges.add(new Edge(routeId, serviceId));
            } else {
                items.get(routeId).details.add("Service " + backend.service() + " does not exist");
            }
            return;
        }
        serviceNode(service, open);
        edges.add(new Edge(routeId, serviceId));
        List<ServicePort> ports = service.ports().stream()
                .filter(p -> backend.port() == null || backend.port().equals(String.valueOf(p.port()))
                        || backend.port().equals(p.name()) || backend.port().equals(p.targetPort()))
                .toList();
        List<Pod> senders = distinctWorkloads(proxy.pods().stream().filter(p -> !p.hostNetwork()).toList());
        for (Pod pod : backends(service)) {
            for (ServicePort port : ports) {
                PortSet target = targetPort(pod, port);
                if (target.isEmpty()) {
                    continue;
                }
                Outcome outcome = null;
                for (Pod sender : senders) {
                    Outcome candidate = evaluator.between(sender, pod);
                    if (outcome == null || States.mostOpen(List.of(outcome.known().stateFor(target),
                            candidate.known().stateFor(target))) != outcome.known().stateFor(target)) {
                        outcome = candidate;
                    }
                }
                if (outcome == null) {
                    outcome = evaluator.fromUnidentified(pod);
                }
                for (Prefix prefix : prefixes) {
                    List<String> path = new ArrayList<>(prefix.path());
                    path.add(routeId);
                    path.add(serviceId);
                    ways.add(new Way(List.copyOf(path), pod, open ? prefix.entry() : null,
                            open ? prefix.first() : State.BLOCKED, outcome, target, open,
                            open ? prefix.via() : null));
                }
            }
        }
    }

    // ---- Services and node ports exposed on their own -------------------------------------------

    private void buildServices() {
        for (Service service : snapshot.services()) {
            if (!service.exposedOutsideCluster() || taken.contains(service.namespace() + "/" + service.name())) {
                continue;
            }
            String id = entrance(service);
            String serviceId = "gw:svc:" + service.namespace() + "/" + service.name();
            serviceNode(service, true);
            edges.add(new Edge("internet", id));
            edges.add(new Edge(id, serviceId));
            for (Pod pod : backends(service)) {
                for (ServicePort port : service.ports()) {
                    PortSet target = targetPort(pod, port);
                    if (target.isEmpty()) {
                        continue;
                    }
                    Outcome outcome = service.localTrafficPolicy()
                            ? evaluator.fromInternet(pod) : evaluator.fromUnidentified(pod);
                    ways.add(new Way(List.of(id, serviceId), pod, null, outcome.known().stateFor(target), outcome,
                            target, true, null));
                }
            }
        }
    }

    private void buildHostPorts() {
        for (Pod pod : snapshot.pods()) {
            if (pod.hostNetwork() || pod.labels().containsKey("svccontroller.k3s.cattle.io/svcname")) {
                // k3s's own load balancer pods only stand in for Services that are shown already.
                continue;
            }
            for (ContainerPort port : pod.ports()) {
                if (port.hostPort() == null) {
                    continue;
                }
                String id = "gw:in:host:" + pod.workloadId();
                if (entries.containsKey(id)) {
                    continue;
                }
                hostEntrance(pod);
                edges.add(new Edge("internet", id));
                PortSet target = PortSet.of(port.protocol(), port.port());
                Outcome outcome = evaluator.fromUnidentified(pod);
                ways.add(new Way(List.of(id), pod, null, outcome.known().stateFor(target), outcome, target, true,
                        null));
            }
        }
    }

    // ---- nodes -------------------------------------------------------------------------------

    private Item add(String id, Views.Level level, String kind, String name, String namespace) {
        return items.computeIfAbsent(id, k -> new Item(id, level, kind, name, namespace));
    }

    private String entrance(Service service) {
        String id = "gw:in:" + service.namespace() + "/" + service.name();
        String kind = service.type().equals("LoadBalancer") || service.type().equals("NodePort")
                ? service.type() : "External IP";
        Item item = add(id, Views.Level.ENTRANCE, kind, service.name(), service.namespace());
        item.addresses.addAll(service.externalAddresses());
        for (ServicePort port : service.ports()) {
            item.details.add(port.protocol() + " " + port.port() + " to " + port.targetPort()
                    + (port.nodePort() == null ? "" : ", node port " + port.nodePort()));
        }
        tagPrivate(item);
        return id;
    }

    private String hostEntrance(Pod pod) {
        String id = "gw:in:host:" + pod.workloadId();
        Item item = add(id, Views.Level.ENTRANCE, pod.hostNetwork() ? "Host network" : "Host port",
                pod.workloadName(), pod.namespace());
        pod.ports().stream().filter(p -> pod.hostNetwork() || p.hostPort() != null).forEach(p -> item.details.add(
                p.protocol() + " " + (p.hostPort() == null ? p.port() : p.hostPort()) + " on the node"));
        tagPrivate(item);
        return id;
    }

    private void serviceNode(Service service, boolean open) {
        Item item = add("gw:svc:" + service.namespace() + "/" + service.name(), Views.Level.SERVICE, "Service",
                service.name(), service.namespace());
        for (ServicePort port : service.ports()) {
            item.details.add(port.protocol() + " " + port.port() + " to " + port.targetPort());
        }
        if (open) {
            item.tags.remove("closed");
            item.tags.add("open");
        } else if (!item.tags.contains("open")) {
            item.tags.add("closed");
        }
    }

    /** Marks what can only be reached from a private network, as far as its addresses say. */
    private void tagPrivate(Item item) {
        List<String> addresses = item.addresses.isEmpty()
                ? snapshot.nodes().stream().flatMap((Node n) -> n.ips().stream()).toList()
                : List.copyOf(item.addresses);
        // A node port or host port is published on the nodes' addresses.
        if (item.level == Views.Level.GATEWAY && item.addresses.isEmpty()) {
            return;
        }
        if (!addresses.isEmpty() && addresses.stream().allMatch(this::isPrivate)) {
            item.tags.add("private");
        }
    }

    private boolean isPrivate(String address) {
        IpRange range = IpRange.parse(address);
        return range != null && internal.stream().anyMatch(i -> i.contains(range));
    }

    private static String label(Item item) {
        return switch (item.level) {
            case ENTRANCE -> item.kind.equals("External load balancer") ? item.kind + " " + item.name
                    : item.kind + " " + (item.addresses.isEmpty() ? item.name : item.addresses.iterator().next());
            case GATEWAY -> item.kind.equals("Gateway") ? "Gateway " + item.name : item.name;
            case ROUTE -> item.kind + " " + item.name;
            case SERVICE -> "Service " + item.name;
        };
    }

    // ---- helpers ------------------------------------------------------------------------------

    private Service service(String namespace, String name) {
        return snapshot.services().stream()
                .filter(s -> s.namespace().equals(namespace) && s.name().equals(name))
                .findFirst().orElse(null);
    }

    /** The pods behind a service: by selector, or by its endpoints when it has none. */
    List<Pod> backends(Service service) {
        List<Pod> candidates = workloads.getOrDefault(service.namespace(), Map.of()).values().stream()
                .flatMap(Collection::stream).toList();
        if (!service.selector().isEmpty()) {
            return candidates.stream()
                    .filter(p -> p.labels().entrySet().containsAll(service.selector().entrySet())).toList();
        }
        Set<String> targets = snapshot.endpoints().stream()
                .filter(e -> e.namespace().equals(service.namespace()) && e.service().equals(service.name()))
                .map(e -> e.targetPod()).filter(Objects::nonNull).collect(Collectors.toSet());
        return candidates.stream().filter(p -> targets.contains(p.name())).toList();
    }

    /** One pod for each workload stands for the others. */
    private static List<Pod> distinctWorkloads(List<Pod> pods) {
        Map<String, Pod> first = new LinkedHashMap<>();
        pods.forEach(p -> first.putIfAbsent(p.workloadId(), p));
        return List.copyOf(first.values());
    }

    private static PortSet targetPort(Pod pod, ServicePort port) {
        if (port.targetPort().matches("\\d+")) {
            return PortSet.of(port.protocol(), Integer.parseInt(port.targetPort()));
        }
        PortSet result = PortSet.EMPTY;
        for (ContainerPort container : pod.ports()) {
            if (port.targetPort().equals(container.name()) && container.protocol() == port.protocol()) {
                result = result.union(PortSet.of(container.protocol(), container.port()));
            }
        }
        return result;
    }
}
