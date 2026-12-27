---
title: Assistant
---

# The assistant

The button at the bottom right opens a chat. Ask how things are connected, why one workload cannot reach
another, or for a policy. What you have selected goes along with your message, so "let this reach redis"
works.

## Connecting a model

Under the gear, enter an OpenAI-compatible endpoint: base URL, model and, if needed, an API key. The model
must be able to call tools; **Test connection** checks that. The key stays in Napoli's memory until you
sign out. The URL and model name are remembered in your browser.

![The assistant's endpoint settings](../img/assistant-settings.png)

An endpoint must use `https`, or `http` on the same machine or a private network. An administrator can
[provide one](../configuration.md) for everyone, or switch off custom endpoints.

## Proposals

The assistant cannot change anything. It can only **propose** creating or changing one policy. It cannot
delete.

![A proposal in the chat](../img/assistant-proposal.png)

**Review** shows the YAML (for a change, what differs), the connections it would open or close and any
warnings. The effect is computed by Napoli, not described by the model. You accept, deny or open it in the
editor.

![Reviewing a proposal](../img/assistant-review.png)

## How that is enforced

- The model works only through Napoli's built-in MCP server, which opens no network address.
- The code behind its tools has no connection to the cluster; a test fails the build if it gains one.
- Accepting is a button press in your browser. Napoli then applies exactly the text you saw, once, with
  your permissions. If the cluster has changed so that it would do something else, you are asked again.

| Tool | Gives the model |
|---|---|
| `cluster_overview` | Network plugin, namespaces, what reaches and leaves the internet, gateways, gaps in what could be read |
| `get_namespace` | Labels, workloads, ports, services and policies of one namespace |
| `list_policies`, `get_policy` | Names of policies; one policy as YAML and which tool manages it |
| `connections` | Who can reach a component and what it can reach |
| `explain` | Why one component can or cannot reach another, naming the rules |
| `propose_policy` | Validates a create or change and puts it in front of you. Writes nothing. |

## What leaves Napoli

What you write and what the model looks up, including namespace, workload and pod names, labels, IP
addresses and policies, goes to the endpoint you name. Secrets and your cluster credentials are never read
by the tools.

Names and labels are written by whoever can create objects in the cluster, so a model may be steered by
them. Judge a proposal by the effect Napoli shows, not by what the model says.
