package tech.wenisch.napoli.web;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import jakarta.servlet.http.HttpSessionBindingEvent;
import jakarta.servlet.http.HttpSessionBindingListener;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.util.WebUtils;
import tech.wenisch.napoli.assistant.Agent;
import tech.wenisch.napoli.assistant.AssistantException;
import tech.wenisch.napoli.assistant.Conversation;
import tech.wenisch.napoli.assistant.Endpoint;
import tech.wenisch.napoli.assistant.EndpointPolicy;
import tech.wenisch.napoli.assistant.ModelClient;
import tech.wenisch.napoli.assistant.Stop;
import tech.wenisch.napoli.cluster.ClusterSession;
import tech.wenisch.napoli.cluster.SessionExpiredException;
import tech.wenisch.napoli.config.NapoliProperties;
import tech.wenisch.napoli.editor.Draft;
import tech.wenisch.napoli.editor.EditorException;
import tech.wenisch.napoli.editor.PolicyPreview;
import tech.wenisch.napoli.editor.PolicyWriter;
import tech.wenisch.napoli.mcp.Proposal;
import tech.wenisch.napoli.model.ClusterSnapshot;
import tech.wenisch.napoli.mcp.ToolScope;
import tech.wenisch.napoli.policy.InternetSpace;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * The chat, and the person's answer to a proposal. Applying happens here and only here, on their
 * request, with their connection: nothing the model says can reach it.
 */
@RestController
@RequestMapping("/api/assistant")
public class AssistantController {

    private static final Logger log = LoggerFactory.getLogger(AssistantController.class);
    private static final JsonMapper JSON = new JsonMapper();
    private static final String ATTRIBUTE = "napoli.assistant";
    private static final int MAX_MESSAGE = 8_000;

    /** What the session keeps: the chat and the endpoint the person entered. */
    private static final class Chat implements HttpSessionBindingListener {
        final Conversation conversation = new Conversation();
        volatile Endpoint own;

        @Override
        public void valueUnbound(HttpSessionBindingEvent event) {
            conversation.stop();
        }
    }

    record Item(String kind, String text, Proposal proposal) {
    }

    /**
     * @param custom     whether the person may enter an endpoint of their own
     * @param configured whether there is an endpoint to talk to
     * @param provided   whether that endpoint is the administrator's
     */
    record State(boolean custom, boolean configured, boolean provided, String baseUrl, String model, boolean hasKey,
                 boolean busy, List<Item> entries) {
    }

    /** @param apiKey null keeps the key already entered for the same address; empty means none */
    record Settings(String baseUrl, String model, String apiKey) {

        @Override
        public String toString() {
            return "Settings[" + baseUrl + ", " + model + "]";
        }
    }

    record Question(String text, String selected) {
    }

    record Decision(int revision) {
    }

    private final Agent agent;
    private final ModelClient model;
    private final EndpointPolicy endpoints;
    private final NapoliProperties.Assistant settings;
    private final List<String> internalCidrs;

    public AssistantController(Agent agent, ModelClient model, EndpointPolicy endpoints,
                               NapoliProperties properties) {
        this.agent = agent;
        this.model = model;
        this.endpoints = endpoints;
        this.settings = properties.assistant();
        this.internalCidrs = new ArrayList<>(InternetSpace.DEFAULT_INTERNAL);
        this.internalCidrs.addAll(properties.internalCidrs());
    }

    @GetMapping
    State state(HttpServletRequest request) {
        session(request);
        return state(chat(request));
    }

    private State state(Chat chat) {
        Endpoint endpoint = endpoint(chat);
        List<Item> items = chat.conversation.entries().stream()
                .map(e -> new Item(e.kind(), e.text(), e.proposalId() == null ? null
                        : chat.conversation.proposals().find(e.proposalId()).orElse(null)))
                .filter(i -> !i.kind().equals("proposal") || i.proposal() != null)
                .toList();
        boolean provided = endpoint != null && endpoint != chat.own;
        return new State(settings.allowCustom(), endpoint != null, provided,
                endpoint == null ? "" : endpoint.baseUrl(), endpoint == null ? "" : endpoint.model(),
                endpoint != null && !endpoint.apiKey().isEmpty(), chat.conversation.busy(), items);
    }

    @PutMapping("/settings")
    State configure(HttpServletRequest request, @RequestBody Settings entered) {
        session(request);
        Chat chat = chat(request);
        chat.own = endpoint(chat, entered);
        return state(chat);
    }

    /** Back to the administrator's endpoint, or to none. */
    @DeleteMapping("/settings")
    State forget(HttpServletRequest request) {
        session(request);
        Chat chat = chat(request);
        chat.own = null;
        return state(chat);
    }

