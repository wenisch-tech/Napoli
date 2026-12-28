package tech.wenisch.napoli.graph;

import tech.wenisch.napoli.model.ClusterSnapshot;
import tech.wenisch.napoli.model.Coverage;
import tech.wenisch.napoli.model.Pod;
import tech.wenisch.napoli.model.PolicyKind;
import tech.wenisch.napoli.model.PolicyObject;
import tech.wenisch.napoli.model.Route;
import tech.wenisch.napoli.model.Service;
import tech.wenisch.napoli.policy.Direction;
import tech.wenisch.napoli.policy.Outcome;
import tech.wenisch.napoli.policy.PolicyEvaluator;
import tech.wenisch.napoli.policy.PortSet;
import tech.wenisch.napoli.policy.Reason;
import tech.wenisch.napoli.policy.RuleRef;
import tech.wenisch.napoli.policy.State;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/** Turns one snapshot and the evaluator's verdicts into the views the map draws. */
public class ClusterGraph {

    /** How many ways in a single item's view lists. */
    private static final int MAX_WAYS = 60;

    /** Beyond this many pairs, cross-namespace links are left to the namespace and focus views. */
    private static final long MAX_PAIRS = 400_000;

    private final PolicyEvaluator evaluator;
    private final ClusterSnapshot snapshot;
    /** Workload id to its pods, grouped by namespace. */
    private final Map<String, Map<String, List<Pod>>> workloads = new TreeMap<>();
    private final Ways ways;
    private Views.Overview overview;

    public ClusterGraph(ClusterSnapshot snapshot, List<String> internalCidrs) {
        this.snapshot = snapshot;
        this.evaluator = new PolicyEvaluator(snapshot, internalCidrs);
        snapshot.namespaces().keySet().forEach(n -> workloads.put(n, new TreeMap<>()));
        for (Pod pod : snapshot.pods()) {
            workloads.get(pod.namespace()).computeIfAbsent(pod.workloadId(), id -> new ArrayList<>()).add(pod);
        }
        this.ways = new Ways(snapshot, evaluator, workloads, internalCidrs);
    }

    // ---- overview -------------------------------------------------------------------------

    public synchronized Views.Overview overview() {
        if (overview != null) {
            return overview;
        }
        List<Views.NamespaceSummary> summaries = new ArrayList<>();
        List<Views.Link> links = wayLinks();

        workloads.forEach((namespace, members) -> {
            List<Pod> pods = members.values().stream().flatMap(List::stream).toList();
            List<Outcome> out = pods.stream().map(evaluator::toInternet).toList();
            State internetOut = pods.isEmpty() ? State.BLOCKED
                    : States.combine(out.stream().map(Outcome::state).toList());
            if (!pods.isEmpty() && internetOut != State.BLOCKED) {
                links.add(new Views.Link("ns:" + namespace, "internet", internetOut,
                        describe(out.stream().map(o -> o.known().open()).toList())));
            }
            summaries.add(new Views.NamespaceSummary(namespace,
                    members.values().stream()
                            .map(p -> new Views.WorkloadName("w:" + p.getFirst().workloadId(),
                                    p.getFirst().workloadKind(), p.getFirst().workloadName(),
                                    p.stream().map(Pod::name).toList()))
                            .toList(),
                    pods.size(), walls(members.values(), Direction.INGRESS), walls(members.values(), Direction.EGRESS),
                    internetOut, internetIn(namespace, waysInto(pods)), isSystem(namespace),
                    !snapshot.coverage().unreadableFor(namespace).isEmpty(), services(namespace)));
        });

        List<String> warnings = new ArrayList<>(snapshot.warnings());
        missingSources(warnings);
        crossNamespaceLinks(links, warnings);

        overview = new Views.Overview(
                new Views.ClusterInfo(snapshot.cni().label(), snapshot.cni().enforcement().name(), snapshot.takenAt(),
                        warnings, snapshot.coverage().restrictedNamespaces()),
                summaries,
                ways.views(),
                links);
        return overview;
    }

