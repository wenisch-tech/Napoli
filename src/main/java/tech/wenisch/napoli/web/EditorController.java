package tech.wenisch.napoli.web;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import tech.wenisch.napoli.cluster.ClusterSession;
import tech.wenisch.napoli.cluster.SessionExpiredException;
import tech.wenisch.napoli.config.NapoliProperties;
import tech.wenisch.napoli.editor.Draft;
import tech.wenisch.napoli.editor.EditorException;
import tech.wenisch.napoli.editor.IntentTranslator;
import tech.wenisch.napoli.editor.PolicyIntent;
import tech.wenisch.napoli.editor.PolicyPreview;
import tech.wenisch.napoli.editor.PolicyType;
import tech.wenisch.napoli.editor.PolicyWriter;
import tech.wenisch.napoli.model.ClusterSnapshot;
import tech.wenisch.napoli.model.PolicyKind;
import tech.wenisch.napoli.model.PolicyObject;
import tech.wenisch.napoli.policy.InternetSpace;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** Writing policies: reading one for editing, trying a change out, and making it. */
@RestController
@RequestMapping("/api/policies")
public class EditorController {

    record Listed(String kind, String label, String apiVersion, String namespace, String name, boolean writable) {
    }

    record PodLabels(String workload, Map<String, String> labels) {
    }

    record NamespaceChoice(String name, Map<String, String> labels, List<PodLabels> pods) {
    }

    record Options(List<NamespaceChoice> namespaces, PolicyIntent.Rule dns, List<String> internalCidrs) {
    }

    /** A policy as text, with what the form makes of it. */
    record Source(String yaml, String kind, String apiVersion, String namespace, String name, PolicyIntent intent,
                  List<String> reasons, List<String> managedBy, String resourceVersion) {
    }

    record Text(String yaml) {
    }

    /** @param base the text being edited, whose metadata is kept; null for a new policy */
    record Form(PolicyIntent intent, String base) {
    }

    record Ref(String kind, String apiVersion, String namespace, String name) {
    }

    /** Either a new text, or the policy to be deleted. */
    record Trial(String yaml, Ref delete) {
    }

    record Change(String yaml, boolean create) {
    }

    private final List<String> internalCidrs;

    public EditorController(NapoliProperties properties) {
        this.internalCidrs = new ArrayList<>(InternetSpace.DEFAULT_INTERNAL);
        this.internalCidrs.addAll(properties.internalCidrs());
    }

    @GetMapping
    List<Listed> list(HttpServletRequest request) {
        return session(request).snapshot(false).policies().stream()
                .map(p -> new Listed(p.kind().name(), p.kind().label(), p.apiVersion(), p.namespace(), p.name(),
                        PolicyType.of(p.apiVersion(), apiKind(p)).isPresent()))
                .sorted(Comparator.comparing(Listed::namespace).thenComparing(Listed::name)
                        .thenComparing(Listed::kind))
                .toList();
    }

    @GetMapping("/options")
    Options options(HttpServletRequest request) {
        ClusterSnapshot snapshot = session(request).snapshot(false);
        List<NamespaceChoice> namespaces = snapshot.namespaces().values().stream()
                .map(n -> new NamespaceChoice(n.name(), n.labels(), snapshot.pods().stream()
                        .filter(p -> p.namespace().equals(n.name()))
                        .map(p -> new PodLabels(p.workloadId().substring(n.name().length() + 1), p.stableLabels()))
                        .distinct().toList()))
                .toList();
        return new Options(namespaces, PolicyPreview.dnsRule(snapshot), internalCidrs);
    }

    /** Read from the cluster at this moment, so that an edit starts from what is really there. */
    @GetMapping("/source")
    Source source(HttpServletRequest request, @RequestParam String apiVersion, @RequestParam PolicyKind kind,
                  @RequestParam(defaultValue = "") String namespace, @RequestParam String name) {
        PolicyType type = type(apiVersion, kind);
        Draft.requireName(name);
        if (type.namespaced()) {
            Draft.requireNamespace(namespace);
        }
        ObjectNode manifest = PolicyWriter.fetch(session(request).api(), type, apiVersion, namespace, name);
        return source(Draft.YAML.writeValueAsString(manifest));
    }

