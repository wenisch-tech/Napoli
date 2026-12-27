---
title: Signing in
---

# Signing in

You sign in to Napoli with your own cluster credentials. Napoli has no user accounts of its own.

## With a token

- OpenShift: `oc whoami -t`
- Kubernetes: `kubectl create token <service-account>`

## With a kubeconfig

Upload or paste a kubeconfig and choose a context. Napoli accepts contexts that use a **token** or an
**inline client certificate and key**.

It refuses contexts that run a command (`exec`), use `auth-provider` or point to files. Napoli would have
to run or read them on its own server, which an uploaded file must never be able to cause. For such a
cluster, sign in with a token instead.

## What you see

What your account may read, and nothing more. To see a whole cluster, the account needs `get` and `list`,
cluster-wide, on the [resources Napoli reads](../reference/verdicts.md#what-it-reads).

If your account cannot list namespaces, name yours on the sign-in page. Napoli tells you that connections
from other namespaces are missing.

For a read-only Napoli, sign in with an account that may only `get` and `list`.

## Your credentials

They stay in server memory for your session. They are never logged, stored or sent back to the browser, and
are dropped when you sign out or the session expires.
