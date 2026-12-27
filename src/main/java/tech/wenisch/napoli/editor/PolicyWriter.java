package tech.wenisch.napoli.editor;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import tech.wenisch.napoli.cluster.ClusterUnavailableException;
import tech.wenisch.napoli.cluster.KubernetesApi;
import tech.wenisch.napoli.cluster.SessionExpiredException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Changes policies with the signed-in person's own connection. Every write is first tried as a dry
 * run, and nothing is ever forced over a change somebody else made in between.
 */
public final class PolicyWriter {

    private static final Logger log = LoggerFactory.getLogger(PolicyWriter.class);
    private static final JsonMapper JSON = new JsonMapper();
    /** Refuse fields the server does not know instead of dropping them. */
    private static final String STRICT = "?fieldValidation=Strict";
    private static final String DRY_RUN = STRICT + "&dryRun=All";

    private PolicyWriter() {
    }

    /** The object as the cluster has it now, without the fields the server keeps for itself. */
    public static ObjectNode fetch(KubernetesApi api, PolicyType type, String apiVersion, String namespace,
                                   String name) {
        KubernetesApi.Response response = api.get(type.path(apiVersion, namespace, name));
        check(response, "read", type, name);
        if (!(parse(response) instanceof ObjectNode object)) {
            throw new ClusterUnavailableException("The cluster sent an answer that is not an object.", null);
        }
        return Draft.editable(apiVersion, type.apiKind(), object);
    }

    public static void create(KubernetesApi api, Draft draft, String username) {
        requirePermission(api, "create", draft.type(), draft.namespace(), draft.name());
        ObjectNode manifest = Draft.markCreated(draft.manifest());
        if (manifest.path("metadata") instanceof ObjectNode metadata) {
            // A copy of an existing policy carries the original's version.
            metadata.remove("resourceVersion");
            metadata.remove("uid");
        }
        String collection = draft.type().path(draft.apiVersion(), draft.namespace(), null);
        String body = JSON.writeValueAsString(manifest);
        check(api.post(collection + DRY_RUN, body), "create", draft.type(), draft.name());
        check(api.post(collection + STRICT, body), "create", draft.type(), draft.name());
        log(username, "created", draft.type(), draft.namespace(), draft.name());
    }

    public static void update(KubernetesApi api, Draft draft, String username) {
        requirePermission(api, "update", draft.type(), draft.namespace(), draft.name());
        if (draft.manifest().path("metadata").path("resourceVersion").asString("").isEmpty()) {
            throw new EditorException("metadata.resourceVersion is missing. Open the policy again, so that a "
                    + "change made in the meantime is not overwritten.");
        }
        String object = draft.type().path(draft.apiVersion(), draft.namespace(), draft.name());
        String body = JSON.writeValueAsString(draft.manifest());
        check(api.put(object + DRY_RUN, body), "update", draft.type(), draft.name());
        check(api.put(object + STRICT, body), "update", draft.type(), draft.name());
        log(username, "updated", draft.type(), draft.namespace(), draft.name());
    }

    /** @param resourceVersion what the person was looking at when they chose to delete */
    public static void delete(KubernetesApi api, PolicyType type, String apiVersion, String namespace, String name,
                              String resourceVersion, String username) {
        requirePermission(api, "delete", type, namespace, name);
        ObjectNode options = JSON.createObjectNode();
        options.put("apiVersion", "v1");
        options.put("kind", "DeleteOptions");
        if (!resourceVersion.isEmpty()) {
            options.putObject("preconditions").put("resourceVersion", resourceVersion);
        }
        String object = type.path(apiVersion, namespace, name);
        String body = JSON.writeValueAsString(options);
        check(api.delete(object + "?dryRun=All", body), "delete", type, name);
        check(api.delete(object, body), "delete", type, name);
        log(username, "deleted", type, namespace, name);
    }

    /** Asks the cluster first, so that the refusal is in plain words. The write itself is checked anyway. */
    private static void requirePermission(KubernetesApi api, String verb, PolicyType type, String namespace,
                                          String name) {
        ObjectNode review = JSON.createObjectNode();
        review.put("apiVersion", "authorization.k8s.io/v1");
        review.put("kind", "SelfSubjectAccessReview");
        ObjectNode attributes = review.putObject("spec").putObject("resourceAttributes");
        attributes.put("group", type.group());
        attributes.put("resource", type.plural());
        attributes.put("verb", verb);
        attributes.put("namespace", namespace);
        attributes.put("name", name);
        KubernetesApi.Response response = api.post("/apis/authorization.k8s.io/v1/selfsubjectaccessreviews",
                JSON.writeValueAsString(review));
        if (response.status() == 401) {
            throw new SessionExpiredException();
        }
        if (response.ok() && !parse(response).path("status").path("allowed").asBoolean(true)) {
            throw new EditorException(HttpStatus.FORBIDDEN, "Your account may not " + verb + " "
                    + type.plural() + (namespace.isEmpty() ? "." : " in " + namespace + "."));
        }
    }

    private static void check(KubernetesApi.Response response, String verb, PolicyType type, String name) {
        if (response.ok()) {
            return;
        }
        String said = "";
        try {
            said = JSON.readTree(response.body()).path("message").asString("");
        } catch (JacksonException e) {
            // Not a Status object; the number has to do.
        }
        String what = type.apiKind() + " " + name;
        String detail = said.isEmpty() ? "" : " The cluster said: " + said;
        throw switch (response.status()) {
            case 401 -> new SessionExpiredException();
            case 403 -> new EditorException(HttpStatus.FORBIDDEN, "Your account may not " + verb + " " + what + "."
                    + detail);
            case 404 -> new EditorException(HttpStatus.NOT_FOUND, (verb.equals("create")
                    ? "The namespace or the policy type is not there."
                    : what + " is no longer in the cluster.") + detail);
            case 409 -> new EditorException(HttpStatus.CONFLICT, verb.equals("create")
                    ? what + " already exists."
                    : what + " was changed by someone else since you opened it. Open it again.");
            case 400, 422 -> new EditorException(HttpStatus.UNPROCESSABLE_ENTITY, "The cluster refused " + what + "."
                    + detail);
            default -> new ClusterUnavailableException("The cluster answered " + response.status() + "." + detail,
                    null);
        };
    }

    private static JsonNode parse(KubernetesApi.Response response) {
        try {
            return JSON.readTree(response.body());
        } catch (JacksonException e) {
            throw new ClusterUnavailableException("The cluster sent an answer that is not JSON.", e);
        }
    }

    /** Who changed what. The policy's text is not logged. */
    private static void log(String username, String done, PolicyType type, String namespace, String name) {
        log.info("{} {} {} {}{}", username.replaceAll("\\p{Cntrl}", "?"), done, type.apiKind(),
                namespace.isEmpty() ? "" : namespace + "/", name);
    }
}
