---
title: Policies
---

# Reading and changing policies

Every policy you can read is listed at the bottom left. Choose one to read it, edit it or delete it. Open
the editor with **New** above the list, with **New policy for it** on a selected namespace or workload, or
with **Edit** on a policy.

![The policy editor with its form, YAML and effect](../img/editor.png)

## Form and YAML

A NetworkPolicy has a plain-language form beside its YAML, and each follows the other. You say which pods
it applies to, and for each direction whether it limits traffic and what it allows.

A policy the form cannot express, for example one with `matchExpressions`, is edited as YAML, and the form
says why. Other kinds, such as Cilium, Calico and EgressFirewall, are edited as YAML. Calico tiers and
network sets are read only.

## What this would change

Below the YAML, Napoli lists the connections the draft would open, close or narrow, worked out from what
was last read from the cluster. It warns when name lookups would stop, when a selector matches no pods and
when the other end still refuses. Nothing is sent to the cluster for this.

The preview compares the pods running now. It cannot show the effect on workloads that are not running.

## Applying

Applying and deleting ask first. They:

- use your own permissions,
- run a server-side dry run,
- never overwrite a change someone else made since you opened the policy.

Policies managed by Argo CD, Flux or Helm are marked: those tools may undo your change.

## The label

Policies created with Napoli carry the label `napoli.wenisch.tech/created-by: napoli`. Changing a policy
that was made elsewhere does not add it.
