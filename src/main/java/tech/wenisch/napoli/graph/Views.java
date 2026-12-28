package tech.wenisch.napoli.graph;

import tech.wenisch.napoli.policy.State;

import java.time.Instant;
import java.util.List;

/**
 * What the browser is given. Node ids are "internet", "ns:name", "w:namespace/Kind/name" and
 * "gw:key".
 */
public final class Views {

    private Views() {
    }

    /** How many of a namespace's workloads are restricted by policy: the thickness of its wall. */
    public enum Walls { NONE, SOME, ALL }

    public record ClusterInfo(String cni, String enforcement, Instant takenAt, List<String> warnings,
                              boolean restricted) {
    }

    public record WorkloadName(String id, String kind, String name, List<String> pods) {
    }

    /** @param internetIn null when nothing exposes the namespace to the outside */
    public record NamespaceSummary(String name, List<WorkloadName> workloads, int pods, Walls ingress, Walls egress,
                                   State internetOut, State internetIn, boolean system, boolean incomplete,
                                   List<ServiceName> services) {
    }

    public record ServiceName(String id, String name, List<String> targets) {
    }

    /** How far along the way in from outside an object stands. */
    public enum Level { ENTRANCE, GATEWAY, ROUTE, SERVICE }

    /**
     * One object on a way in from outside the cluster.
     *
     * @param tags    what is notable: "private", "not-exposed", "unseen", "unreadable", "missing",
     *                "not-accepted", "outside", "closed" (no way in leads through it) and "blocked"
     * @param details further facts, one to a line
     * @param targets the workloads reached through it
     * @param tier    how many gateways stand before this one, for a gateway and its routes
     */
    public record Gateway(String id, Level level, String kind, String name, String namespace, List<String> hosts,
                          List<String> addresses, List<String> tags, List<String> details, List<String> targets,
                          int tier) {
    }

    /** One way in, from "internet" to what it ends at, and what policy makes of it. */
    public record Way(List<String> nodes, State state) {
    }

    public record Link(String from, String to, State state, String ports) {
    }

    public record Overview(ClusterInfo cluster, List<NamespaceSummary> namespaces, List<Gateway> gateways,
                           List<Link> links) {
    }

    public record PolicyRef(String kind, String namespace, String name, String label) {
    }

    public record PodInfo(String name, boolean ready, List<String> ips) {
    }

    public record Workload(String id, String kind, String name, List<PodInfo> pods, List<String> ports,
                           boolean ingressRestricted, boolean egressRestricted, State internetOut, State internetIn,
                           List<PolicyRef> policies) {
    }

    public record ServiceInfo(String name, String type, List<String> ports, List<String> workloads) {
    }

    /**
     * @param links    connections between the namespace's own workloads
     * @param external connections between one of its workloads and a gateway, the internet or another
     *                 namespace taken as a whole
     */
    public record NamespaceDetail(String name, List<Workload> workloads, List<ServiceInfo> services,
                                  List<Link> links, List<Link> external, List<PolicyRef> policies) {
    }

    /** @param visible the verdict of the readable policies alone, when it differs from {@code state} */
    public record Neighbour(String id, String type, String name, String namespace, State state, State visible,
                            String ports) {
    }

    public record Focus(String id, String type, String name, String namespace, List<Neighbour> inbound,
                        List<Neighbour> outbound, List<PolicyRef> policies, List<Way> ways) {
    }

    public record Line(String effect, String ports, String text, PolicyRef policy, String rule) {
    }

    /** One side of an explanation: the sender's egress or the receiver's ingress. */
    public record Side(String subject, String pod, State state, List<Line> lines) {
    }

    public record Explanation(String from, String to, State state, State visible, String allowed, String limited,
                              String blocked, String unknown, Side egress, Side ingress, List<String> notes,
                              List<String> path) {
    }
}
