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
Routes, and Gateway API Gateways, GatewayClasses, HTTPRoutes, GRPCRoutes, TLSRoutes and TCPRoutes.

## Ways in from outside

A way in exists only where an object creates one:

1. An **entrance**: a LoadBalancer or NodePort Service, one with external IPs, a `hostPort`, or an ingress
   controller on the host network. A ClusterIP Service alone is never one.
2. A **gateway** (a Gateway, an ingress controller or the OpenShift router) is matched to its entrance by the
   address in its status, by the labels on its proxy Services and pods, or by its class's controller.
3. A gateway with no entrance of its own, whose pods are behind a Service that another gateway's route names,
   is reached **through** that route. Where both sides name host names, they have to match.
4. A route its Gateway has not accepted is not a way in.

The verdict is the worst step along the way. A gateway that nothing publishes is marked **not exposed**. If
Napoli may not read what would publish it, it says **cannot tell** instead. Anything you may not read is
skipped, and a banner names it. Addresses in private ranges are marked: they are reachable from your network,
and from the internet only if something forwards to them.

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
- Firewalls and port forwards outside the cluster are not visible.
- Traefik `IngressRoute`, Istio `Gateway` and `VirtualService` and other vendor routing objects are not read.
- The overview draws no lines between namespaces. Select one to see its connections; open it to list the
  blocked ones.
- The preview of a change sums up connections from other namespaces as one per namespace.
