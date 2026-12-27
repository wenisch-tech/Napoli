package tech.wenisch.napoli.policy;

import tech.wenisch.napoli.model.ClusterSnapshot;
import tech.wenisch.napoli.model.Cni;
import tech.wenisch.napoli.model.Pod;
import tech.wenisch.napoli.model.Protocol;
import tech.wenisch.napoli.model.SnapshotBuilder;

import java.util.function.Consumer;

/** A small cluster for tests: web and api in shop, db in data, worker in batch, plus given manifests. */
final class Cluster {

    static final String BASE = """
            apiVersion: v1
            kind: Namespace
            metadata: {name: shop, labels: {team: shop}}
            ---
            apiVersion: v1
            kind: Namespace
            metadata: {name: data, labels: {team: data}}
            ---
            apiVersion: v1
            kind: Namespace
            metadata: {name: batch, labels: {team: batch}}
            """ + pod("shop", "web", "10.1.0.1", 8080) + pod("shop", "api", "10.1.0.2", 9000)
            + pod("data", "db", "10.1.0.3", 5432) + pod("batch", "worker", "10.1.0.4", 7000);

    private final PolicyEvaluator evaluator;
    private final ClusterSnapshot snapshot;

    private Cluster(ClusterSnapshot snapshot) {
        this.snapshot = snapshot;
        this.evaluator = new PolicyEvaluator(snapshot, InternetSpace.DEFAULT_INTERNAL);
    }

    static String pod(String namespace, String app, String ip, int port) {
        return """
                ---
                apiVersion: v1
                kind: Pod
                metadata: {name: %s, namespace: %s, labels: {app: %s}}
                spec:
                  serviceAccountName: %s
                  containers:
                  - name: main
                    ports: [{name: main, containerPort: %d}]
                status: {phase: Running, podIP: %s}
                """.formatted(app, namespace, app, app, port, ip);
    }

    static Cluster with(String manifests) {
        return with(manifests, Cni.UNKNOWN, b -> {
        });
    }

    static Cluster with(String manifests, Cni cni) {
        return with(manifests, cni, b -> {
        });
    }

    static Cluster with(String manifests, Cni cni, Consumer<SnapshotBuilder> extra) {
        SnapshotBuilder builder = SnapshotBuilder.fromYaml(BASE + "\n---\n" + manifests).cni(cni);
        extra.accept(builder);
        return new Cluster(builder.build());
    }

    Pod pod(String name) {
        return snapshot.pods().stream().filter(p -> p.name().equals(name)).findFirst().orElseThrow();
    }

    Outcome between(String from, String to) {
        return evaluator.between(pod(from), pod(to));
    }

    Outcome toInternet(String from) {
        return evaluator.toInternet(pod(from));
    }

    Outcome fromInternet(String to) {
        return evaluator.fromInternet(pod(to));
    }

    Outcome toAddress(String from, String address) {
        return evaluator.egress(pod(from), new Peer.ExternalPeer(IpRange.parseRequired(address)));
    }

    PolicyEvaluator evaluator() {
        return evaluator;
    }

    static PortSet tcp(int port) {
        return PortSet.of(Protocol.TCP, port);
    }
}
