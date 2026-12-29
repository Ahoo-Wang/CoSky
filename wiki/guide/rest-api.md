---
title: REST API
description: The endpoints of the REST API and the conventions they share.
---

# REST API

For operators, automation scripts, and non-JVM clients managing CoSky over HTTP: the management API runs on port 8080. Its OpenAPI 3.1 document has the same schemas as gRPC, since both come from one set of protos. A server serves it at `/v3/api-docs` (`/v3/api-docs.yaml` as YAML), and shows it in Swagger UI at `/swagger-ui.html`, where **Authorize** takes a token. `./gradlew :api:generateOpenApi` writes it to `api/build/openapi/cosky.yaml`, with the item schema of the Watch's event stream as well, which the server's copy leaves out.

## Conventions

**Authentication**: `Authorization: Bearer <token>`, on everything except `GET /v1/auth/config` and [Actuator](./security.md#what-is-not-protected).

**Resources** have shared metadata and one kind-specific spec, in proto3 JSON. Empty fields are left out, and 64-bit numbers such as revisions are strings.

```json
{
  "meta": {
    "namespace": "prod",
    "name": "app.yaml",
    "revision": "42",
    "createRevision": "7",
    "updatedAt": "2026-08-18T01:00:00Z",
    "updatedBy": "serviceaccount:admin"
  },
  "config": {"format": "CONFIG_FORMAT_YAML", "content": "a: 1", "sha256": "..."}
}
```

**Names**: `{name}` is one path segment, so a `/` in a Config name is sent as `%2F`.

**Writes** replace the whole object, and read-only fields are ignored. A body may leave out `meta.namespace` and `meta.name`, but not name another place than the path. A member the object does not have is refused with `400` rather than dropped: a misspelt `lables` would otherwise clear the labels.

| Header | Means |
|---|---|
| `If-Match: "42"` | Only if it is still at revision 42 |
| `If-None-Match: *` | Only if it does not exist. It takes nothing but `*`, and not together with `If-Match` |

A write whose condition fails answers `409` `REVISION_CONFLICT`, not the `412` of RFC 9110, as Kubernetes does: it is a conflict of revisions, with the same reason and the same detail as over gRPC.

`GET`, `PUT`, and `:rollback` return the revision as `ETag`. A `PUT` of what is already there creates no revision (`changed` is `false`, omitted in proto3 JSON); its `revision` and `ETag` are those the object already has, good for the next `If-Match`. A `DELETE` of what is not there has `deleted` `false` (omitted in proto3 JSON), with the namespace's revision. Either answer's `revision` is good for `minRevision`.

**Lists** come in pages: pass `nextPageToken` as `pageToken` until it is empty. `pageSize` is 500 by default and 1000 at most, and a page can hold fewer when the objects are large. The response's `revision` and `epoch` let you start a Watch from where the list ended.

**Reading your own writes**: a replica may be slightly behind. `?minRevision=42` waits until it has reached that revision, and answers `504` after 3 seconds.

**Violations** in a `400` name the field as gRPC does, by its proto path in the request: a parameter or header by the field it sets (`pageSize` is `page_size`, `pageToken` is `page_token`, `labelSelector` is `label_selector`, `minRevision` is `min_revision`, `If-Match` and `If-None-Match` are `expected_revision`, `toRevision` is `to_revision`, `expiresAt` is `expires_at`, the Watch's `kind` and `fromRevision` are `create.kind` and `create.from_revision`), and a body by the field it carries: `resource` for a `PUT`, and the path of a member it does not have, such as `resource.meta.lables`. Validation stops at 1,000 violations.

**A body** may take 12 MiB, what the largest object takes in JSON with every character escaped, and an archive to import 64 MiB (at most 10,000 Configs, with empty directory entries only). A larger one is refused with `400`, a `VIOLATION_CODE_TOO_LONG` on the field the body carries, before the server reads the rest of it. Within that size, a body that is not an archive may hold 200,000 JSON tokens, counting each name, each value and both ends of each object and array; more are refused with `VIOLATION_CODE_TOO_MANY`. A write you have no permission for (`PUT`, `:rollback`, `:import`, or creating a token) is refused by its path with `403`, and audited, before its body is read; for an Instance, whose service lives in the body, this checks whether you may write Instances in that namespace at all.

**Errors** are problem details ([RFC 9457](https://www.rfc-editor.org/rfc/rfc9457)), as `application/problem+json`. Beside `type`, `title`, `status`, `detail` and `instance`, `code` is the gRPC status, and `reason` the reason, which does not change between versions. Some reasons add a member that says more. `type` leads to the reason's row below.

```json
{
  "type": "https://cosky.ahoo.me/guide/rest-api#revision-conflict",
  "title": "Revision conflict",
  "status": 409,
  "detail": "KIND_CONFIG prod/app.yaml: expected revision 42, current revision 43.",
  "instance": "/v1/namespaces/prod/configs/app.yaml",
  "code": "ABORTED",
  "reason": "ERROR_REASON_REVISION_CONFLICT",
  "revisionConflict": {
    "key": {"namespace": "prod", "kind": "KIND_CONFIG", "name": "app.yaml"},
    "expectedRevision": "42",
    "currentRevision": "43"
  }
}
```

| Reason | HTTP | More |
|---|---|---|
| <a id="resource-not-found"></a>`RESOURCE_NOT_FOUND` | 404 | `resourceNotFound`: the key |
| <a id="namespace-not-found"></a>`NAMESPACE_NOT_FOUND` | 404 | `namespace` |
| <a id="invalid-argument"></a>`INVALID_ARGUMENT` | 400 | `badRequest`: the violations |
| <a id="unauthenticated"></a>`UNAUTHENTICATED` | 401 |  |
| <a id="permission-denied"></a>`PERMISSION_DENIED` | 403 |  |
| <a id="revision-conflict"></a>`REVISION_CONFLICT` | 409 | `revisionConflict`: the key, the expected and the current revision |
| <a id="namespace-not-empty"></a>`NAMESPACE_NOT_EMPTY` | 409 | `namespace` |
| <a id="lease-not-found"></a>`LEASE_NOT_FOUND` | 412 | `leaseNotFound`: the namespace and lease ID |
| <a id="watch-quota-exceeded"></a>`WATCH_QUOTA_EXCEEDED` | 429 | `watchQuotaExceeded`: the limit |
| <a id="store-unavailable"></a>`STORE_UNAVAILABLE` | 503 | The store cannot be reached |
| <a id="identity-provider-unavailable"></a>`IDENTITY_PROVIDER_UNAVAILABLE` | 503 | The OIDC provider or its keys cannot be reached; the token may be fine |
| <a id="replica-not-ready"></a>`REPLICA_NOT_READY` | 503 | `namespace`: this server is still loading it, or is behind; another may answer |
| <a id="revision-regression"></a>`REVISION_REGRESSION` | 503 | `namespace` |
| <a id="min-revision-timeout"></a>`MIN_REVISION_TIMEOUT` | 504 | `namespace` |

Failures that are not CoSky's own, such as a path that does not exist, are problem details too, of the type `about:blank`, without `code` or `reason`.

## Endpoints

### Configs

| Method | Path | |
|---|---|---|
| GET | `/v1/namespaces/{ns}/configs` | List. `?labelSelector=a%3D1&labelSelector=b%3D2`: one `key=value` to each, all of which must match. Nothing is split at commas, which a value may hold |
| GET, PUT, DELETE | `/v1/namespaces/{ns}/configs/{name}` | |
| GET | `/v1/namespaces/{ns}/configs/{name}/history` | Newest first. `?limit=` is the most revisions over all pages together, and `?pageToken=` the next page |
| POST | `/v1/namespaces/{ns}/configs/{name}:rollback` | `{"toRevision": "41"}`. Writes that content as a new revision, and brings back a deleted Config; also accepts `If-Match` and `If-None-Match`. A revision the history does not hold is a `400` on `to_revision`. |
| POST | `/v1/namespaces/{ns}/configs:import` | An `application/zip` archive as the body (up to 64 MiB and 10,000 UTF-8 Configs; directory entries must be empty). Each entry path is a Config name; for new Configs, format follows the extension (`.yaml`/`.yml`, `.properties`, `.json`, else `TEXT`), while overwriting an existing Config keeps its format and labels |
| GET | `/v1/namespaces/{ns}/configs:export` | A zip file |

### Instances

| Method | Path | |
|---|---|---|
| GET | `/v1/namespaces/{ns}/instances` | List. `?service=order&labelSelector=zone%3Deast` |
| GET, PUT, DELETE | `/v1/namespaces/{ns}/instances/{name}` | Without `meta.lease`, it stays until deleted. The service cannot change |

Leases are gRPC only: applications use the [client](./sdk.md).

### Watch

`GET /v1/namespaces/{ns}/watch?kind=KIND_CONFIG&name=&service=&fromRevision=&fromEpoch=`

`kind` takes the enum names. `fromEpoch` is required whenever `fromRevision` is positive. Namespaces, ServiceAccounts, Roles and RoleBindings are watched in `_system`: `/v1/namespaces/_system/watch?kind=KIND_ROLE`.

Server-sent events, one proto3 JSON `WatchResponse` (`watchId` always `0`) per `data:` line:

| Message | Means |
|---|---|
| `snapshot` | The current state, when `fromRevision` is 0. Holds the `epoch` to resume with. |
| `events` | One revision's changes |
| `progress` | A bookmark, sent every 10 seconds while idle, and once when a resumed watch catches up |
| `positionGone` | Your position is no longer valid, and the stream ends: start over without one. It holds the `earliestRevision` and `epoch` there are now, and the `reason`: `GONE_REASON_COMPACTED` (older than the window), `GONE_REASON_SLOW` (fell out of it), `GONE_REASON_EPOCH` (another timeline), `GONE_REASON_REGRESSION` (a lost one) or `GONE_REASON_PERMISSION` (what you may see changed). Start over whatever the reason, also for one added later |
| `canceled` | The stream ends, for the reason given |

Large snapshots and revisions span several messages, marked by `more`. An `EventSource` cannot send a token: use `fetch` with a stream reader, as the Dashboard does.

### Views

Computed from the server's memory, read-only. Services and the topology come in pages like lists, by `pageSize` and `pageToken`; without `pageSize` everything comes in as few pages as the size limit allows, usually one.

| Path | |
|---|---|
| `/v1/namespaces/{ns}/views/services` | Services and their instance counts |
| `/v1/namespaces/{ns}/views/topology` | Who consumes whom |
| `/v1/namespaces/{ns}/views/stats` | Counts of services, instances and Configs |

### Global objects

| Method | Path | |
|---|---|---|
| GET | `/v1/namespaces` | |
| GET, PUT, DELETE | `/v1/namespaces/{name}` | The smallest body is `{"namespace":{}}`. Only an empty namespace can be deleted. While a deletion is under way, `namespace.terminating` is `true`, `namespace.terminatingEpoch` names the namespace it is for, and a write gets `404`. A deletion that finds the namespace created again meanwhile stops with `409` and changes nothing. |
| GET | `/v1/serviceaccounts` | |
| GET, PUT, DELETE | `/v1/serviceaccounts/{name}` | The smallest body is `{"serviceAccount":{}}`. `tokens` and server-managed namespace-account labels (`cosky.namespace`, `cosky.generation`) in the body are ignored on `PUT`. |
| POST | `/v1/serviceaccounts/{name}/tokens` | Returns the plaintext once, with the account's new `revision`. `{"expiresAt": "..."}` is optional. |
| DELETE | `/v1/serviceaccounts/{name}/tokens/{tokenId}` | Answers `{"revision", "deleted"}`; when the account holds no such token, `deleted` is `false` (omitted in proto3 JSON), not an error. Both token calls take `If-Match` (not `If-None-Match`) with the account's revision. |
| GET | `/v1/roles` | |
| GET, PUT, DELETE | `/v1/roles/{name}` | |
| GET | `/v1/rolebindings` | |
| GET, PUT, DELETE | `/v1/rolebindings/{name}` | Server-managed namespace-account labels (`cosky.namespace`, `cosky.generation`) in the body are ignored on `PUT`. |

### Identity

| Path | |
|---|---|
| `/v1/me` | Who you are, and your effective rules |
| `/v1/auth/config` | How people sign in. Needs no token and holds public values only. |

### Operations

| Path | |
|---|---|
| `/actuator/health/liveness`, `/actuator/health/readiness` | Probes |
| `/actuator/prometheus` | [Metrics](./deployment.md#observability) |
