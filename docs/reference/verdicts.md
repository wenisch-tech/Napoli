---
title: What it reads and how it decides
sidebar_label: Verdicts
---

# What it reads and how it decides

## What it reads

| Source | Policy kinds |
|---|---|
| Kubernetes | NetworkPolicy, AdminNetworkPolicy, BaselineAdminNetworkPolicy, ClusterNetworkPolicy |
| OpenShift | EgressFirewall |
| Cilium | CiliumNetworkPolicy, CiliumClusterwideNetworkPolicy |
| Calico | NetworkPolicy, GlobalNetworkPolicy, Tier, NetworkSet, GlobalNetworkSet |

It also reads namespaces, pods, services, EndpointSlices, nodes, Ingresses, IngressClasses, OpenShift
Routes and Gateway API HTTPRoutes.

## Verdicts

| Verdict | Meaning |
|---|---|
| **Allowed** | Policy permits it |
| **Limited** | Only some ports, addresses or names |
| **Blocked** | Policy refuses it |
| **Unknown** | Napoli could not decide, for example because you may not read a policy or a pod uses the host network |

Unknown is never shown as allowed.

A connection between two workloads needs both sides: the sender must be allowed to send and the receiver to
accept. The explanation shows each side and the rule that decided it.

## The network plugin

A policy only matters if the cluster enforces it. Napoli shows a warning when the detected plugin does not
enforce network policies (Flannel), and a notice when it cannot tell.

## Known limits

- Ingress controllers that use the host network, as the OpenShift router often does, give **unknown** for
  workloads that restrict traffic by pod or namespace labels.
- Workloads scaled to zero are not listed.
- Firewalls outside the cluster are not visible.
- The map, isometric and 3D views draw no line for blocked connections; open an item to list them.
- The preview of a change sums up connections from other namespaces as one per namespace.
