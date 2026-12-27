package tech.wenisch.napoli.mcp;

import tech.wenisch.napoli.graph.ClusterGraph;
import tech.wenisch.napoli.model.ClusterSnapshot;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Everything a tool can reach for one person: what was read from the cluster with their account, and a
 * place to leave proposals. There is deliberately no connection to the cluster in here.
 */
public final class ToolScope {

    private final Function<Boolean, ClusterSnapshot> read;
    private final List<String> internalCidrs;
    private final ProposalBox proposals;
    private final Consumer<Proposal> proposed;
    private ClusterSnapshot graphed;
    private ClusterGraph graph;

    /**
     * @param read     what was read from the cluster; true asks for it to be read again
     * @param proposed told about every proposal as it is made
     */
    public ToolScope(Function<Boolean, ClusterSnapshot> read, List<String> internalCidrs, ProposalBox proposals,
                     Consumer<Proposal> proposed) {
        this.read = read;
        this.internalCidrs = new ArrayList<>(internalCidrs);
        this.proposals = proposals;
        this.proposed = proposed;
    }

    ClusterSnapshot snapshot(boolean again) {
        return read.apply(again);
    }

    ClusterGraph graph() {
        ClusterSnapshot now = snapshot(false);
        if (now != graphed) {
            graphed = now;
            graph = new ClusterGraph(now, internalCidrs);
        }
        return graph;
    }

    List<String> internalCidrs() {
        return internalCidrs;
    }

    void propose(Proposal proposal) {
        proposals.add(proposal);
        proposed.accept(proposal);
    }
}
