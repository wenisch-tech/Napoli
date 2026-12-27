---
title: Architecture
---

# Architecture

One Spring Boot application serves the API and the browser frontend. It keeps no database: what it knows
about a cluster is read with your credentials and held for your session.

```mermaid
flowchart TD
  browser["Browser<br/>TypeScript, three.js, Monaco"] --> web["Web API"]
  web --> snapshot["Cluster snapshot"]
  snapshot --> evaluator["Policy evaluator"]
  evaluator --> views["Cluster graph"]
  views --> web
  web --> writer["Policy writer"]
  snapshot <-->|your credentials| api["Kubernetes API"]
  writer -->|your credentials| api
  web --> agent["Assistant agent loop"]
  agent <-->|chat completions| model["Model endpoint"]
  agent --> mcp["MCP server, in process"]
  mcp --> views
  mcp --> proposals["Proposals"]
  proposals -->|you accept| writer
```

| Package | Does |
|---|---|
| `auth`, `cluster` | Sign-in, API server rules, reading the cluster |
| `model`, `policy` | The snapshot, and the evaluator that decides each connection |
| `graph` | The views the frontend draws |
| `editor` | Drafts, the preview of a change, and the only code that writes |
| `mcp`, `assistant` | The assistant's tools and agent loop; neither can reach the writer or the cluster |
| `web`, `config` | HTTP API and security settings |

The frontend is in `src/main/frontend` and is built by Maven with esbuild.

A cluster snapshot is reused for 30 seconds. The browser asks again every 30 seconds while it is visible.