    /**
     * The lines along the ways in. Up to the gateway a line says what the first hop permits, further
     * on what the whole path does. Where nothing gets through, no line is drawn.
     */
    private List<Views.Link> wayLinks() {
        Map<Ways.Edge, List<State>> states = new LinkedHashMap<>();
        Map<Ways.Edge, List<PortSet>> ports = new LinkedHashMap<>();
        ways.edges().forEach(e -> states.put(e, new ArrayList<>()));
        for (Ways.Way way : ways.all()) {
            if (!way.open()) {
                continue;
            }
            List<String> nodes = nodes(way);
            if (ways.level(way.path().getLast()) != Views.Level.GATEWAY) {
                nodes.add("ns:" + way.target().namespace());
            }
            for (int i = 1; i < nodes.size(); i++) {
                String from = nodes.get(i - 1);
                String to = nodes.get(i);
                boolean first = from.equals("internet") || ways.level(to) == Views.Level.GATEWAY && !ways.inner(to);
                State state = first && way.entry() != null ? way.first() : way.state();
                PortSet relevant = first && way.entry() != null ? way.entry().relevant() : way.relevant();
                // Into a gateway behind another one the line comes from what names its Service, and says
                // whether traffic gets as far as its pods.
                if (ways.inner(to) && ways.level(from) == Views.Level.SERVICE) {
                    from = nodes.get(i - 2);
                    Ways.Way feeder = way;
                    while (feeder.via() != null && !feeder.path().contains(to)) {
                        feeder = feeder.via();
                    }
                    if (feeder.via() != null) {
                        state = feeder.via().state();
                        relevant = feeder.via().relevant();
                    }
                }
                Ways.Edge edge = new Ways.Edge(from, to);
                states.computeIfAbsent(edge, e -> new ArrayList<>()).add(state);
                ports.computeIfAbsent(edge, e -> new ArrayList<>()).add(relevant);
            }
        }
        List<Views.Link> links = new ArrayList<>();
        states.forEach((edge, seen) -> {
            boolean intoNamespace = edge.to().startsWith("ns:");
            State state;
            if (seen.isEmpty()) {
                // Nothing runs behind it, or the route has no way in: the line only says what belongs to what.
                state = State.ALLOWED;
            } else {
                state = intoNamespace ? States.combine(seen) : States.mostOpen(seen);
            }
            if (state != State.BLOCKED) {
                links.add(new Views.Link(edge.from(), edge.to(), state,
                        describe(ports.getOrDefault(edge, List.of()))));
            }
        });
        return links;
    }

    /** A way's path, starting outside when it has a way in. */
    private static List<String> nodes(Ways.Way way) {
        List<String> nodes = new ArrayList<>();
        if (way.open()) {
            nodes.add("internet");
        }
        nodes.addAll(way.path());
        return nodes;
    }

    private List<Ways.Way> waysInto(Collection<Pod> pods) {
        Set<Pod> wanted = Set.copyOf(pods);
        return ways.all().stream().filter(w -> w.open() && wanted.contains(w.target())).toList();
    }

    /**
     * Whether outside traffic gets in. Null when nothing exposes it, which is only said when
     * everything that could have exposed it was read.
     */
    private State internetIn(String namespace, List<Ways.Way> into) {
        State found = into.isEmpty() ? null : States.mostOpen(into.stream().map(Ways.Way::state).toList());
        boolean unsure = Stream.of(Coverage.Source.PODS, Coverage.Source.SERVICES, Coverage.Source.INGRESSES,
                        Coverage.Source.ROUTES, Coverage.Source.GATEWAY_ROUTES)
                .anyMatch(source -> snapshot.coverage().missing(source, namespace));
        return unsure && (found == null || found == State.BLOCKED) ? State.UNKNOWN : found;
    }