    @PostMapping("/parse")
    Source parse(HttpServletRequest request, @RequestBody Text text) {
        session(request);
        return source(text.yaml());
    }

    private static Source source(String yaml) {
        Draft draft = Draft.parse(yaml);
        IntentTranslator.Reading reading = IntentTranslator.read(draft);
        return new Source(yaml, draft.type().kind().name(), draft.apiVersion(), draft.namespace(), draft.name(),
                reading.intent(), reading.reasons(), Draft.managers(draft.manifest()),
                draft.manifest().path("metadata").path("resourceVersion").asString(""));
    }

    @PostMapping("/render")
    Text render(HttpServletRequest request, @RequestBody Form form) {
        session(request);
        if (form.intent() == null) {
            throw new EditorException("There is no form to write.");
        }
        Optional<ObjectNode> base = Optional.ofNullable(form.base()).filter(b -> !b.isBlank()).map(Draft::document);
        ObjectNode written = IntentTranslator.write(form.intent(), base);
        // A new policy shows the label it will be created with.
        return new Text(Draft.YAML.writeValueAsString(base.isEmpty() ? Draft.markCreated(written) : written));
    }

    /** Nothing is sent to the cluster for this. */
    @PostMapping("/preview")
    PolicyPreview.Result preview(HttpServletRequest request, @RequestBody Trial trial) {
        ClusterSnapshot snapshot = session(request).snapshot(false);
        PolicyPreview.Target target;
        if (trial.delete() != null) {
            Ref ref = trial.delete();
            target = new PolicyPreview.Target(type(ref.apiVersion(), PolicyKind.valueOf(ref.kind())),
                    ref.namespace(), ref.name(), null);
        } else {
            Draft draft = Draft.parse(trial.yaml());
            target = new PolicyPreview.Target(draft.type(), draft.namespace(), draft.name(), draft);
        }
        return PolicyPreview.of(snapshot, internalCidrs, target);
    }

    @PostMapping("/apply")
    Ref apply(HttpServletRequest request, @RequestBody Change change) {
        ClusterSession cluster = session(request);
        Draft draft = Draft.parse(change.yaml());
        try {
            if (change.create()) {
                PolicyWriter.create(cluster.api(), draft, cluster.username());
            } else {
                PolicyWriter.update(cluster.api(), draft, cluster.username());
            }
        } finally {
            cluster.invalidate();
        }
        return new Ref(draft.type().kind().name(), draft.apiVersion(), draft.namespace(), draft.name());
    }

    @DeleteMapping
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void delete(HttpServletRequest request, @RequestParam String apiVersion, @RequestParam PolicyKind kind,
                @RequestParam(defaultValue = "") String namespace, @RequestParam String name,
                @RequestParam(defaultValue = "") String resourceVersion) {
        ClusterSession cluster = session(request);
        PolicyType type = type(apiVersion, kind);
        Draft.requireName(name);
        if (type.namespaced()) {
            Draft.requireNamespace(namespace);
        }
        try {
            PolicyWriter.delete(cluster.api(), type, apiVersion, namespace, name, resourceVersion, cluster.username());
        } finally {
            cluster.invalidate();
        }
    }

    private static String apiKind(PolicyObject policy) {
        return switch (policy.kind()) {
            case CALICO_NETWORK_POLICY -> "NetworkPolicy";
            case CALICO_GLOBAL_NETWORK_POLICY -> "GlobalNetworkPolicy";
            default -> policy.kind().label();
        };
    }

    private static PolicyType type(String apiVersion, PolicyKind kind) {
        String apiKind = switch (kind) {
            case CALICO_NETWORK_POLICY -> "NetworkPolicy";
            case CALICO_GLOBAL_NETWORK_POLICY -> "GlobalNetworkPolicy";
            default -> kind.label();
        };
        return PolicyType.of(apiVersion, apiKind).filter(t -> t.kind() == kind).orElseThrow(
                () -> new EditorException("Napoli does not write " + apiKind + " in " + apiVersion + "."));
    }

    private static ClusterSession session(HttpServletRequest request) {
        HttpSession session = request.getSession(false);
        if (session == null
                || !(session.getAttribute(ClusterSession.ATTRIBUTE) instanceof ClusterSession cluster)) {
            throw new SessionExpiredException();
        }
        return cluster;
    }
}