    @PostMapping("/test")
    Map<String, String> test(HttpServletRequest request, @RequestBody Settings entered) {
        session(request);
        Chat chat = chat(request);
        Endpoint endpoint = settings.allowCustom() && entered.baseUrl() != null && !entered.baseUrl().isBlank()
                ? endpoint(chat, entered) : endpoint(chat);
        if (endpoint == null) {
            throw new EditorException("No endpoint is set.");
        }
        ArrayNode tools = JSON.createArrayNode();
        ObjectNode ping = tools.addObject().put("type", "function").putObject("function");
        ping.put("name", "ping").put("description", "Answers pong.");
        ping.putObject("parameters").put("type", "object").putObject("properties");
        ModelClient.Reply reply = model.chat(endpoint, List.of(JSON.createObjectNode().put("role", "user")
                .put("content", "Call the ping tool now.")), tools, piece -> {
        }, new Stop());
        return Map.of("message", reply.calls().isEmpty()
                ? "Connected, but the model did not call a tool. It may not support tool calls, which the "
                + "assistant needs."
                : "Connected. The model can call tools.");
    }

    @PostMapping("/messages")
    void message(HttpServletRequest request, HttpServletResponse response, @RequestBody Question question)
            throws IOException {
        ClusterSession cluster = session(request);
        Chat chat = chat(request);
        Endpoint endpoint = endpoint(chat);
        if (endpoint == null) {
            throw new EditorException("Set up a model endpoint first.");
        }
        String text = question.text() == null ? "" : question.text().strip();
        if (text.isEmpty() || text.length() > MAX_MESSAGE) {
            throw new EditorException(text.isEmpty() ? "Write a message." : "The message is too long.");
        }
        String selected = question.selected() != null && question.selected().matches("[\\w:./-]{1,300}")
                ? question.selected() : "";
        Stop stop = chat.conversation.begin();
        if (stop == null) {
            throw new EditorException(HttpStatus.CONFLICT, "Wait for the answer, or stop it.");
        }

        response.setContentType("text/event-stream");
        response.setCharacterEncoding("UTF-8");
        response.setHeader("Cache-Control", "no-store");
        response.setHeader("X-Accel-Buffering", "no");
        OutputStream out = response.getOutputStream();
        Events events = new Events(out, stop);
        try {
            events.send("start", Map.of());
            agent.answer(chat.conversation, endpoint, text, selected,
                    proposed -> new ToolScope(cluster::snapshot, internalCidrs, chat.conversation.proposals(),
                            proposed),
                    events, stop);
        } catch (Stop.Stopped e) {
            chat.conversation.show(new Conversation.Entry("note", "Stopped.", null));
        } catch (AssistantException | SessionExpiredException e) {
            chat.conversation.show(new Conversation.Entry("error", e.getMessage(), null));
            events.quietly("error", Map.of("message", e.getMessage()));
        } catch (RuntimeException e) {
            log.warn("The assistant failed", e);
            String problem = "Something went wrong while answering.";
            chat.conversation.show(new Conversation.Entry("error", problem, null));
            events.quietly("error", Map.of("message", problem));
        } finally {
            chat.conversation.end(stop);
            events.quietly("done", Map.of());
        }
    }

    /** The answer as server-sent events. When nobody is listening any more, the work stops. */
    private static final class Events implements Agent.Listener {
        private final OutputStream out;
        private final Stop stop;

        Events(OutputStream out, Stop stop) {
            this.out = out;
            this.stop = stop;
        }

        void send(String event, Object data) {
            try {
                out.write(("event: " + event + "\ndata: " + JSON.writeValueAsString(data) + "\n\n")
                        .getBytes(StandardCharsets.UTF_8));
                out.flush();
            } catch (IOException e) {
                stop.stop();
                throw new UncheckedIOException(e);
            }
        }

        void quietly(String event, Object data) {
            try {
                send(event, data);
            } catch (UncheckedIOException e) {
                // The browser is gone.
            }
        }

        @Override
        public void text(String piece) {
            quietly("text", Map.of("delta", piece));
        }

        @Override
        public void step(String description) {
            quietly("step", Map.of("text", description));
        }

        @Override
        public void proposal(Proposal proposal) {
            quietly("proposal", proposal);
        }
    }

    @PostMapping("/stop")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void stop(HttpServletRequest request) {
        session(request);
        chat(request).conversation.stop();
    }

    @DeleteMapping("/conversation")
    State clear(HttpServletRequest request) {
        session(request);
        Chat chat = chat(request);
        if (!chat.conversation.clear()) {
            throw new EditorException(HttpStatus.CONFLICT, "Stop the answer first.");
        }
        return state(chat);
    }