    /** Every way in from outside, by name, for those who cannot look at the picture. */
    public List<String> describeWays(int limit) {
        return ways.all().stream()
                .filter(w -> w.open() && ways.level(w.path().getLast()) != Views.Level.GATEWAY)
                .collect(Collectors.groupingBy(
                        w -> "Outside, " + through(w.path()) + ", " + w.target().workloadId(),
                        TreeMap::new, Collectors.mapping(Ways.Way::state, Collectors.toList())))
                .entrySet().stream().limit(limit)
                .map(e -> e.getKey() + ": " + States.mostOpen(e.getValue()))
                .toList();
    }

    private void missingSources(List<String> warnings) {
        String missing = Stream.of(Coverage.Source.values())
                .filter(snapshot.coverage()::missingAnywhere)
                .map(Coverage.Source::label)
                .collect(Collectors.joining(", "));
        if (!missing.isEmpty()) {
            warnings.add("Napoli may not read everything that leads in from outside (" + missing
                    + "), so ways in can be missing. What cannot be told is shown as unknown.");
        }
    }

    private List<Views.ServiceName> services(String namespace) {
        return snapshot.services().stream()
                .filter(s -> s.namespace().equals(namespace))
                .map(s -> new Views.ServiceName("gw:svc:" + namespace + "/" + s.name(), s.name(),
                        ways.backends(s).stream().map(p -> "w:" + p.workloadId()).distinct().toList()))
                .toList();
    }

    /**
     * A namespace whose workloads accept anyone would have a line from every other namespace, so
     * lines are drawn only into restricted workloads: the doors someone deliberately opened.
     */
    private void crossNamespaceLinks(List<Views.Link> links, List<String> warnings) {
        Map<String, List<Pod>> representatives = new TreeMap<>();
        workloads.forEach((namespace, members) -> representatives.put(namespace,
                members.values().stream().map(List::getFirst).toList()));
        Map<String, List<Pod>> restricted = new TreeMap<>();
        representatives.forEach((namespace, pods) -> {
            List<Pod> closed = pods.stream().filter(p -> evaluator.restricted(p, Direction.INGRESS)).toList();
            if (!closed.isEmpty()) {
                restricted.put(namespace, closed);
            }
        });
        long total = representatives.values().stream().mapToLong(List::size).sum();
        long targets = restricted.values().stream().mapToLong(List::size).sum();
        if (total * targets > MAX_PAIRS) {
            warnings.add("This cluster is too large to draw every door between namespaces. "
                    + "Open a namespace to see its connections.");
            return;
        }
        restricted.forEach((to, targetsInNamespace) -> representatives.forEach((from, sources) -> {
            if (from.equals(to)) {
                return;
            }
            List<State> states = new ArrayList<>();
            List<PortSet> ports = new ArrayList<>();
            for (Pod target : targetsInNamespace) {
                for (Pod source : sources) {
                    Outcome outcome = evaluator.between(source, target);
                    states.add(outcome.state());
                    ports.add(outcome.known().open());
                }
            }
            State state = States.mostOpen(states);
            if (state != State.BLOCKED) {
                links.add(new Views.Link("ns:" + from, "ns:" + to, state, describe(ports)));
            }
        }));
    }

    private Views.Walls walls(Collection<List<Pod>> members, Direction direction) {
        long closed = members.stream().filter(p -> evaluator.restricted(p.getFirst(), direction)).count();
        if (closed == 0) {
            return Views.Walls.NONE;
        }
        return closed == members.size() ? Views.Walls.ALL : Views.Walls.SOME;
    }

    private static boolean isSystem(String namespace) {
        return namespace.startsWith("kube-") || namespace.equals("openshift") || namespace.startsWith("openshift-")
                || namespace.startsWith("calico-") || namespace.startsWith("cilium-")
                || namespace.equals("tigera-operator") || namespace.equals("local-path-storage");
    }

    // ---- namespace ------------------------------------------------------------------------

