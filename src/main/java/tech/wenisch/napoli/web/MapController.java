package tech.wenisch.napoli.web;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tech.wenisch.napoli.cluster.ClusterSession;
import tech.wenisch.napoli.cluster.SessionExpiredException;
import tech.wenisch.napoli.config.NapoliProperties;
import tech.wenisch.napoli.editor.Draft;
import tech.wenisch.napoli.graph.ClusterGraph;
import tech.wenisch.napoli.graph.Views;
import tech.wenisch.napoli.model.PolicyKind;
import tech.wenisch.napoli.policy.InternetSpace;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Views of the signed-in person's cluster. */
@RestController
@RequestMapping("/api")
public class MapController {

    private final List<String> internalCidrs;

    public MapController(NapoliProperties properties) {
        this.internalCidrs = new ArrayList<>(InternetSpace.DEFAULT_INTERNAL);
        this.internalCidrs.addAll(properties.internalCidrs());
    }

    @GetMapping("/map")
    Views.Overview map(HttpServletRequest request, @RequestParam(defaultValue = "false") boolean refresh) {
        return graph(request, refresh).overview();
    }

    @GetMapping("/namespaces/{name}")
    Views.NamespaceDetail namespace(HttpServletRequest request, @PathVariable String name) {
        return graph(request, false).namespace(name);
    }

    @GetMapping("/focus")
    Views.Focus focus(HttpServletRequest request, @RequestParam String id) {
        return graph(request, false).focus(id);
    }

    @GetMapping("/explain")
    Views.Explanation explain(HttpServletRequest request, @RequestParam String from, @RequestParam String to) {
        return graph(request, false).explain(from, to);
    }

    @GetMapping("/policy")
    Map<String, String> policy(HttpServletRequest request, @RequestParam PolicyKind kind,
                               @RequestParam(defaultValue = "") String namespace, @RequestParam String name) {
        var manifest = graph(request, false).policy(kind, namespace, name).manifest().deepCopy();
        if (manifest.path("metadata") instanceof ObjectNode metadata) {
            metadata.remove("managedFields");
        }
        return Map.of("yaml", Draft.YAML.writeValueAsString(manifest));
    }

    private ClusterGraph graph(HttpServletRequest request, boolean refresh) {
        HttpSession session = request.getSession(false);
        if (session == null
                || !(session.getAttribute(ClusterSession.ATTRIBUTE) instanceof ClusterSession cluster)) {
            throw new SessionExpiredException();
        }
        return cluster.analysis(refresh, snapshot -> new ClusterGraph(snapshot, internalCidrs));
    }
}
