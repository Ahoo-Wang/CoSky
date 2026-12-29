# AGENTS.md

CoSky **8.x** is a lightweight control-plane server in front of Redis (not backward-compatible with 6.x). Clients speak
only the protocol (gRPC data plane, REST management plane, one `.proto` set) and never touch Redis.

- Design: `docs/architecture-redesign.md` — the spec. Code follows it; if it cannot, stop and raise it rather than
  deviating silently.
- Roadmap and release history: `docs/roadmap.md`. Contributing and release process: `CONTRIBUTING.md`.

## Non-Negotiable Invariants

- 🚫 Never let anything but `server` access the store; clients never talk to Redis.
- ⚠️ Ask before changing the protos, the Redis key layout (design §5.1) or the Lua scripts — they are the contract.
- ⚠️ **8.x compatibility freeze** (active since `8.0.0-rc.1`, see `CONTRIBUTING.md`): gRPC protos, REST OpenAPI, the
  public Kotlin API of `api`/`client`/`spring-boot-starter`, server/starter configuration properties, documented metrics
  and Redis data only grow — never remove, rename, renumber or change the meaning of published items within 8.x.
- ✅ Keep module dependencies acyclic; `api` depends on no other CoSky module.
- ✅ Always add Apache 2.0 license headers (`config/detekt/license.template`) to new source files, enforced by Detekt.
- ✅ Business failures are typed results or `CoSkyException` with an `ErrorReason`; exceptions are not control flow.
- ✅ Use `fluent-assert-core` (`import me.ahoo.test.asserts.assert`) for test assertions.
- ✅ Bug fixes come with a test that fails without the fix.

## Build, Test & Compatibility Checks

```bash
# Build all modules (CI mode fails on any style violation instead of auto-correcting)
CI=true ./gradlew build

# Check code style (Detekt), license headers, bufLint and the coverage floor
./gradlew check

# Run tests of one module
./gradlew :api:test

# Lint the protos (part of check)
./gradlew :api:bufLint

# Generate the OpenAPI document (api/build/openapi/cosky.yaml, part of assemble)
./gradlew :api:generateOpenApi

# Verify or update Kotlin ABI dumps (api/<module>.api for api, client, spring-boot-starter)
./gradlew checkKotlinAbi
./gradlew updateKotlinAbi

# Run cross-version tests against the published baseline release (needs Docker; not in check)
./gradlew :cross-version-test:crossVersionTest
```

### Slow CI & Freeze Checks (run before pushing contract changes)

CI runs these on pull requests (`.github/workflows/integration-test.yml`, `CONTRIBUTING.md`):

- **Proto Compatibility**: `.github/scripts/proto-only-grows.sh` (`./gradlew :api:bufBreaking` against PR base,
  `api/src/main/proto/buf.yaml` `FILE` rules).
- **ABI Compatibility**: `./gradlew checkKotlinAbi` + `.github/scripts/api-only-grows.sh` (fails if any line in
  `*/api/*.api` is removed or changed; commit `./gradlew updateKotlinAbi` when adding public API).
- **REST Compatibility**: `.github/scripts/rest-only-grows.sh` (`oasdiff breaking` on `api/build/openapi/cosky.yaml`).
- **Properties & Metrics Compatibility**: `.github/scripts/names-only-grow.sh` checks `server` and `spring-boot-starter`
  `spring-configuration-metadata.json` and the metrics table in `wiki/guide/deployment.md`. `ConfigurationMetadataTest`
  holds metadata to code and `wiki/guide/properties.md` (`wiki/zh/guide/properties.md`); `MetricsReferenceTest` holds
  the server to `wiki/guide/deployment.md` (`wiki/zh/guide/deployment.md`).
- **Redis & Cross-Version Compatibility**: `:store-redis:test` against `redis:7.0-alpine`, `redis:8.12-alpine` and
  `valkey/valkey:8-alpine`; `:cross-version-test:crossVersionTest` against the published baseline release.
- **Docker / k3s / Dashboard**: `.github/workflows/docker-deploy.yml` runs Dashboard lint/build/unit/coverage, k3s
  deployment and `dashboard/tests/ui/real-backend.spec.ts`.

## Testing

- **Framework**: JUnit 5 with `me.ahoo.test:fluent-assert-core` for assertions; `kotlinx-coroutines-test` for suspend
  code.