    public Views.NamespaceDetail namespace(String name) {
        Map<String, List<Pod>> members = workloads.get(name);
        if (members == null) {
            throw new NoSuchElementException("There is no namespace " + name + ".");
        }
        List<Views.Workload> list = new ArrayList<>();
        List<Views.Link> links = new ArrayList<>();
        members.forEach((id, pods) -> {
            Pod first = pods.getFirst();
            State in = internetIn(name, waysInto(pods));
            list.add(new Views.Workload("w:" + id, first.workloadKind(), first.workloadName(),
                    pods.stream().map(p -> new Views.PodInfo(p.name(), p.ready(), p.ips())).toList(),
                    first.ports().stream().map(p -> p.protocol() + " " + p.port()
                            + (p.name() == null ? "" : " (" + p.name() + ")")).toList(),
                    evaluator.restricted(first, Direction.INGRESS), evaluator.restricted(first, Direction.EGRESS),
                    States.combine(pods.stream().map(p -> evaluator.toInternet(p).state()).toList()),
                    in,
                    refs(evaluator.policiesFor(first))));
        });
        members.forEach((fromId, from) -> members.forEach((toId, to) -> {
            if (!fromId.equals(toId)) {
                Summary summary = between(from, to);
                if (summary.state() != State.BLOCKED) {
                    links.add(new Views.Link("w:" + fromId, "w:" + toId, summary.state(), summary.ports()));
                }
            }
        }));
        List<Views.ServiceInfo> services = snapshot.services().stream()
                .filter(s -> s.namespace().equals(name))
                .map(s -> new Views.ServiceInfo(s.name(), s.type(),
                        s.ports().stream().map(p -> p.protocol() + " " + p.port() + " to " + p.targetPort()).toList(),
                        ways.backends(s).stream().map(p -> "w:" + p.workloadId()).distinct().toList()))
                .toList();
        List<Views.PolicyRef> policies = snapshot.policies().stream()
                .filter(p -> p.namespace().equals(name))
                .filter(p -> p.kind() != PolicyKind.CALICO_NETWORK_SET)
                .map(p -> new Views.PolicyRef(p.kind().name(), p.namespace(), p.name(), p.kind().label()))
                .toList();
        return new Views.NamespaceDetail(name, list, services, links, external(name, members), policies);
    }

    /** Who outside the namespace can reach each of its workloads, and what each of them can reach. */
    private List<Views.Link> external(String name, Map<String, List<Pod>> members) {
        List<Views.Link> links = new ArrayList<>();
        members.forEach((id, pods) -> {
            String workload = "w:" + id;
            byHead(waysInto(pods)).forEach((head, into) -> add(links, head, workload, exposure(into)));
            add(links, workload, "internet", summarise(pods.stream().map(evaluator::toInternet).toList()));
            workloads.forEach((other, theirs) -> {
                if (!other.equals(name) && !theirs.isEmpty()) {
                    List<Pod> representatives = theirs.values().stream().map(List::getFirst).toList();
                    add(links, "ns:" + other, workload, between(representatives, pods));
                    add(links, workload, "ns:" + other, between(pods, representatives));
                }
            });
        });
        return links;
    }

    private static void add(List<Views.Link> links, String from, String to, Summary summary) {
        if (summary.state() != State.BLOCKED) {
            links.add(new Views.Link(from, to, summary.state(), summary.ports()));
        }
    }

    // ---- focus ----------------------------------------------------------------------------

    private record Summary(State state, State visible, String ports) {
    }

    private Summary summarise(List<Outcome> outcomes) {
        State state = States.combine(outcomes.stream().map(Outcome::state).toList());
        State visible = States.combine(outcomes.stream().map(o -> o.visible().state()).toList());
        return new Summary(state, visible, describe(outcomes.stream().map(o -> o.known().open()).toList()));
    }

    private Summary between(List<Pod> from, List<Pod> to) {
        List<Outcome> outcomes = new ArrayList<>();
        from.forEach(f -> to.forEach(t -> outcomes.add(evaluator.between(f, t))));
        return summarise(outcomes);
    }

    private Summary exposure(List<Ways.Way> into) {
        State state = States.mostOpen(into.stream().map(Ways.Way::state).toList());
        State visible = States.mostOpen(into.stream()
                .map(w -> w.outcome().visible().stateFor(w.relevant())).toList());
        return new Summary(state, visible == State.ALLOWED && state != State.ALLOWED ? state : visible,
                describe(into.stream().map(Ways.Way::relevant).toList()));
    }

