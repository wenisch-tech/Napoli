---
title: Kubernetes and OpenShift
---

# Install with Helm

```sh
helm repo add wenisch-tech https://charts.wenisch.tech
helm install napoli wenisch-tech/napoli --namespace napoli --create-namespace
kubectl -n napoli port-forward service/napoli 8080
```

Open http://localhost:8080 and [sign in](../usage/signing-in.md) with your own credentials. The chart
offers the cluster it runs in on the sign-in page.

Napoli's service account has **no permissions**, and its token is not mounted. What you see and change is
decided by the account you sign in with.

## Exposing it

For anything beyond a try-out, use TLS:

```yaml
ingress:
  enabled: true
  host: napoli.example.com
  tlsSecret: napoli-tls
```

On OpenShift, create a Route with TLS to the `napoli` service, or use an Ingress as above, and set
`SERVER_FORWARD_HEADERS_STRATEGY=native` through `extraEnv` if you use a Route.

## One replica

Sessions, and the credentials in them, live in memory. The chart therefore runs one replica with the
`Recreate` strategy, and everyone signs in again after a restart.

## Further clusters

```yaml
clusters:
  - id: production
    name: Production
    apiUrl: https://api.example.com:6443
    caData: LS0tLS1CRUdJTi... # base64, as in certificate-authority-data
```

`config.allowCustomClusters` is off in the chart, so people can sign in to the listed clusters only.

## The assistant

Provide a model endpoint for everyone, or let people enter their own. Both are off until you set them:

```sh
kubectl -n napoli create secret generic napoli-assistant --from-literal=apiKey=YOUR_KEY
```

```yaml
assistant:
  baseUrl: https://api.example.com/v1
  model: your-model
  existingSecret: napoli-assistant
  allowCustomEndpoints: false
```

Read [what is sent to the endpoint](../usage/assistant.md#what-leaves-napoli) first.

## All values

See
[values.yaml](https://github.com/wenisch-tech/Napoli/blob/main/charts/napoli/values.yaml).
