package tech.wenisch.napoli.cluster;

import jakarta.servlet.http.HttpSessionBindingEvent;
import jakarta.servlet.http.HttpSessionBindingListener;
import tech.wenisch.napoli.model.ClusterSnapshot;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.function.Function;

/**
 * One person's connection to one cluster. It lives in the HTTP session and is closed with it;
 * nothing in it is shared between sessions.
 */
public class ClusterSession implements HttpSessionBindingListener {

    public static final String ATTRIBUTE = "napoli.cluster";

    private final KubernetesApi api;
    private final SnapshotLoader loader;
    private final ClusterTarget target;
    private final String username;
    private final List<String> namespaceHints;
    private final Duration maxAge;

    private ClusterSnapshot snapshot;
    private Object derived;

    public ClusterSession(KubernetesApi api, SnapshotLoader loader, ClusterTarget target, String username,
                          List<String> namespaceHints, Duration maxAge) {
        this.api = api;
        this.loader = loader;
        this.target = target;
        this.username = username;
        this.namespaceHints = List.copyOf(namespaceHints);
        this.maxAge = maxAge;
    }

    public ClusterTarget target() {
        return target;
    }

    public String username() {
        return username;
    }

    /** Returns a result computed from the current snapshot, reusing it until the snapshot is replaced. */
    @SuppressWarnings("unchecked")
    public synchronized <T> T analysis(boolean refresh, Function<ClusterSnapshot, T> factory) {
        snapshot(refresh);
        if (derived == null) {
            derived = factory.apply(snapshot);
        }
        return (T) derived;
    }

    /** What was last read, read again when it is old or when asked to. */
    public synchronized ClusterSnapshot snapshot(boolean refresh) {
        if (snapshot == null || refresh || snapshot.takenAt().plus(maxAge).isBefore(Instant.now())) {
            snapshot = loader.load(api, namespaceHints);
            derived = null;
        }
        return snapshot;
    }

    /** Forgets what was read, after something in the cluster has been changed. */
    public synchronized void invalidate() {
        snapshot = null;
        derived = null;
    }

    /** The person's own connection, for requests that are not part of reading the cluster. */
    public KubernetesApi api() {
        return api;
    }

    @Override
    public void valueUnbound(HttpSessionBindingEvent event) {
        api.close();
    }
}
