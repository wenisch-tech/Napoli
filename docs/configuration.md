---
title: Configuration
---

# Configuration

Napoli is configured with environment variables. With the Helm chart, use its
[values](installation/kubernetes.md), and `extraEnv` for anything without one.

| Environment variable | Default | Meaning |
|---|---|---|
| `NAPOLI_CLUSTERS_ALLOW_CUSTOM` | `true` (chart: `false`) | Allow API servers that are not configured |
| `NAPOLI_CLUSTERS_ALLOWINSECURESKIPTLS` | `false` | Allow skipping TLS verification for those |
| `NAPOLI_CLUSTERS_DEFINITIONS_0_ID`, `_NAME`, `_APIURL`, `_CADATA`, `_CAFILE` | none | A configured cluster; count up for more |
| `NAPOLI_INTERNALCIDRS_0` | none | A range that does not count as the internet, besides the private ranges; count up for more |
| `NAPOLI_ASSISTANT_ALLOW_CUSTOM` | `true` (chart: `false`) | Let people enter their own model endpoint |
| `NAPOLI_ASSISTANT_BASE_URL`, `_MODEL`, `_API_KEY` | none | A model endpoint provided to everyone; its key is used with it only |
| `NAPOLI_LOGINATTEMPTSPERMINUTE` | `10` | Sign-in attempts allowed per minute |
| `NAPOLI_SESSION_TIMEOUT` | `30m` | Idle time before you are signed out |
| `SERVER_SERVLET_SESSION_COOKIE_SECURE` | `true` | Send the session cookie over HTTPS only |
| `SERVER_FORWARD_HEADERS_STRATEGY` | `none` | Set to `native` behind a reverse proxy |

Health is reported at `/actuator/health`, with `/actuator/health/liveness` and
`/actuator/health/readiness` for probes.

## What counts as the internet

Every address outside the cluster and outside the private ranges. If your company uses other ranges
internally, list them in `NAPOLI_INTERNALCIDRS_0`, `_1` and so on, so that reaching them is not reported as
reaching the internet.