    /** Ways grouped by the gateway they pass, or by where they start. */
    private Map<String, List<Ways.Way>> byHead(List<Ways.Way> into) {
        return into.stream().collect(Collectors.groupingBy(ways::head, LinkedHashMap::new, Collectors.toList()));
    }

    /** The distinct paths, each with what policy makes of it, ending at the item. */
    private List<Views.Way> paths(List<Ways.Way> into, String end) {
        Map<List<String>, List<State>> found = new LinkedHashMap<>();
        for (Ways.Way way : into) {
            List<String> nodes = nodes(way);
            if (!nodes.getLast().equals(end)) {
                nodes.add(end);
            }
            found.computeIfAbsent(nodes, n -> new ArrayList<>()).add(way.state());
        }
        return found.entrySet().stream().limit(MAX_WAYS)
                .map(e -> new Views.Way(e.getKey(), States.mostOpen(e.getValue())))
                .toList();
    }

    private static String describe(List<PortSet> ports) {
        PortSet union = ports.stream().reduce(PortSet.EMPTY, PortSet::union);
        return union.isEmpty() ? "" : union.describe();
    }

    private static Views.Neighbour neighbour(String id, String type, String name, String namespace, Summary summary) {
        return new Views.Neighbour(id, type, name, namespace, summary.state(),
                summary.visible() == summary.state() ? null : summary.visible(),
                summary.state() == State.BLOCKED ? "" : summary.ports());
    }

    private List<Pod> podsOf(String id) {
        if (id.startsWith("ns:")) {
            Map<String, List<Pod>> members = workloads.get(id.substring(3));
            if (members != null) {
                return members.values().stream().flatMap(List::stream).toList();
            }
        } else if (id.startsWith("w:")) {
            String key = id.substring(2);
            int slash = key.indexOf('/');
            List<Pod> pods = slash < 0 ? null
                    : workloads.getOrDefault(key.substring(0, slash), Map.of()).get(key);
            if (pods != null) {
                return pods;
            }
        }
        throw new NoSuchElementException("That item is no longer in the cluster.");
    }

    public Views.Focus focus(String id) {
        if (id.equals("internet")) {
            return internetFocus();
        }
        if (id.startsWith("gw:")) {
            return wayFocus(id);
        }
        List<Pod> pods = podsOf(id);
        boolean whole = id.startsWith("ns:");
        String namespace = whole ? id.substring(3) : pods.getFirst().namespace();
        String name = whole ? namespace : pods.getFirst().workloadName();

        List<Views.Neighbour> inbound = new ArrayList<>();
        List<Views.Neighbour> outbound = new ArrayList<>();
        List<Ways.Way> into = waysInto(pods);
        if (!pods.isEmpty()) {
            byHead(into).forEach((head, through) -> inbound.add(
                    neighbour(head, "gateway", ways.name(head), "", exposure(through))));
            outbound.add(neighbour("internet", "internet", "Outside", "",
                    summarise(pods.stream().map(evaluator::toInternet).toList())));

            workloads.forEach((otherNamespace, members) -> {
                if (whole) {
                    if (otherNamespace.equals(namespace) || members.isEmpty()) {
                        return;
                    }
                    List<Pod> others = members.values().stream().map(List::getFirst).toList();
                    List<Pod> own = workloads.get(namespace).values().stream().map(List::getFirst).toList();
                    inbound.add(neighbour("ns:" + otherNamespace, "namespace", otherNamespace, otherNamespace,
                            between(others, own)));
                    outbound.add(neighbour("ns:" + otherNamespace, "namespace", otherNamespace, otherNamespace,
                            between(own, others)));
                    return;
                }
                members.forEach((otherId, others) -> {
                    if (("w:" + otherId).equals(id)) {
                        return;
                    }
                    String otherName = others.getFirst().workloadName();
                    inbound.add(neighbour("w:" + otherId, "workload", otherName, otherNamespace,
                            between(others, pods)));
                    outbound.add(neighbour("w:" + otherId, "workload", otherName, otherNamespace,
                            between(pods, others)));
                });
            });
        }
        List<RuleRef> policies = whole
                ? pods.stream().flatMap(p -> evaluator.policiesFor(p).stream()).distinct().toList()
                : evaluator.policiesFor(pods.getFirst());
        return new Views.Focus(id, whole ? "namespace" : "workload", name, namespace, sorted(inbound),
                sorted(outbound), refs(policies), paths(into, id));
    }

