package tech.wenisch.napoli.cluster;

/** The little of the Kubernetes API that Napoli uses, so that it can be faked in tests. */
public interface KubernetesApi extends AutoCloseable {

    Response get(String path);

    Response post(String path, String json);

    Response put(String path, String json);

    /** @param json the delete options, which carry what must still be true of the object */
    Response delete(String path, String json);

    @Override
    void close();

    record Response(int status, String body) {
        public boolean ok() {
            return status >= 200 && status < 300;
        }
    }
}
