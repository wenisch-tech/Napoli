---
title: Security
---

# Security

## Credentials

- They stay in server memory for the session. They are never logged, stored or sent to the browser, and are
  dropped on sign-out and expiry.
- Napoli's own service account has no permissions, and a failed sign-in never falls back to it.
- Uploaded kubeconfigs are treated as untrusted: entries that would run a program or read a file are
  refused.

## Writing

Napoli writes network policy objects and nothing else, one at a time, with your credentials. Who changed
what is logged; the text of the policy is not. To offer a read-only view, sign in with an account that may
only `get` and `list`.

## The web application

CSRF protection, a strict content security policy, HTTP-only same-site session cookies and a limit on
sign-in attempts.

## Outgoing connections

- Link-local and cloud metadata addresses are always refused, and redirects from an API server are not
  followed.
- **Custom clusters** (`NAPOLI_CLUSTERS_ALLOW_CUSTOM`): anyone who can reach the sign-in page can make
  Napoli connect to a host they name. Host names are not re-checked against DNS changes. Keep custom
  clusters off, or keep Napoli off untrusted networks.
- **Model endpoints** must use `https`, or `http` on this machine or a private network. With custom
  endpoints allowed (`NAPOLI_ASSISTANT_ALLOW_CUSTOM`), anyone who can sign in can make Napoli send requests
  to a host they name, including hosts on your network.

## Running it

Run one instance only: sessions are not shared.

## Releases

Images and charts are signed with [Sigstore Cosign](https://docs.sigstore.dev/cosign/overview/), and images
carry a build provenance attestation. Each GitHub release lists the commands to verify them.
