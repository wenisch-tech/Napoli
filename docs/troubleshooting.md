---
title: Troubleshooting
---

# Troubleshooting

## I sign in and land on the sign-in page again

The session cookie is sent over HTTPS only. If you serve Napoli over plain HTTP from a host other than
localhost, put a TLS proxy in front, or set `SERVER_SERVLET_SESSION_COOKIE_SECURE=false`.

## "Too many sign-in attempts"

Wait a minute. The limit is `NAPOLI_LOGINATTEMPTSPERMINUTE`, 10 by default. Behind a reverse proxy, set
`SERVER_FORWARD_HEADERS_STRATEGY=native`, or everyone shares the proxy's limit.

## A kubeconfig context cannot be used

Contexts with `exec` or `auth-provider` are refused. Sign in with a token: `oc whoami -t` or
`kubectl create token <service-account>`.

## The cluster cannot be reached

The server must be reachable **from Napoli**, not only from your machine. From a container, `127.0.0.1` is
the container itself. A private certificate authority must be given as the CA certificate.

## I only see some namespaces

Your account cannot list all of them. Name yours on the sign-in page, or use an account that may list
namespaces and policies cluster-wide.

## Many connections are "unknown"

Common reasons: your account may not read some policy kinds; the ingress controller uses the host network
while workloads restrict traffic by labels; or a pod itself uses the host network. Point at a line, or press
**Why?**, to read the reason.

## The views are empty or say they cannot be drawn

The views need WebGL. The outline and the focus view work without it.

## The assistant does not answer

Use **Test connection** under the gear. The endpoint must speak the OpenAI `chat/completions` API, the model
must support tool calls, and `http` is accepted for local and private addresses only.