    private Views.Focus internetFocus() {
        List<Views.Neighbour> inbound = new ArrayList<>();
        List<Views.Neighbour> outbound = new ArrayList<>();
        workloads.forEach((namespace, members) -> members.forEach((id, pods) -> inbound.add(neighbour("w:" + id,
                "workload", pods.getFirst().workloadName(), namespace,
                summarise(pods.stream().map(evaluator::toInternet).toList())))));
        List<Ways.Way> open = ways.all().stream().filter(Ways.Way::open).toList();
        ways.edges().stream().filter(e -> e.from().equals("internet")).map(Ways.Edge::to).distinct().forEach(first -> {
            List<State> states = open.stream().filter(w -> w.path().getFirst().equals(first))
                    .map(w -> w.entry() == null ? w.state() : w.first()).toList();
            State state = states.isEmpty() ? State.ALLOWED : States.mostOpen(states);
            outbound.add(neighbour(first, "gateway", ways.name(first), "", new Summary(state, state, "")));
        });
        return new Views.Focus("internet", "internet", "Outside", "", sorted(inbound), sorted(outbound), List.of(),
                List.of());
    }

    /** An entrance, gateway, route or Service: what leads to it from outside and what lies behind it. */
    private Views.Focus wayFocus(String id) {
        if (!ways.has(id)) {
            throw new NoSuchElementException("That is no longer in the cluster.");
        }
        List<Ways.Way> through = ways.all().stream().filter(w -> w.path().contains(id)).toList();
        List<Ways.Way> open = through.stream().filter(Ways.Way::open).toList();
        List<Views.Neighbour> inbound = new ArrayList<>();
        if (!open.isEmpty()) {
            State state = States.mostOpen(open.stream()
                    .map(w -> w.entry() == null ? w.state() : w.first()).toList());
            inbound.add(new Views.Neighbour("internet", "internet", "Outside", "", state, null, ""));
        }
        List<Views.Neighbour> outbound = new ArrayList<>();
        through.stream()
                .collect(Collectors.groupingBy(w -> w.target().workloadId(), TreeMap::new, Collectors.toList()))
                .forEach((workload, reached) -> outbound.add(neighbour("w:" + workload, "workload",
                        reached.getFirst().target().workloadName(), reached.getFirst().target().namespace(),
                        exposure(reached))));
        List<Views.Way> paths = new ArrayList<>();
        through.stream()
                .collect(Collectors.groupingBy(w -> "w:" + w.target().workloadId(), TreeMap::new, Collectors.toList()))
                .forEach((end, reached) -> paths.addAll(paths(reached, end)));
        return new Views.Focus(id, "gateway", ways.name(id), "", inbound, sorted(outbound), List.of(),
                paths.stream().limit(MAX_WAYS).toList());
    }

    private static List<Views.Neighbour> sorted(List<Views.Neighbour> neighbours) {
        neighbours.sort(Comparator.comparing(Views.Neighbour::state)
                .thenComparing(Views.Neighbour::namespace)
                .thenComparing(Views.Neighbour::name));
        return neighbours;
    }

    private static List<Views.PolicyRef> refs(List<RuleRef> refs) {
        return refs.stream()
                .map(r -> new Views.PolicyRef(r.kind().name(), r.namespace(), r.name(), r.kind().label()))
                .distinct().toList();
    }

    // ---- explanation ----------------------------------------------------------------------

