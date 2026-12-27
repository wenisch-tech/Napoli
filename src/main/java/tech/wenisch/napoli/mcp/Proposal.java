package tech.wenisch.napoli.mcp;

import tech.wenisch.napoli.editor.PolicyPreview;

import java.util.List;

/**
 * A change somebody has been asked to agree to. Nothing about it has happened.
 *
 * @param revision raised whenever what is shown changes, so that agreeing to an older text does nothing
 * @param yaml     exactly what would be written
 * @param before   the policy as it was when this was proposed; null for a new one
 */
public record Proposal(String id, int revision, boolean create, String kind, String label, String apiVersion,
                       String namespace, String name, String summary, String yaml, String before,
                       PolicyPreview.Result effect, List<String> managedBy, Status status) {

    public enum Status {
        PENDING,
        /** Being written at this moment. */
        APPLYING,
        APPLIED,
        DENIED,
        /** A newer proposal for the same policy took its place. */
        REPLACED,
        /** The policy changed underneath it. */
        OUTDATED
    }

    public Proposal with(Status next) {
        return new Proposal(id, revision, create, kind, label, apiVersion, namespace, name, summary, yaml, before,
                effect, managedBy, next);
    }

    /** The same text with a newly worked out effect, to be looked at again. */
    public Proposal revised(PolicyPreview.Result now) {
        return new Proposal(id, revision + 1, create, kind, label, apiVersion, namespace, name, summary, yaml,
                before, now, managedBy, Status.PENDING);
    }

    public String target() {
        return namespace.isEmpty() ? name : namespace + "/" + name;
    }
}
