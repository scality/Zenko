# Zenko

**Scality's open-source multi-cloud data controller** — a Kubernetes-based deployment of the Zenko stack. The actual service implementations (cloudserver, backbeat, vault2, sorbet, scuba, s3utils, pensieve-api, kafka-cleaner, drctl, zenko-operator) live in separate repos; this repo packages, versions, integration-tests, and releases them together.

## What lives here

- `solution/deps.yaml`, `solution-base/deps.yaml` — image/registry/tag manifests for every Zenko component
- `solution/zenkoversion.yaml` — `ZenkoVersion` CR template (dashboards, policies, feature flags, capabilities, location types)
- `solution/kafka/Dockerfile`, `solution/kafka-connect/Dockerfile` — Scality-built Kafka + Kafka Connect images
- `solution/kafka-connect/mongo-kafka/` — MongoDB Kafka connector, vendored from `mongodb/mongo-kafka` via `git subtree` with our changes on top, built from source into the Kafka Connect image
- `solution-base/mongodb/` — MongoDB Helm charts and patches
- `solution-base/images/` — Scality-built MongoDB images (`mongodb-sharded`, `mongodb-exporter`, `os-shell`) vendored from `bitnami/containers` via `git subtree`; upstream refs are SHA-pinned in its `Makefile`
- `tests/functional/ctst/` — TypeScript Cucumber end-to-end tests
- `tests/workflows/` — TypeScript Jest tests for CI tooling
- `tests/zenko_tests/` — Python + Node.js integration tests
- `monitoring/` — Prometheus rules, Grafana dashboards
- `.github/workflows/` — CI pipelines (`end2end`, `release`, `review`, `alerts`)
- `package.json`, `eslint.config.mjs`, `prettier.config.cjs` — ESLint and Prettier for the whole repository, run from the root (`yarn lint`, `yarn prettier:check`)

## Toolchains

Multiple runtimes in play — check the specific subproject's Dockerfile / workflow for the authoritative version:

- Node.js — ctst uses node 24 (set via `actions/setup-node` in `.github/workflows/end2end.yaml`); `end2end.yaml` jobs use node 22, and 24 for different tasks
- Python — `tests/zenko_tests/` targets Python 3
- Kafka images — apache kafka distro on `eclipse-temurin` JRE 21 (`solution/kafka/Dockerfile`)

## PR review

Review criteria for this repo live in [.github/copilot-instructions.md](.github/copilot-instructions.md). The CI review workflow ([.github/workflows/review.yaml](.github/workflows/review.yaml)) loads them automatically via the `scality/agent-hub` plugin marketplace.