    /** @param way the path this stands for, when it comes from outside */
    private record Sample(Outcome outcome, PortSet relevant, Pod from, Pod to, State state, Ways.Way way) {
        Sample(Outcome outcome, PortSet relevant, Pod from, Pod to) {
            this(outcome, relevant, from, to, outcome.known().stateFor(relevant), null);
        }
    }

    /** A way from outside, explained at the hop that decides it. */
    private static Sample sample(Ways.Way way) {
        // Stopped on the way to the gateway it goes on from: that is the hop to show.
        if (way.via() != null && way.via().state() == way.state() && way.state() != State.ALLOWED) {
            Sample before = sample(way.via());
            return new Sample(before.outcome(), before.relevant(), before.from(), before.to(), way.state(), way);
        }
        Ways.Entry entry = way.entry();
        if (entry != null && entry.into() != null && way.first() == way.state() && way.state() != State.ALLOWED) {
            return new Sample(entry.outcome(), entry.relevant(), null, entry.into(), way.state(), way);
        }
        return new Sample(way.outcome(), way.relevant(), null, way.target(), way.state(), way);
    }

    private String through(List<String> path) {
        return path.stream().map(ways::name).collect(Collectors.joining(", then "));
    }

    /**
     * Explains one connection. Where an end has several pods or a namespace is named, the most open
     * pair stands for it, and the notes say how the others differ.
     */
    public Views.Explanation explain(String from, String to) {
        List<Sample> samples = new ArrayList<>();
        List<String> notes = new ArrayList<>();
        State forced = null;
        boolean outside = from.equals("internet") || from.startsWith("gw:");
        if (outside && to.startsWith("gw:")) {
            // As on the lines: up to the gateway the first hop counts, further on the whole path does.
            boolean early = ways.level(to) == Views.Level.ENTRANCE
                    || ways.level(to) == Views.Level.GATEWAY && !ways.inner(to);
            ways.all().stream()
                    .filter(w -> w.open() && w.path().contains(to) && (from.equals("internet") || w.path().contains(from)))
                    .forEach(w -> samples.add(early && w.entry() != null && w.entry().into() != null
                            ? new Sample(w.entry().outcome(), w.entry().relevant(), null, w.entry().into(),
                            w.first(), w)
                            : sample(ways.inner(to) && w.via() != null ? w.via() : w)));
            if (samples.isEmpty()) {
                boolean open = ways.edges().contains(new Ways.Edge("internet", to));
                forced = ways.tagged(to, "unseen") ? State.UNKNOWN : open ? State.ALLOWED : State.BLOCKED;
                notes.add(forced == State.BLOCKED ? "Nothing exposes this to the outside of the cluster."
                        : "Nothing runs behind it that Napoli can see.");
            }
        } else if (outside) {
            List<Pod> targets = podsOf(to);
            waysInto(targets).stream().filter(w -> from.equals("internet") || w.path().contains(from))
                    .forEach(w -> samples.add(sample(w)));
            if (samples.isEmpty()) {
                boolean unsure = !targets.isEmpty()
                        && internetIn(targets.getFirst().namespace(), List.of()) == State.UNKNOWN;
                forced = unsure ? State.UNKNOWN : null;
                notes.add(unsure ? "Napoli could not read everything that could publish this, so it cannot tell."
                        : "No Ingress, Route, Gateway or external service leads here, so nothing outside the "
                        + "cluster has a way in. The result shows what policy would permit if one did.");
                targets.forEach(t -> samples.add(
                        new Sample(evaluator.fromInternet(t), PortSet.TCP_UDP, null, t)));
            }
        } else if (to.equals("internet")) {
            podsOf(from).forEach(p -> samples.add(new Sample(evaluator.toInternet(p), PortSet.TCP_UDP, p, null)));
        } else {
            List<Pod> sources = podsOf(from);
            List<Pod> targets = podsOf(to);
            sources.forEach(s -> targets.forEach(t -> samples.add(
                    new Sample(evaluator.between(s, t), PortSet.TCP_UDP, s, t))));
        }

        if (samples.isEmpty()) {
            State state = forced != null ? forced : from.equals("internet") ? State.ALLOWED : State.BLOCKED;
            return new Views.Explanation(from, to, state, null, "", "", "", "", null, null, notes, List.of());
        }
        State open = States.mostOpen(samples.stream().map(Sample::state).toList());
        Sample sample = samples.stream().filter(s -> s.state() == open).findFirst().orElseThrow();
        State combined = forced != null ? forced : States.combine(samples.stream().map(Sample::state).toList());
        List<String> path = List.of();
        if (sample.way() != null) {
            Ways.Way way = sample.way();
            path = nodes(way);
            notes.add("In from outside through " + through(way.path()) + ".");
            if (way.entry() != null && way.entry().into() != null && way.first() == way.state()
                    && way.state() != State.ALLOWED) {
                notes.add("It is decided at the first hop, into " + way.entry().into().workloadName() + ".");
            }
            if (way.path().stream().anyMatch(n -> ways.tagged(n, "unseen"))) {
                notes.add("Napoli cannot see what publishes this gateway, so it cannot tell whether the "
                        + "internet gets in.");
            }
            if (way.path().stream().anyMatch(n -> ways.tagged(n, "private"))) {
                notes.add("The address is private. It is reachable from your network, and from the internet "
                        + "only if something forwards to it.");
            }
            notes.add("Napoli does not see cloud or network firewalls in front of the cluster.");
        }
        if (samples.stream().map(Sample::state).distinct().count() > 1) {
            notes.add("Not every pod pair behaves the same. This explains the most open one.");
        }
        notes.add("This is what policy permits, not traffic that was observed.");

        Outcome outcome = sample.outcome();
        Outcome.Ports ports = outcome.known();
        State visible = outcome.visible().stateFor(sample.relevant());
        return new Views.Explanation(from, to, combined,
                visible == outcome.known().stateFor(sample.relevant()) ? null : visible,
                text(ports.allowed().intersect(sample.relevant())),
                text(ports.limited().intersect(sample.relevant())),
                text(ports.blocked().intersect(sample.relevant())),
                text(ports.unknown().intersect(sample.relevant())),
                side(sample.from(), outcome, Direction.EGRESS),
                side(sample.to(), outcome, Direction.INGRESS),
                notes, path);
    }