    /**
     * Applies what was shown. The effect is worked out once more first: when the cluster has changed
     * so that it would do something else, it is shown again instead.
     */
    @PostMapping("/proposals/{id}/accept")
    ResponseEntity<Object> accept(HttpServletRequest request, @PathVariable String id,
                                  @RequestBody Decision decision) {
        ClusterSession cluster = session(request);
        Chat chat = chat(request);
        Proposal proposal = chat.conversation.proposals().claim(id, decision.revision()).orElseThrow(() ->
                new EditorException(HttpStatus.CONFLICT, "This proposal is no longer waiting for an answer."));
        Proposal settled = proposal;
        try {
            Draft draft = Draft.parse(proposal.yaml());
            ClusterSnapshot snapshot = cluster.snapshot(true);
            if (!proposal.create() && !unchanged(snapshot, draft)) {
                settled = proposal.with(Proposal.Status.OUTDATED);
                throw new EditorException(HttpStatus.CONFLICT, proposal.target()
                        + " was changed or removed since this was proposed. Nothing was applied; ask again.");
            }
            PolicyPreview.Result now = PolicyPreview.of(snapshot, internalCidrs,
                    new PolicyPreview.Target(draft.type(), draft.namespace(), draft.name(), draft));
            if (!now.equals(proposal.effect())) {
                settled = proposal.revised(now);
                return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of(
                        "message", "The cluster changed since this was proposed, so it would now do something "
                                + "else. Nothing was applied; look at it again.",
                        "proposal", settled));
            }
            try {
                if (proposal.create()) {
                    PolicyWriter.create(cluster.api(), draft, cluster.username());
                } else {
                    PolicyWriter.update(cluster.api(), draft, cluster.username());
                }
            } catch (EditorException e) {
                if (e.status() == HttpStatus.CONFLICT) {
                    settled = proposal.with(Proposal.Status.OUTDATED);
                }
                throw e;
            } finally {
                cluster.invalidate();
            }
            settled = proposal.with(Proposal.Status.APPLIED);
            String applied = " accepted the proposal for " + proposal.label() + " " + proposal.target()
                    + ". It was applied.";
            agent.note(chat.conversation, "You" + applied, "The person" + applied);
            return ResponseEntity.ok(settled);
        } finally {
            chat.conversation.proposals().settle(settled);
        }
    }

    @PostMapping("/proposals/{id}/deny")
    Proposal deny(HttpServletRequest request, @PathVariable String id) {
        session(request);
        Chat chat = chat(request);
        Proposal denied = chat.conversation.proposals().deny(id).orElseThrow(() ->
                new EditorException(HttpStatus.CONFLICT, "This proposal is no longer waiting for an answer."));
        String refused = " denied the proposal for " + denied.label() + " " + denied.target()
                + ". Nothing was changed.";
        agent.note(chat.conversation, "You" + refused, "The person" + refused);
        return denied;
    }

    /** Whether the policy is still the version the proposal started from. */
    private static boolean unchanged(ClusterSnapshot snapshot, Draft draft) {
        String version = draft.manifest().path("metadata").path("resourceVersion").asString("");
        return snapshot.policies().stream().anyMatch(p -> p.kind() == draft.type().kind()
                && p.namespace().equals(draft.namespace()) && p.name().equals(draft.name())
                && p.manifest().path("metadata").path("resourceVersion").asString("").equals(version));
    }

    /** The administrator's key goes only to the administrator's address. */
    private Endpoint endpoint(Chat chat, Settings entered) {
        if (!settings.allowCustom()) {
            throw new EditorException(HttpStatus.FORBIDDEN, "The administrator does not allow other endpoints.");
        }
        String url = endpoints.check(entered.baseUrl());
        String name = entered.model() == null ? "" : entered.model().strip();
        if (name.isEmpty() || name.length() > 200) {
            throw new EditorException("Enter the name of the model.");
        }
        String key = entered.apiKey();
        if (key == null) {
            Endpoint before = chat.own;
            key = before != null && before.baseUrl().equals(url) ? before.apiKey() : "";
        }
        if (key.length() > 2000) {
            throw new EditorException("The API key is too long.");
        }
        return new Endpoint(url, name, key.strip());
    }

    private Endpoint endpoint(Chat chat) {
        if (chat.own != null && settings.allowCustom()) {
            return chat.own;
        }
        if (settings.baseUrl() == null || settings.baseUrl().isBlank() || settings.model() == null
                || settings.model().isBlank()) {
            return null;
        }
        return new Endpoint(settings.baseUrl().strip().replaceAll("/+$", ""), settings.model().strip(),
                settings.apiKey() == null ? "" : settings.apiKey().strip());
    }

    private static Chat chat(HttpServletRequest request) {
        HttpSession session = request.getSession(false);
        synchronized (WebUtils.getSessionMutex(session)) {
            if (session.getAttribute(ATTRIBUTE) instanceof Chat chat) {
                return chat;
            }
            Chat chat = new Chat();
            session.setAttribute(ATTRIBUTE, chat);
            return chat;
        }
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