- **Redis**: integration tests use Testcontainers (no local Redis needed).
- **Coverage**: Jacoco aggregated in `testing/code-coverage-report/`; `check` fails below 90% line / 70% branch
  coverage. Generated code (`me.ahoo.cosky.api.v1`) and the conformance suites (`me.ahoo.cosky.test`) are excluded —
  never put production code in those packages.

## Project Structure & Where to Read First

Directories have no `cosky-` prefix; published artifacts do (`cosky-${project.name}`). The modules the product ships sit
at the root; those that support the build and the tests sit in `platform/` and `testing/`, under unchanged project paths
(`testing/test` is `:test`), mapped in `settings.gradle.kts`.

| Module / Path | Purpose | Read first |
|---|---|---|
| `api` | Protos (`cosky.v1`), generated messages and grpc-kotlin stubs, validation, error model, OpenAPI | `docs/architecture-redesign.md` §4 |
| `store` | Store SPI and in-memory implementation | `docs/architecture-redesign.md` §5.0 |
| `store-redis` | Redis Store (the only module with Lua) | `docs/architecture-redesign.md` §5.1–§5.3 |
| `server` | gRPC + REST server, Watch Cache, lease reaper, auth, views | `docs/architecture-redesign.md` §6–§7 |
| `client` | Coroutine client: Watch, leases, local snapshots, load balancing | `docs/architecture-redesign.md` §6.5, §7.5 |
| `spring-boot-starter` | ConfigData loading, refresh, Spring Cloud discovery and registry | `docs/architecture-redesign.md` §7.7 |
| `migration` | `cosky-migrate`: imports 6.x Configs for a whole cutover, the only module that knows 6.x keys (D33) | `docs/architecture-redesign.md` D33 |
| `examples` | A provider and a consumer on the starter; `e2e` runs them with the server as separate processes | — |
| `platform/bom`, `platform/dependencies` | Bill of Materials / version platform | — |
| `testing/test`, `testing/conformance-test`, `testing/code-coverage-report` | Shared test utilities, Store SPI & protocol conformance suites, Jacoco aggregation | — |
| `testing/cross-version-test` | The last release beside this tree, in its own CI job (`CONTRIBUTING.md`); not in `check`, not published | `CONTRIBUTING.md` |
| `buildSrc` | Build logic (OpenAPI generation) | — |
| `dashboard/` | React 19 frontend (separate build); the server image bundles `dashboard/dist` | `dashboard/CLAUDE.md` |
| `wiki/` | VitePress documentation site | `wiki/AGENTS.md` |

## Code Style

- **Language**: Kotlin (JVM 21 toolchain; the server runs on JDK 25 but compiles to Java 21 like everything else).
- **Virtual threads**: coroutines run on a virtual thread dispatcher in `server` and `client`; never `Dispatchers.IO`
  or a platform thread pool. In `client`, which may run on JDK 21–23, do not block inside `synchronized`. The one
  exception is the starter's refresher: Spring's `ContextRefresher.refresh` blocks inside `synchronized`, so it gets a
  platform thread of its own.
- **Async**: Kotlin coroutines (`suspend` / `Flow` / `StateFlow`) everywhere. Reactor is allowed only in `store-redis`,
  `spring-boot-starter` and `server` `..adapter..` packages — Detekt `ForbiddenImport` enforces it.
- **Style**: Detekt + ktlint formatting, 120 character lines; auto-corrects locally, fails CI on any violation.
- **Protos**: buf STANDARD rules (enum value prefixes, `Service` suffix); only `RPC_RESPONSE_STANDARD_NAME` is excepted.
- **Copyright header**: Apache 2.0 license header on all source files, enforced by Detekt.

## Git Workflow

- All 8.x work lands on `main`; **`v6`** maintains 6.x and takes bug fixes only (see `docs/roadmap.md` §4).
- Cut a short-lived branch per task/concern from the latest `main`; open one pull request into `main`, squash-merged
  after review and a passing CI; review fixes go on the same branch.
- Commits and pull request titles: Conventional Commits (`type(scope)!: summary`); the title drives labels and release
  notes.
- Releases: Semantic Versioning (`8.x` on `main`, see `CONTRIBUTING.md` for release steps and freeze rules).
