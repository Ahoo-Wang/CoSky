---
title: Configuration
description: Serve Spring properties from CoSky, refresh them live, and keep their revisions.
---

# Configuration

For application developers loading Spring Boot properties from CoSky and operators managing them: this page covers Config rules, `spring.config.import`, live refresh, revisions, rollback, and zip import and export.

A **Config** is a named document in a namespace: a name, a format and its content, up to 1 MiB.

| Field | Rules |
|---|---|
| Name | Letters, digits, `.`, `_`, `-` and `/`, up to 253 characters, with no leading or trailing `/`, no `//`, and no `.` or `..` segments. `shared/datasource.yaml` is one name. |
| Format | `YAML`, `JSON`, `PROPERTIES` or `TEXT`, declared with the Config. Only importing a zip file guesses it for new Configs, from the file extension (`.yaml`/`.yml`, `.json`, `.properties`, otherwise `TEXT`); overwriting an existing Config keeps its format and labels. |
| Content | UTF-8. The server keeps its SHA-256, which you can compare and cannot set. |

## Loading into Spring

```yaml
spring:
  config:
    import: "optional:cosky:order-service.yaml,cosky:shared/datasource.yaml"
cosky:
  endpoints: cosky.internal:9090
  token: ${COSKY_TOKEN}
  namespace: prod
```

- Only `default` exists at first. Create any other namespace before using it: `curl -X PUT localhost:8080/v1/namespaces/prod -H "Authorization: Bearer $COSKY_TOKEN" -H 'Content-Type: application/json' -d '{"namespace":{}}'`.
- `cosky:` without `optional:` fails the start when the Config cannot be loaded, including when no server can be reached and no snapshot holds it. When the server refuses, the start fails at once, and the log says why.
- YAML and JSON are parsed as YAML, and properties as properties. A TEXT Config becomes one property named after the Config.
- [`cosky.config.load-timeout`](./properties.md#spring-boot-starter) (5 seconds) limits how long an import waits for the server. See [Configuration Properties](./properties.md#spring-boot-starter) for every starter setting.
- An import connects with what is known of `cosky.*` when its document is read, so keep these settings in the same document or in the environment. See [Settings by profile](#settings-by-profile).

### Settings by profile

Spring loads the imports of a document before it knows the active profiles. Where profiles use different namespaces or servers, give each its own import:

```yaml
spring:
  config:
    activate.on-profile: dev
    import: "cosky:order-service.yaml"
cosky:
  endpoints: cosky.dev:9090
  namespace: dev
---
spring:
  config:
    activate.on-profile: prod
    import: "cosky:order-service.yaml"
cosky:
  endpoints: cosky.internal:9090
  namespace: prod
```

Or set them in the environment, as `COSKY_ENDPOINTS` and `COSKY_NAMESPACE`, with one import for all profiles.

- **An import in the shared document, `cosky.namespace` or `cosky.endpoints` in that of a profile:** the Config is loaded from the shared place before the profile's is known. The application does not start, and says so, rather than run on the Configs of another environment. Up to 8.0.1 it started with them.
- **An import in `application.yaml`, the settings in `application-prod.yaml`:** Spring reads the latter afterwards, so they do not reach the import, nor the connection it made, which discovery and registration use as well. The application logs a warning when it starts.

## Live refresh

With `spring-cloud-context` on the classpath, a change to an imported Config publishes a Spring Cloud `RefreshEvent`, so beans in `@RefreshScope` and `@ConfigurationProperties` beans see it. This holds for a Config that did not exist at start as well. Turn it off with `cosky.config.refresh.enabled: false`.

The application compares against what it loaded, so a change made between loading and watching still counts.

When an `optional:` Config is deleted, its values leave the application on that refresh. A required one keeps its last values and logs a warning, because there is nothing to fall back on, and picks up again when the Config comes back. This also holds for an application starting from a [snapshot](./sdk.md#snapshots) that the server no longer agrees with: it starts with what the snapshot holds, then follows the server once connected.

A Config that only another Config's `spring.config.import` names leaves the application on the first refresh that succeeds after that import is removed, unless another import still names it, and the application stops watching it. That holds for a refresh the application makes itself with `ContextRefresher.refresh()` as well.

## Writing

Use the [Dashboard](./dashboard.md) or the [REST API](./rest-api.md). A write replaces the whole Config:

```bash
curl -X PUT localhost:8080/v1/namespaces/prod/configs/shared%2Fdatasource.yaml \
  -H "Authorization: Bearer $COSKY_TOKEN" \
  -H 'Content-Type: application/json' \
  -H 'If-Match: "42"' \
  -d '{"config":{"format":"CONFIG_FORMAT_YAML","content":"url: jdbc:mysql://db/orders"}}'
```

| Header | Means |
|---|---|
| `If-Match: "42"` | Only if it is still at revision 42. Otherwise `409`, and nothing changes. |
| `If-None-Match: *` | Only if it does not exist. |
| Neither | Write regardless. |

The Dashboard always sends the first two, so nobody overwrites a change they did not see. Writing the same content changes nothing: there is no new revision and no event, and the answer carries the revision the Config already has.

A `/` in a name is encoded as `%2F` in the path, because a name is one path segment.

## History and rollback

Each Config keeps its last 20 revisions, newest first:

```bash
curl localhost:8080/v1/namespaces/prod/configs/app.yaml/history \
  -H "Authorization: Bearer $COSKY_TOKEN"
```

Rolling back writes the content of an earlier revision as a new one, so the history only grows:

```bash
curl -X POST localhost:8080/v1/namespaces/prod/configs/app.yaml:rollback \
  -H "Authorization: Bearer $COSKY_TOKEN" \
  -H 'Content-Type: application/json' -d '{"toRevision":"41"}'
```

A deleted Config keeps its history until it is created again or its namespace is deleted, and a rollback brings it back.

## Import and export

A zip file moves many Configs at once. Each entry path is a Config name, and its extension decides the format for new Configs.

```bash
curl -o configs.zip localhost:8080/v1/namespaces/prod/configs:export \
  -H "Authorization: Bearer $COSKY_TOKEN"
```

```bash
curl -X POST localhost:8080/v1/namespaces/staging/configs:import \
  -H "Authorization: Bearer $COSKY_TOKEN" \
  --data-binary @configs.zip
```

An import overwrites Configs of the same name (keeping their existing format and labels), holds at most 10,000 entries, and is capped at the [archive size limit](./properties.md#fixed-limits) (64 MiB). A directory in the archive is skipped, and must be empty.

## Keeping secrets

Config content is not encrypted, on the server or in the [snapshots](./sdk.md#snapshots) clients keep on disk. Turn snapshots of Configs off with `cosky.snapshot.include-config: false`, and keep real secrets in a system made for them.
