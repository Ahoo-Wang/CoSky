---
title: Internals
description: How the repository is organized and tested, for those working on CoSky itself.
---

# Internals

For working on CoSky itself. [Architecture](./architecture.md) explains the system, the [design document](https://github.com/Ahoo-Wang/CoSky/blob/main/docs/architecture-redesign.md) the reasoning, and `CONTRIBUTING.md` how to send a change.

## Modules

| Module | Holds | Depends on |
|---|---|---|
| `api` | Protos, generated code, validation, errors, the OpenAPI document | Nothing |
| `store` | The Store interface, and an implementation in memory | `api` |
| `store-redis` | The Redis Store: the only module with Lua | `store` |
| `server` | gRPC, REST, the Watch cache, the reaper, auth, views | `api`, `store`, `store-redis` |
| `client` | Connections, Watch, leases, snapshots, load balancing. No Spring and no Redis. | `api` |
| `spring-boot-starter` | ConfigData loading, refresh, discovery, registry | `client` |
| `conformance-test` | The suites the Store and the protocol must pass | `store`, `client` |
| `cross-version-test` | Rolling-upgrade and cross-version client/server compatibility against the last release | `server`, `client` |
| `migration` | `cosky-migrate`. The only module that knows 6.x. | `api` |
| `examples` | A provider and a consumer, and the test that runs them | The starter |
| `dashboard` | The React frontend, with a build of its own | The REST API |
| `wiki` | This site | |

The modules that support the build and the tests sit in folders of their own, under the same Gradle paths: `platform/` holds `bom` and `dependencies`, and `testing/` holds `test`, `conformance-test`, `cross-version-test` and `code-coverage-report` (alongside standalone Docker failover measurement scripts in `testing/failover/`).

Two rules hold this together. Nothing but the server touches the Store, and clients never see Redis. And both protocols are one contract: REST is mapped from the same protos as gRPC.

## Building

```bash
./gradlew build
```

Building needs JDK 21, and the server's tests and `:server:run` need JDK 25, and Docker for the tests. Install both JDKs: Gradle does not download them. `./gradlew :server:run --args='--dev'` starts a server in memory.

The server bundles the Dashboard when `dashboard/dist` exists:

```bash
pnpm --dir dashboard install && pnpm --dir dashboard build
```

## Testing

| Level | Where | Against |
|---|---|---|
| Store conformance | `conformance-test`, run by `store` and `store-redis` | Memory, Redis, Redis Cluster, Redis Sentinel |
| Protocol conformance | `conformance-test`, run by `server` | The real services over gRPC |
| Parity of the protocols | `ProtocolParityTest` | The same request over gRPC and REST ends the same way |
| Faults | `FaultInjectionTest` | A real server behind Toxiproxy: partitions, slow links, a hung store |
| Failover and lost writes | `RedisStoreFailoverTest`, `RedisStoreClusterFailoverTest`, `RedisStoreSentinelFailoverTest`, `RedisStoreClusterNodeFailureTest`, `RefusedRotationTest` | Lost writes and timeline divergence, Redis Cluster and Sentinel master failovers, a down Cluster node without a replica, and a primary refusing writes under `min-replicas-to-write` |
| Cross-version | `testing/cross-version-test` (`./gradlew :cross-version-test:crossVersionTest`; excluded from `check`) | Two server versions on one Redis, the baseline release's client/starter/protocol suite against this server, and this client against the baseline image |
| End to end | `examples/e2e` | The server, a provider and a consumer as separate processes |
| TLS | `TlsEndToEndTest` | Both ports, with a generated certificate |
| Dashboard | `dashboard/tests/ui` | A mock answering as the server does |
| Dashboard against the image | `dashboard/tests/ui/real-backend.spec.ts` | The page the image hosts, on that image |
| Migration | `migration` | A real Redis, a 6.x server, and an 8.x server |

Aggregated coverage has a floor of 90% lines and 70% branches, enforced by `./gradlew check` (and `./gradlew build`). New behaviour should fail a test when you take it out, so try that.

Every pull request also runs:

- **Redis Compatibility**: `:store-redis:test` against `redis:7.0-alpine`, `redis:8.12-alpine`, and `valkey/valkey:8-alpine`.
- **8.x contract freeze checks** (required from `8.0.0-rc.1` onward, see `CONTRIBUTING.md`): **Proto Compatibility** (`:api:bufBreaking`), **ABI Compatibility** (`checkKotlinAbi` and `.github/scripts/api-only-grows.sh`), **REST Compatibility** (`oasdiff breaking`), and **Properties and Metrics Compatibility** (`.github/scripts/names-only-grow.sh`, backed by `ConfigurationMetadataTest` and `MetricsReferenceTest`).
- **Cross-Version Compatibility**: `:cross-version-test:crossVersionTest` against the published baseline release.
- **Image, Dashboard, and Kubernetes** (`Push Docker image`): Dashboard lint, build, unit tests and coverage, `k8s/` manifest validation, image smoke tests, deployment and rolling restart on a real k3s cluster, and `dashboard/tests/ui/real-backend.spec.ts` against the hosted image.
- **CodeQL**, **Codecov**, and (on `wiki/**` changes) the **Wiki** build, LLM index freshness check, and Mermaid validation.

## Lua

All of it is in `store-redis`. Each script keeps to one namespace's hash tag, and declares its keys. The layout is in the design's section on keys.

## Conventions

- Coroutines, carried by virtual threads. Reactor stays in the adapters, which Detekt enforces.
- Errors carry a stable reason, mapped to a gRPC code and an HTTP status in one place.
- A change to behaviour updates the design, and a decision gets a D-number in its table.
- Tests assert behaviour through public interfaces, against real dependencies where it matters.
