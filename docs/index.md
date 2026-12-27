---
slug: /
title: Napoli
sidebar_label: Overview
---

# Napoli

Napoli shows how traffic can flow into, out of and across a Kubernetes or OpenShift cluster, and lets you
change the network policies that decide it. You sign in with your own cluster credentials and see a floor
plan: namespaces are rooms, isolation is a wall, and allowed traffic is a door. Every verdict names the
rules that decided it.

![A walkthrough of Napoli: the 3D, isometric and map views, creating a policy and asking the assistant](img/napoli-demo.gif)

:::warning Early development
Napoli is in early development. Expect rough edges, and changes from one release to the next.

Napoli shows what policy **permits**, not traffic it has observed. Confirm anything that matters with a
real connection test.
:::

## What you can do

- **See the cluster.** [Three overviews](usage/views.md) of the same plan, and a detailed view of any one
  item.
- **Ask why.** Point at a line, or press **Why?**, to read which policies allow, limit or block a
  connection.
- **Change policies.** [Edit them](usage/policies.md) with a plain-language form or as YAML, and see what
  would open or close before you apply.
- **Get help.** Connect an OpenAI-compatible model and let the [assistant](usage/assistant.md) propose
  policies. It can propose only; you accept or deny.

## Where to start

1. [Run it with Docker](installation/docker.md) or [install it with Helm](installation/kubernetes.md).
2. [Sign in](usage/signing-in.md) with a token or a kubeconfig.
3. Read how to [use the views](usage/views.md).

## Network policy kinds

Napoli reads Kubernetes, OpenShift, Cilium and Calico policies. See
[what it reads and how it decides](reference/verdicts.md).
