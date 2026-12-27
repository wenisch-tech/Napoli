---
title: Development
---

# Development

You need Java 25 and Maven. The build downloads Node.

```sh
mvn -B verify          # all tests; they never use your kubectl context
npm run check          # type-check the frontend
npm run watch          # rebuild the frontend on change
```

## Without a cluster

`FakeCluster` in the test sources serves `demo/cluster.yaml` as a small Kubernetes API, with the tokens
`demo` and `team-shop`. It accepts policy changes and keeps them until it is stopped. `FakeModel` beside it
stands in for a model endpoint (`http://127.0.0.1:8002/v1`, any model name) and knows two requests, "let web
reach redis" and "cut sandbox off".

```sh
mvn -B package -DskipTests
mvn -B dependency:build-classpath -Dmdep.outputFile=target/classpath.txt
java -cp target/test-classes:target/classes:$(cat target/classpath.txt) \
  tech.wenisch.napoli.fake.FakeCluster demo/cluster.yaml 8001 &
java -cp target/test-classes:target/classes:$(cat target/classpath.txt) \
  tech.wenisch.napoli.fake.FakeModel 8002 &
java -jar target/napoli-*.jar --napoli.clusters.allow-http=true \
  --server.servlet.session.cookie.secure=false \
  '--napoli.clusters.definitions[0].id=demo' '--napoli.clusters.definitions[0].api-url=http://127.0.0.1:8001'
```

## This documentation

The pages are Markdown in `docs/`; the [Docusaurus](https://docusaurus.io) site around them is in
`docs-site/`.

```sh
cd docs-site
npm ci
npm start              # live preview
npm run build          # fails on broken links
```

A push to `main` that touches either publishes the site.

## Releases

Every push runs the tests. A push to `main` also releases: the next version is worked out from the commit
messages (`fix:` patch, `feat:` minor), the image is scanned, pushed and signed, and the chart is published
to [charts.wenisch.tech](https://charts.wenisch.tech). The release commits the new version and
`CHANGELOG.md` back to `main`. A commit message containing `[skip ci]` runs nothing.

The pipeline needs the secret `GITHUBTOKEN`, with write access to `wenisch-tech/helm-charts`.
