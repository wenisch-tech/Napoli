package tech.wenisch.napoli.web;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.context.SecurityContextRepository;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tech.wenisch.napoli.auth.KubeconfigParser;
import tech.wenisch.napoli.auth.SignInRequest;
import tech.wenisch.napoli.auth.SignInService;
import tech.wenisch.napoli.cluster.ClusterRegistry;
import tech.wenisch.napoli.cluster.ClusterSession;
import tech.wenisch.napoli.config.NapoliProperties;

import java.util.List;

@RestController
@RequestMapping("/api/session")
public class SessionController {

    public record ClusterOption(String id, String name) {
    }

    public record Options(List<ClusterOption> clusters, boolean allowCustom, boolean allowSkipTls) {
    }

    public record SessionInfo(String username, String cluster, String apiUrl) {
    }

    public record KubeconfigRequest(String kubeconfig) {
        @Override
        public String toString() {
            return "KubeconfigRequest[redacted]";
        }
    }

    /** A context as shown to the person: no credentials. */
    public record ContextOption(String name, String server, String problem, boolean current) {
    }

    private final SignInService signIn;
    private final KubeconfigParser kubeconfigParser;
    private final ClusterRegistry registry;
    private final NapoliProperties properties;
    private final SecurityContextRepository contexts;

    public SessionController(SignInService signIn, KubeconfigParser kubeconfigParser, ClusterRegistry registry,
                             NapoliProperties properties, SecurityContextRepository contexts) {
        this.signIn = signIn;
        this.kubeconfigParser = kubeconfigParser;
        this.registry = registry;
        this.properties = properties;
        this.contexts = contexts;
    }

    @GetMapping("/options")
    Options options() {
        return new Options(registry.clusters().stream().map(c -> new ClusterOption(c.id(), c.name())).toList(),
                registry.allowCustom(), properties.clusters().allowInsecureSkipTls());
    }

    @GetMapping
    ResponseEntity<SessionInfo> current(HttpServletRequest request) {
        HttpSession session = request.getSession(false);
        if (session != null && session.getAttribute(ClusterSession.ATTRIBUTE) instanceof ClusterSession cluster) {
            return ResponseEntity.ok(info(cluster));
        }
        return ResponseEntity.status(401).build();
    }

    @PostMapping("/contexts")
    List<ContextOption> contexts(@RequestBody KubeconfigRequest request) {
        return kubeconfigParser.parse(request.kubeconfig()).stream()
                .map(c -> new ContextOption(c.name(), c.server(), c.problem(), c.current()))
                .toList();
    }

    @PostMapping
    SessionInfo signIn(@RequestBody SignInRequest body, HttpServletRequest request, HttpServletResponse response) {
        ClusterSession cluster = signIn.signIn(body);
        // A new session on every sign-in; ending the old one closes its cluster connection.
        HttpSession previous = request.getSession(false);
        if (previous != null) {
            previous.invalidate();
        }
        request.getSession(true).setAttribute(ClusterSession.ATTRIBUTE, cluster);
        SecurityContext context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(
                UsernamePasswordAuthenticationToken.authenticated(cluster.username(), null, List.of()));
        SecurityContextHolder.setContext(context);
        contexts.saveContext(context, request, response);
        return info(cluster);
    }

    @DeleteMapping
    ResponseEntity<Void> signOut(HttpServletRequest request) {
        HttpSession session = request.getSession(false);
        if (session != null) {
            session.invalidate();
        }
        SecurityContextHolder.clearContext();
        return ResponseEntity.noContent().build();
    }

    private static SessionInfo info(ClusterSession cluster) {
        return new SessionInfo(cluster.username(), cluster.target().name(), cluster.target().apiUrl());
    }
}
