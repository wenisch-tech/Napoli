package tech.wenisch.napoli.mcp;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/** Where one person's proposals wait. Tools can only put them in; deciding is up to the person. */
public final class ProposalBox {

    private static final int KEPT = 50;

    private final Map<String, Proposal> proposals = new LinkedHashMap<>();

    public synchronized void add(Proposal proposal) {
        proposals.replaceAll((id, old) -> old.status() == Proposal.Status.PENDING
                && old.kind().equals(proposal.kind()) && old.target().equals(proposal.target())
                ? old.with(Proposal.Status.REPLACED) : old);
        proposals.put(proposal.id(), proposal);
        while (proposals.size() > KEPT) {
            proposals.remove(proposals.keySet().iterator().next());
        }
    }

    public synchronized Optional<Proposal> find(String id) {
        return Optional.ofNullable(proposals.get(id));
    }

    /**
     * Takes a waiting proposal for applying, so that it can happen only once.
     *
     * @return empty when it is gone, was decided, or has changed since that revision was shown
     */
    public synchronized Optional<Proposal> claim(String id, int revision) {
        Proposal proposal = proposals.get(id);
        if (proposal == null || proposal.status() != Proposal.Status.PENDING || proposal.revision() != revision) {
            return Optional.empty();
        }
        proposals.put(id, proposal.with(Proposal.Status.APPLYING));
        return Optional.of(proposal);
    }

    public synchronized Optional<Proposal> deny(String id) {
        Proposal proposal = proposals.get(id);
        if (proposal == null || proposal.status() != Proposal.Status.PENDING) {
            return Optional.empty();
        }
        proposals.put(id, proposal.with(Proposal.Status.DENIED));
        return Optional.of(proposals.get(id));
    }

    /** The outcome of a claimed proposal. */
    public synchronized void settle(Proposal proposal) {
        proposals.computeIfPresent(proposal.id(), (id, old) -> proposal);
    }

    public synchronized void clear() {
        proposals.clear();
    }
}
