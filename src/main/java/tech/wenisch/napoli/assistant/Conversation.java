package tech.wenisch.napoli.assistant;

import tech.wenisch.napoli.mcp.ProposalBox;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;

/**
 * One person's chat: what the model is sent, what the person is shown, and the proposals made in it. It
 * lives in the session and nowhere else.
 */
public class Conversation {

    private static final int MAX_HISTORY = 160_000;
    private static final int MAX_ENTRIES = 200;

    /** One line of the chat as shown. {@code kind} is user, assistant, step, proposal, note or error. */
    public record Entry(String kind, String text, String proposalId) {
    }

    private final ProposalBox proposals = new ProposalBox();
    private final List<ObjectNode> history = new ArrayList<>();
    private final List<Entry> entries = new ArrayList<>();
    private Stop running;

    public ProposalBox proposals() {
        return proposals;
    }

    /** @return null when an answer is already being written */
    public synchronized Stop begin() {
        if (running != null) {
            return null;
        }
        running = new Stop();
        return running;
    }

    public synchronized void end(Stop stop) {
        if (running == stop) {
            running = null;
        }
    }

    public synchronized boolean busy() {
        return running != null;
    }

    public synchronized void stop() {
        if (running != null) {
            running.stop();
        }
    }

    /** @return false while an answer is being written, which would end up in the new chat */
    public synchronized boolean clear() {
        if (running != null) {
            return false;
        }
        history.clear();
        entries.clear();
        proposals.clear();
        return true;
    }

    public synchronized List<Entry> entries() {
        return List.copyOf(entries);
    }

    public synchronized void show(Entry entry) {
        entries.add(entry);
        while (entries.size() > MAX_ENTRIES) {
            entries.removeFirst();
        }
    }

    synchronized List<ObjectNode> history() {
        return new ArrayList<>(history);
    }

    /**
     * Keeps messages that belong together, such as a tool call and its answer. The oldest exchanges are
     * forgotten when the chat grows long, a whole exchange at a time.
     */
    synchronized void remember(List<ObjectNode> messages) {
        history.addAll(messages);
        while (size() > MAX_HISTORY) {
            int next = 1;
            while (next < history.size() && !history.get(next).path("role").asString("").equals("user")) {
                next++;
            }
            if (next >= history.size()) {
                return;
            }
            history.subList(0, next).clear();
        }
    }

    private int size() {
        return history.stream().mapToInt(m -> m.toString().length()).sum();
    }
}
