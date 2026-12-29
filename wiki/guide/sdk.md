---
title: Using the SDK
description: The Kotlin client without Spring, its snapshots and connection states, and clients for other languages.
---

# Using the SDK

For Kotlin developers integrating CoSky without Spring, and engineers connecting from other languages: `cosky-client` is a coroutine client with no dependency on Spring or Redis. The starter is built on it. It needs JDK 21 or later.

```kotlin
implementation("me.ahoo.cosky:cosky-client:8.0.2")
```

```kotlin
val client = CoSkyClient(
    CoSkyClientOptions(listOf("cosky-0.internal:9090", "cosky-1.internal:9090")) {
        token = System.getenv("COSKY_TOKEN")
        clientName = "order-service"
    },
)
val prod = client.namespace("prod")
```

`COSKY_TOKEN` is the application's own token: [Security](./security.md#a-token-for-an-application) shows how to make one. `tokenFile` reads it from a file instead, again once the file changes, so that a token rotated on disk needs no restart. Every setting but the endpoints goes in the block, and `CoSkyClientOptions.Builder` lists them with their defaults.

## Reading Configs

```kotlin
// Once, waiting for the first view.
val config: Resource? = prod.configs.load("order-service.yaml")

// Always current, from memory.
val current: StateFlow<Resource?> = prod.configs.watch("order-service.yaml")
current.collect { apply(it?.config?.content) }
```

`load` throws a `CoSkyException` when the server refuses the watch, such as for lack of permission or because the namespace does not exist, unless a snapshot knows better. The watch keeps trying, so a later `load` works once that changes.

## Finding instances

```kotlin
// Once, waiting for the first view.
val current: List<Resource> = prod.instances.load("payment")

// Always current, from memory.
val instances: StateFlow<List<Resource>> = prod.instances.watch("payment")
val services: Set<String> = prod.instances.services()

val balancer = prod.loadBalancer("payment")
val chosen: Resource? = balancer.choose()
```

`choose()` picks at random in proportion to weight, allocates nothing and does not suspend. It returns `null` when no instance can be chosen. `RoundRobinLoadBalancer(instances)` is also available when you want round-robin across instances with positive weight.

## Registering

```kotlin
val registration = prod.instances.register(
    service = "order-service",
    endpoint = endpoint {
        scheme = "http"
        host = "10.0.0.7"
        port = 8080
    },
    metadata = mapOf("zone" to "az1"),
    weight = 2,
)
// ...
registration.close()
```

The client keeps the lease alive, and registers everything again if the lease is lost. Closing the last registration ends the lease.

Registering a name again replaces its registration, and the new handle is the one that closes it. Closing a handle again, or one whose name was registered again since, does nothing. A close that fails, as when no server answers, leaves the instance registered and renewed, and can be tried again.

## Errors

Reads, such as `load`, throw a `CoSkyException`, whose `reason` says why. `register` and `close` are writes, and throw gRPC's `StatusException` with the status the server answered, such as `UNAUTHENTICATED` without a valid token or `PERMISSION_DENIED` without a role that may register the service. Registering does not fail while no server answers: it goes out once one does. `CoSkyException.from(e)` gives the reason, as a `CoSkyException`, when the server sent one, and `null` otherwise:

```kotlin
try {
    prod.instances.register(service = "order-service", endpoint = endpoint)
} catch (e: StatusException) {
    if (CoSkyException.from(e)?.reason != ErrorReason.ERROR_REASON_PERMISSION_DENIED) throw e
    log.error("The token's account may not register order-service.")
}
```

## Closing

`client.close()` revokes its leases within 3 seconds. After that the server expires them.

## Connection states

`client.connectionState` is a `StateFlow`:

| State | Means |
|---|---|
| `CONNECTING` | No server has answered yet. |
| `SYNCED` | Following a server. |
| `DEGRADED` | Not connected: serving what is known, from memory or a snapshot. |
| `CLOSED` | Closed. |

Reconnecting backs off from 100 ms to 10 seconds with jitter, moving through the endpoints in turn. Each time it opens a new connection, to the next endpoint or, with a single one such as a Kubernetes Service, to that one again: a replica that cannot serve, being behind or cut off from Redis, ends the stream for the client to go elsewhere, and only a new connection can reach another replica.

## Snapshots

The client writes its views to `~/.cosky` (`snapshotDir`, or `cosky.snapshot.dir` with the starter) and starts from them after a restart, in `DEGRADED`, until it reaches a server. Each watch waits up to a second in total for the server to answer (stopping sooner if the stream fails), so that a server that is there wins over a snapshot that is out of date, or from another server at the same address; once that wait ends, `load` reads the snapshot at once. This helps a process restarting on the same disk. In Kubernetes it takes a persistent volume. Where the default directory cannot be written, as for a container user without a home, snapshots are off, which the client says once at info level; an explicitly set `snapshotDir` that cannot be written logs a warning once and keeps serving from memory.

Snapshots are not encrypted. The directory is `0700` and the files `0600`; a file system without POSIX permissions, as on Windows, gives them those of the directory they are in, which in the user's home are the user's own. `snapshotIncludeConfig = false` keeps Config contents off the disk, and `snapshotDir = null` turns snapshots off.

## TLS

```kotlin
CoSkyClientOptions(listOf("cosky.internal:9090")) {
    tls = true
    tlsTrustedCertificates = Path.of("/etc/cosky/ca.pem") // for a private CA
}
```

See [Security](./security.md#tls). The client's channel runs over Java's NIO. For anything else, `channelFactory` builds the gRPC channel yourself.

## Writing

The client reads, registers and renews. To manage resources from code, use the generated gRPC stubs in `cosky-api`:

```kotlin
val resources = ResourceServiceGrpcKt.ResourceServiceCoroutineStub(channel)
resources.put(putRequest { resource = /* ... */ })
```

## Java

`cosky-client` exposes coroutines, which are awkward from Java. A Java facade is planned for 8.1. Until then, Java applications use the Spring Boot starter, which needs no Kotlin in your code.

## Other languages

Nothing in the client is privileged: everything goes through the public protocol. The protos are in [`api/src/main/proto`](https://github.com/Ahoo-Wang/CoSky/tree/main/api/src/main/proto), and `./gradlew :api:generateOpenApi` writes the OpenAPI document to `api/build/openapi/cosky.yaml`. A conforming client has to follow what the [design](https://github.com/Ahoo-Wang/CoSky/blob/main/docs/architecture-redesign.md) says about Watch positions and lease renewal, and [`testing/conformance-test`](https://github.com/Ahoo-Wang/CoSky/tree/main/testing/conformance-test) holds the suite the Kotlin client passes.