    private static String text(PortSet ports) {
        return ports.isEmpty() ? "" : ports.describe();
    }

    private static Views.Side side(Pod pod, Outcome outcome, Direction direction) {
        if (pod == null) {
            return null;
        }
        List<Reason> reasons = outcome.reasons().stream().filter(r -> r.direction() == direction).toList();
        boolean unknown = reasons.stream().anyMatch(r -> r.effect() == Reason.Effect.UNKNOWN);
        boolean denies = reasons.stream().anyMatch(r -> r.effect() == Reason.Effect.DENY);
        boolean allows = reasons.stream().anyMatch(r -> r.effect() == Reason.Effect.ALLOW);
        boolean limits = reasons.stream().anyMatch(r -> r.effect() == Reason.Effect.LIMIT);
        State state = unknown ? State.UNKNOWN
                : limits || (denies && allows) ? State.LIMITED : denies ? State.BLOCKED : State.ALLOWED;
        List<Views.Line> lines = reasons.stream().map(r -> {
            RuleRef rule = r.rule();
            return new Views.Line(r.effect().name(), r.ports().describe(), r.text(),
                    rule == null ? null : new Views.PolicyRef(rule.kind().name(), rule.namespace(), rule.name(),
                            rule.kind().label()),
                    rule == null ? "" : rule.rule());
        }).distinct().toList();
        return new Views.Side("w:" + pod.workloadId(), pod.name(), state, lines);
    }

    // ---- policy source --------------------------------------------------------------------

    public PolicyObject policy(PolicyKind kind, String namespace, String name) {
        return snapshot.policies().stream()
                .filter(p -> p.kind() == kind && p.namespace().equals(namespace) && p.name().equals(name))
                .findFirst()
                .orElseThrow(() -> new NoSuchElementException("That policy is no longer in the cluster."));
    }
}
