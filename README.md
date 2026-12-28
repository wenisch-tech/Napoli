<div align="center">

  <h1>Napoli</h1>

  <p><strong>See who can reach what in your cluster, and change it with your eyes open.</strong></p>
  <p>Network policies for Kubernetes and OpenShift, drawn as a floor plan.</p>

</div>

![A walkthrough of Napoli: the 3D, isometric and map views, creating a policy and asking the assistant](docs/img/napoli-demo.gif)

Sign in with your own cluster credentials and get a floor plan of the cluster: namespaces are rooms,
isolation is a wall, and the ways in from outside hang above them as doors. Lines show which traffic your
network policies permit, and every verdict names the rules that decided it.

**Napoli is in early development.** Expect rough edges, and changes from one release to the next.

> Napoli shows what policy *permits*, not traffic it has observed. Confirm anything that matters with a real
> connection test.

## What you can do

- **See the whole cluster** in 3D, isometric or as a flat map: which namespaces each gateway, load balancer
  or node port leads to, and which can reach outside.
- **Follow one thing.** Select a namespace or workload and the picture is redrawn around it: the way in from
  entrance to route above, who can reach it on one side and what it can reach on the other.
- **Show as much as you need.** Workloads, system namespaces and unrelated items are each one switch. Search
  by name, or pick out what is reachable from outside, can reach it or is unprotected.
- **Change policies** with a plain-language form or as YAML. See which connections would open or close before
  you create, edit or delete anything.
- **Ask an assistant**, connected to an OpenAI-compatible model of your choice. It explains the cluster and
  proposes policies, and nothing changes until you accept.

Napoli reads Kubernetes, OpenShift, Cilium and Calico policies. It acts with your permissions only: your
credentials stay in server memory for the session, and its own service account has none.

## Run it

```sh
docker run --rm -p 8080:8080 ghcr.io/wenisch-tech/napoli:latest
```

or in a cluster:

```sh
helm repo add wenisch-tech https://charts.wenisch.tech
helm install napoli wenisch-tech/napoli --namespace napoli --create-namespace
kubectl -n napoli port-forward service/napoli 8080
```

Open http://localhost:8080 and sign in with a token or a kubeconfig.

## Documentation

- [Overview](docs/index.md)
- Install: [Docker](docs/installation/docker.md), [Kubernetes and OpenShift](docs/installation/kubernetes.md),
  [configuration](docs/configuration.md)
- Use: [signing in](docs/usage/signing-in.md), [views](docs/usage/views.md),
  [policies](docs/usage/policies.md), [assistant](docs/usage/assistant.md)
- Reference: [verdicts and known limits](docs/reference/verdicts.md), [security](docs/security.md),
  [architecture](docs/architecture.md), [troubleshooting](docs/troubleshooting.md),
  [development and releases](docs/development.md)

## Licences

The icons for Kubernetes kinds come from the [Kubernetes community](https://github.com/kubernetes/community/tree/master/icons)
under Apache-2.0 or CC-BY-4.0; see [the notice](src/main/frontend/icons/k8s/NOTICE.md). The editor is
[Monaco](https://github.com/microsoft/monaco-editor) with [monaco-yaml](https://github.com/remcohaszing/monaco-yaml),
both MIT.

## License

[AGPL-3.0](LICENSE.md)
