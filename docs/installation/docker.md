---
title: Docker
---

# Run with Docker

Releases publish the image `ghcr.io/wenisch-tech/napoli`.

```sh
docker run --rm -p 8080:8080 ghcr.io/wenisch-tech/napoli:latest
```

Open http://localhost:8080 and [sign in](../usage/signing-in.md).

## Reaching the API server

The container must be able to reach the API server. An address such as `127.0.0.1` or `localhost` in a
kubeconfig means the container itself, not your machine. For a local cluster such as kind, use an address
the container can reach, or run with `--network host`.

## Plain HTTP

The session cookie is sent over HTTPS only. Browsers treat `localhost` as secure, so the command above
works. If you serve Napoli over plain HTTP from another host name, either put a TLS proxy in front
(recommended) or set:

```sh
docker run --rm -p 8080:8080 -e SERVER_SERVLET_SESSION_COOKIE_SECURE=false ghcr.io/wenisch-tech/napoli:latest
```

Behind a reverse proxy, also set `SERVER_FORWARD_HEADERS_STRATEGY=native`.

## Offering your clusters on the sign-in page

```sh
docker run --rm -p 8080:8080 \
  -e NAPOLI_CLUSTERS_DEFINITIONS_0_ID=production \
  -e NAPOLI_CLUSTERS_DEFINITIONS_0_NAME=Production \
  -e NAPOLI_CLUSTERS_DEFINITIONS_0_APIURL=https://api.example.com:6443 \
  -e NAPOLI_CLUSTERS_DEFINITIONS_0_CADATA="$(base64 -w0 ca.crt)" \
  -e NAPOLI_CLUSTERS_ALLOW_CUSTOM=false \
  ghcr.io/wenisch-tech/napoli:latest
```

All variables are listed under [configuration](../configuration.md).

## Building the image yourself

You need Java 25, Maven and Docker. The build downloads Node for the frontend.

```sh
mvn -B package
docker build -t napoli .
```
