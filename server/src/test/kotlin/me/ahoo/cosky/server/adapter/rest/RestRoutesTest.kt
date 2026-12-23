/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *      http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package me.ahoo.cosky.server.adapter.rest

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import me.ahoo.cosky.api.VirtualThreads
import me.ahoo.cosky.api.v1.Subject
import me.ahoo.cosky.api.v1.TokenRef
import me.ahoo.cosky.api.v1.objectMeta
import me.ahoo.cosky.api.v1.resource
import me.ahoo.cosky.api.v1.roleBindingSpec
import me.ahoo.cosky.api.v1.serviceAccountSpec
import me.ahoo.cosky.api.validation.NamingRules
import me.ahoo.cosky.server.CoSkyProperties
import me.ahoo.cosky.server.audit.AuditLogger
import me.ahoo.cosky.server.auth.AccessControl
import me.ahoo.cosky.server.auth.Authorizer
import me.ahoo.cosky.server.auth.TokenService
import me.ahoo.cosky.server.auth.Tokens
import me.ahoo.cosky.server.observe.CoSkyMetrics
import me.ahoo.cosky.server.resource.ResourceService
import me.ahoo.cosky.server.view.ViewService
import me.ahoo.cosky.server.watch.WatchCache
import me.ahoo.cosky.server.watch.WatchService
import me.ahoo.cosky.store.ApplyResult
import me.ahoo.cosky.store.Mutation
import me.ahoo.cosky.store.Store
import me.ahoo.cosky.store.StoreUnavailableException
import me.ahoo.cosky.store.memory.MemoryStore
import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import org.springframework.http.MediaType
import org.springframework.test.web.reactive.server.WebTestClient
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.URI
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlin.time.Duration.Companion.seconds

class RestRoutesTest {
    private val store = MemoryStore()
    private val scope = CoroutineScope(SupervisorJob() + VirtualThreads.dispatcher)
    private val caches = WatchCache(store, 64, scope)
    private val access = AccessControl(caches)
    private val adminToken = Tokens.generate()

    private fun client(
        authenticated: Boolean = false,
        oidc: CoSkyProperties.Oidc = CoSkyProperties.Oidc(),
        resourceStore: Store = store,
        metrics: CoSkyMetrics = CoSkyMetrics(),
    ): WebTestClient {
        val authorizer: Authorizer = if (authenticated) access else Authorizer.ALLOW_ALL
        val routes = RestRoutes(
            ResourceService(resourceStore, caches, authorizer = authorizer),
            ViewService(store, caches, authorizer),
            TokenService(store, caches, authorizer),
            WatchService(caches, CoSkyProperties(), authorizer),
            access.takeIf { authenticated },
            AuditLogger(),
            oidc,
            metrics,
        ).routes()
        return WebTestClient.bindToRouterFunction(routes).build()
    }

    @BeforeEach
    fun start(): Unit = runBlocking {
        store.createNamespace(NamingRules.SYSTEM_NAMESPACE)
        store.createNamespace(NAMESPACE)
    }

    @AfterEach
    fun stop() {
        scope.cancel()
    }

    private val config = """{"config":{"format":"CONFIG_FORMAT_TEXT","content":"a"}}"""

    private fun WebTestClient.putConfig(name: String, body: String = config) = put()
        .uri(URI("/v1/namespaces/$NAMESPACE/configs/$name"))
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(body)
        .exchange()

    private fun WebTestClient.ResponseSpec.json(): JsonObject =
        JsonParser.parseString(expectBody(String::class.java).returnResult().responseBody).asJsonObject

    private fun WebTestClient.ResponseSpec.reason(): String =
        json()["reason"].asString

    /** The fields of a 400's violations, with their codes. */
    private fun WebTestClient.ResponseSpec.violations(): List<Pair<String, String>> =
        expectStatus().isBadRequest.json().getAsJsonObject("badRequest").getAsJsonArray("violations").map {
            it.asJsonObject["field"].asString to it.asJsonObject["code"].asString
        }

    private fun revisionOf(put: WebTestClient.ResponseSpec): Long = put.expectStatus().isOk.json()["revision"].asLong

    private fun get(client: WebTestClient, name: String, revision: Long) =
        client.get().uri(URI("/v1/namespaces/$NAMESPACE/configs/$name?minRevision=$revision")).exchange()

    @Test
    fun `an object comes back as it was put, with its revision as the entity tag`() {
        val client = client()
        val revision = revisionOf(client.putConfig("a"))
        val body = get(client, "a", revision)
            .expectStatus().isOk
            .expectHeader().valueEquals("ETag", "\"$revision\"")
            .json()
        body.getAsJsonObject("config")["content"].asString.assert().isEqualTo("a")
        body.getAsJsonObject("meta")["name"].asString.assert().isEqualTo("a")
    }

    @Test
    fun `a name in the path may hold an encoded slash`() {
        val client = client()
        val revision = revisionOf(client.putConfig("shared%2Fdb.yaml"))
        get(client, "shared%2Fdb.yaml", revision).expectStatus().isOk.json()
            .getAsJsonObject("meta")["name"].asString.assert().isEqualTo("shared/db.yaml")
    }

    @Test
    fun `if-none-match creates only, and if-match compares`() {
        val client = client()
        val uri = "/v1/namespaces/$NAMESPACE/configs/a"
        val body = config
        fun put(header: String, value: String) = client.put().uri(uri)
            .contentType(MediaType.APPLICATION_JSON).header(header, value).bodyValue(body).exchange()
        val revision = revisionOf(put("If-None-Match", "*"))
        put("If-None-Match", "*").expectStatus().isEqualTo(409).reason().assert()
            .isEqualTo("ERROR_REASON_REVISION_CONFLICT")
        put("If-Match", "\"${revision + 1}\"").expectStatus().isEqualTo(409)
        put("If-Match", "nonsense").violations().assert().containsExactly("expected_revision" to INVALID_FORMAT)
        client.delete().uri(uri).header("If-Match", "\"$revision\"").exchange().expectStatus().isOk
    }

    @Test
    fun `lists filter and page`() {
        val client = client()
        client.putConfig(
            "a",
            """{"meta":{"labels":{"team":"x"}},"config":{"format":"CONFIG_FORMAT_TEXT","content":"a"}}"""
        )
        val revision = revisionOf(client.putConfig("b"))
        val uri = "/v1/namespaces/$NAMESPACE/configs?minRevision=$revision"
        val page = client.get().uri("$uri&pageSize=1").exchange().expectStatus().isOk.json()
        page.getAsJsonArray("items").size().assert().isEqualTo(1)
        val token = page["nextPageToken"].asString
        client.get().uri("$uri&pageToken=$token").exchange().expectStatus().isOk.json()
            .getAsJsonArray("items").first().asJsonObject.getAsJsonObject("meta")["name"].asString
            .assert().isEqualTo("b")
        client.get().uri("$uri&labelSelector=team=x").exchange().expectStatus().isOk.json()
            .getAsJsonArray("items").size().assert().isEqualTo(1)
        client.get().uri("$uri&labelSelector=nonsense").exchange()
            .violations().assert().containsExactly("label_selector" to INVALID_FORMAT)
        client.get().uri("$uri&pageSize=lots").exchange()
            .violations().assert().containsExactly("page_size" to INVALID_FORMAT)
        client.get().uri("/v1/namespaces/$NAMESPACE/configs/a?minRevision=lots").exchange()
            .violations().assert().containsExactly("min_revision" to INVALID_FORMAT)
    }

    @Test
    fun `a number beyond 32 bits is refused, rather than cut down to one that passes`() {
        val client = client()
        client.putConfig("a")
        listOf(
            "configs?pageSize=4294967297" to "page_size",
            "configs?pageSize=-4294967295" to "page_size",
            "configs/a/history?limit=4294967297" to "limit",
            "configs/a/history?limit=-4294967295" to "limit",
            "views/services?pageSize=4294967297" to "page_size",
        ).forEach { (path, field) ->
            client.get().uri("/v1/namespaces/$NAMESPACE/$path").exchange()
                .violations().assert().containsExactly(field to OUT_OF_RANGE)
        }
    }

    @Test
    fun `an unknown object is 404 and a stale read is 504`() {
        val client = client()
        get(client, "missing", 0).expectStatus().isNotFound.reason().assert()
            .isEqualTo("ERROR_REASON_RESOURCE_NOT_FOUND")
        val short = RestRoutes(
            ResourceService(store, caches, minRevisionTimeout = kotlin.time.Duration.ZERO),
            ViewService(store, caches),
            TokenService(store, caches),
            WatchService(caches, CoSkyProperties()),
            null,
            AuditLogger(),
        ).routes()
        client.putConfig("a").expectStatus().isOk
        get(WebTestClient.bindToRouterFunction(short).build(), "a", 99).expectStatus().isEqualTo(504)
    }

    @Test
    fun `a body of more values than any object needs is refused before they are held in memory`() {
        val rules = "{},".repeat(VALUES)
        client().put().uri("/v1/roles/x").contentType(MediaType.APPLICATION_JSON)
            .bodyValue("""{"role":{"rules":[$rules{}]}}""").exchange()
            .violations().assert().containsExactly("resource" to "VIOLATION_CODE_TOO_MANY")
        // One long text is one value.
        client().putConfig("long", """{"config":{"format":"CONFIG_FORMAT_TEXT","content":"$rules"}}""")
            .expectStatus().isOk
    }

    private fun WebTestClient.rollback(name: String, toRevision: Long) = post()
        .uri("/v1/namespaces/$NAMESPACE/configs/$name:rollback")
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue("""{"toRevision":"$toRevision"}""")
        .exchange()

    @Test
    fun `a rollback restores an earlier revision, even after a delete`() {
        val client = client()
        val first = revisionOf(client.putConfig("a"))
        client.putConfig("a", """{"config":{"format":"CONFIG_FORMAT_TEXT","content":"b"}}""")
        client.delete().uri("/v1/namespaces/$NAMESPACE/configs/a").exchange().expectStatus().isOk
        val restored = client.rollback("a", first)
        val revision = revisionOf(restored)
        restored.expectHeader().valueEquals("ETag", "\"$revision\"")
        get(client, "a", revision).expectStatus().isOk.json().getAsJsonObject("config")["content"].asString
            .assert().isEqualTo("a")
        client.rollback("a", 12345).violations().assert().containsExactly("to_revision" to OUT_OF_RANGE)
        client.rollback("missing", first).violations().assert().containsExactly("to_revision" to OUT_OF_RANGE)
    }

    @Test
    fun `a rollback takes a revision as a number or a string, and refuses any other JSON`() {
        val client = client()
        val first = revisionOf(client.putConfig("a"))
        revisionOf(client.putConfig("a", """{"config":{"format":"CONFIG_FORMAT_TEXT","content":"after"}}"""))
        fun rollback(value: String) = client.post().uri("/v1/namespaces/$NAMESPACE/configs/a:rollback")
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue("""{"toRevision":$value}""")
            .exchange()
        listOf("null", "{}", "[$first, $first]", "[$first]", "true", "1.5", "\"x\"", "\"99999999999999999999\"")
            .forEach { value -> rollback(value).violations().assert().containsExactly("to_revision" to INVALID_FORMAT) }
        listOf("{}", "[]", "nonsense").forEach { body ->
            client.post().uri("/v1/namespaces/$NAMESPACE/configs/a:rollback")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(body)
                .exchange()
                .violations().assert().containsExactly("to_revision" to INVALID_FORMAT)
        }
        client.post().uri("/v1/namespaces/$NAMESPACE/configs/a:rollback")
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue("""{"toRevision":"$first","force":true}""")
            .exchange()
            .violations().assert().containsExactly("force" to NOT_ALLOWED)
        get(client, "a", 0).expectStatus().isOk.json().getAsJsonObject("config")["content"].asString
            .assert().isEqualTo("after")
        revisionOf(rollback("$first"))
        rollback("\"$first\"").expectStatus().isOk
    }

    @Test
    fun `a rollback to what a config holds reports its own entity tag, though the namespace has moved on`() {
        val client = client()
        val first = revisionOf(client.putConfig("a"))
        client.putConfig("unrelated").expectStatus().isOk
        val unchanged = client.rollback("a", first).expectStatus().isOk.expectHeader().valueEquals("ETag", "\"$first\"")
        unchanged.json()["changed"].let { it == null || !it.asBoolean }.assert().isTrue()
    }

    @Test
    fun `the entity tag of a rollback is good for the next conditional write`() {
        val client = client()
        val first = revisionOf(client.putConfig("a"))
        client.putConfig("a", """{"config":{"format":"CONFIG_FORMAT_TEXT","content":"b"}}""")
        client.putConfig("unrelated").expectStatus().isOk
        val tag = client.rollback("a", first).expectStatus().isOk.expectBody().returnResult().responseHeaders.eTag
        client.put().uri("/v1/namespaces/$NAMESPACE/configs/a")
            .contentType(MediaType.APPLICATION_JSON)
            .header("If-Match", checkNotNull(tag))
            .bodyValue("""{"config":{"format":"CONFIG_FORMAT_TEXT","content":"c"}}""")
            .exchange()
            .expectStatus().isOk
    }

    @Test
    fun `history is reachable`() {
        val client = client()
        client.putConfig("a")
        client.get().uri("/v1/namespaces/$NAMESPACE/configs/a/history?limit=1").exchange()
            .expectStatus().isOk.json().getAsJsonArray("revisions").size().assert().isEqualTo(1)
    }

    @Test
    fun `an archive goes in, and comes out the same`() {
        val client = client()
        val archive = ByteArrayOutputStream().also { bytes ->
            ZipOutputStream(bytes).use { zip ->
                listOf("a.yaml" to "x: 1", "b/c.json" to "{}").forEach { (name, content) ->
                    zip.putNextEntry(ZipEntry(name))
                    zip.write(content.encodeToByteArray())
                    zip.closeEntry()
                }
            }
        }.toByteArray()
        val imported = client.post().uri("/v1/namespaces/$NAMESPACE/configs:import")
            .contentType(MediaType.parseMediaType("application/zip"))
            .bodyValue(archive)
            .exchange()
            .expectStatus().isOk
            .json().getAsJsonArray("items")
        imported.map { it.asJsonObject["name"].asString }.assert().containsExactly("a.yaml", "b/c.json")
        val revision = imported.maxOf { it.asJsonObject["revision"].asLong }
        val yaml = get(client, "a.yaml", revision).expectStatus().isOk.json()
        yaml.getAsJsonObject("config")["format"].asString.assert().isEqualTo("CONFIG_FORMAT_YAML")

        val exported = client.get().uri("/v1/namespaces/$NAMESPACE/configs:export").exchange()
            .expectStatus().isOk
            .expectHeader().contentType("application/zip")
            .expectBody().returnResult().responseBody
        val entries = mutableMapOf<String, String>()
        ZipInputStream(ByteArrayInputStream(exported)).use { zip ->
            generateSequence { zip.nextEntry }.forEach { entries[it.name] = zip.readBytes().decodeToString() }
        }
        entries.assert().isEqualTo(mapOf("a.yaml" to "x: 1", "b/c.json" to "{}"))
    }

    private fun archiveOf(vararg entries: Pair<String, ByteArray>): ByteArray = ByteArrayOutputStream().also { bytes ->
        ZipOutputStream(bytes).use { zip ->
            entries.forEach { (name, content) ->
                zip.putNextEntry(ZipEntry(name))
                zip.write(content)
                zip.closeEntry()
            }
        }
    }.toByteArray()

    private fun WebTestClient.import(archive: ByteArray) = post().uri("/v1/namespaces/$NAMESPACE/configs:import")
        .contentType(MediaType.parseMediaType("application/zip"))
        .bodyValue(archive)
        .exchange()

    @Test
    fun `garbage is not an archive, and a huge entry is refused`() {
        val client = client()
        client.import("this is no zip".encodeToByteArray()).expectStatus().isBadRequest
        client.import(archiveOf("huge.txt" to ByteArray(2 * 1024 * 1024))).expectStatus().isBadRequest
    }

    @Test
    fun `an archive cut short, or only the start of one, is refused`() {
        val client = client()
        val archive = archiveOf("a.txt" to "important".repeat(100).encodeToByteArray())
        val centralDirectory = (archive.size - CEN.size downTo 0).first { at ->
            CEN.indices.all { archive[at + it] == CEN[it] }
        }
        listOf(
            "PK".encodeToByteArray(),
            "PKnot-a-zip".encodeToByteArray(),
            archive.copyOf(10),
            archive.copyOf(40),
            archive.copyOf(archive.size - 1),
            // Its end intact, and its data cut short.
            archive.copyOf(40) + archive.copyOfRange(centralDirectory, archive.size),
        ).forEach { client.import(it).expectStatus().isBadRequest }
        client.get().uri("/v1/namespaces/$NAMESPACE/configs/a.txt").exchange().expectStatus().isNotFound
    }

    @Test
    fun `an archive with a comment is an archive`() {
        val archive = ByteArrayOutputStream().also { bytes ->
            ZipOutputStream(bytes).use { zip ->
                zip.setComment("exported by hand")
                zip.putNextEntry(ZipEntry("a.txt"))
                zip.write("a".encodeToByteArray())
                zip.closeEntry()
            }
        }.toByteArray()
        client().import(archive).expectStatus().isOk.json().getAsJsonArray("items").size().assert().isEqualTo(1)
    }

    @Test
    fun `an empty archive imports nothing`() {
        client().import(archiveOf()).expectStatus().isOk.json().getAsJsonArray("items").size().assert().isEqualTo(0)
    }

    @Test
    fun `a directory in an archive is skipped, and one that holds something is refused unread`() {
        val client = client()
        val bomb = ByteArrayOutputStream().also { bytes ->
            ZipOutputStream(bytes).use { zip ->
                zip.putNextEntry(ZipEntry("shared/"))
                repeat(DIRECTORY_MIB) { zip.write(ByteArray(1024 * 1024)) }
                zip.closeEntry()
            }
        }.toByteArray()

        client.import(archiveOf("shared/" to ByteArray(0), "shared/a" to "a".encodeToByteArray()))
            .expectStatus().isOk.json().getAsJsonArray("items").size().assert().isEqualTo(1)
        val started = System.nanoTime()
        client.import(bomb).violations().assert().hasSize(1)
        // Unpacking it all, only to throw it away, takes seconds.
        ((System.nanoTime() - started) / 1_000_000).assert().isLessThan(1_000)
    }

    @Test
    fun `an entry that is not utf-8 is refused rather than damaged`() {
        val gbk = "你好".toByteArray(charset("GBK"))
        client().import(archiveOf("a.txt" to gbk)).expectStatus().isBadRequest
    }

    @Test
    fun `an archive is unpacked as far as it is used`() {
        val archive = archiveOf("small.txt" to "a".encodeToByteArray(), "huge.txt" to ByteArray(1024))
        ConfigArchive.read(archive, 16) { it.first().first }.assert().isEqualTo("small.txt")
    }

    @Test
    fun `importing changes the content, and leaves the rest of a config as it is`() {
        val client = client()
        val labeled = """{"meta":{"labels":{"team":"core"}},"config":{"format":"CONFIG_FORMAT_YAML","content":"a"}}"""
        client.putConfig("a", labeled).expectStatus().isOk
        val revision = client.import(archiveOf("a" to "b: 1".encodeToByteArray())).expectStatus().isOk
            .json().getAsJsonArray("items").single().asJsonObject["revision"].asLong
        val config = get(client, "a", revision).expectStatus().isOk.json()
        config.getAsJsonObject("config")["content"].asString.assert().isEqualTo("b: 1")
        config.getAsJsonObject("config")["format"].asString.assert().isEqualTo("CONFIG_FORMAT_YAML")
        config.getAsJsonObject("meta").getAsJsonObject("labels")["team"].asString.assert().isEqualTo("core")
    }

    @Test
    fun `an archive with an entry that would be refused writes nothing`() {
        val client = client()
        client.import(archiveOf("a.txt" to "a".encodeToByteArray(), "not a name!" to "b".encodeToByteArray()))
            .expectStatus().isBadRequest
        client.get().uri("/v1/namespaces/$NAMESPACE/configs/a.txt").exchange().expectStatus().isNotFound
    }

    @Test
    fun `an import that fails halfway says what it wrote`() {
        val failing = object : Store by store {
            override suspend fun apply(namespace: String, mutations: List<Mutation>, actor: String): ApplyResult {
                if (mutations.any { it.key.name == "b.txt" }) throw StoreUnavailableException("Redis went away.")
                return store.apply(namespace, mutations, actor)
            }
        }
        val archive = archiveOf("a.txt" to "a".encodeToByteArray(), "b.txt" to "b".encodeToByteArray())
        val problem = client(resourceStore = failing).import(archive).expectStatus().isEqualTo(503).json()
        problem["detail"].asString.assert().contains("Imported 1 Configs (a.txt) before b.txt")
    }

    @Test
    fun `views are reachable`() {
        val client = client()
        client.put().uri("/v1/namespaces/$NAMESPACE/instances/o1")
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue(
                """{"instance":{"service":"order","endpoint":{"scheme":"http","host":"localhost","port":8080}}}""",
            )
            .exchange()
            .expectStatus().isOk
        runBlocking { caches.of(NAMESPACE).views.first { it != null && it.revision >= 1 } }
        client.get().uri("/v1/namespaces/$NAMESPACE/views/services").exchange().expectStatus().isOk.json()
            .getAsJsonArray("services").size().assert().isEqualTo(1)
        val stats = client.get().uri("/v1/namespaces/$NAMESPACE/views/stats").exchange().expectStatus().isOk.json()
        stats["instanceCount"].asInt.assert().isEqualTo(1)
        client.get().uri("/v1/namespaces/$NAMESPACE/views/topology").exchange().expectStatus().isOk
    }

    @Test
    fun `a watch streams events, and bad parameters are refused before it starts`() {
        val client = client()
        val revision = revisionOf(client.putConfig("a"))
        runBlocking { caches.of(NAMESPACE).views.first { it != null && it.revision >= revision } }
        val result = client.get()
            .uri("/v1/namespaces/$NAMESPACE/watch?kind=KIND_CONFIG")
            .accept(MediaType.TEXT_EVENT_STREAM)
            .exchange()
            .expectStatus().isOk
            .expectHeader().contentTypeCompatibleWith(MediaType.TEXT_EVENT_STREAM)
            .returnResult(String::class.java)
        val first = result.responseBody.blockFirst()
        JsonParser.parseString(first).asJsonObject.getAsJsonObject("snapshot").getAsJsonArray("items").size()
            .assert().isEqualTo(1)
        client.get().uri("/v1/namespaces/$NAMESPACE/watch").exchange()
            .violations().assert().containsExactly("create.kind" to INVALID_FORMAT)
        client.get().uri("/v1/namespaces/$NAMESPACE/watch?kind=KIND_CONFIG&fromRevision=1").exchange()
            .violations().assert().containsExactly("create.from_epoch" to "VIOLATION_CODE_REQUIRED")
        client.get().uri("/v1/namespaces/$NAMESPACE/watch?kind=KIND_CONFIG&fromRevision=x").exchange()
            .violations().assert().containsExactly("create.from_revision" to INVALID_FORMAT)
    }

    // --- authentication ---

    private suspend fun bootstrapAdmin() {
        val admin = resource {
            meta = objectMeta {
                namespace = NamingRules.SYSTEM_NAMESPACE
                name = "root"
            }
            serviceAccount = serviceAccountSpec {
                tokens += TokenRef.newBuilder()
                    .setId(adminToken.id)
                    .setSha256(Tokens.sha256Hex(adminToken.secret))
                    .build()
            }
        }
        val binding = resource {
            meta = objectMeta {
                namespace = NamingRules.SYSTEM_NAMESPACE
                name = "root"
            }
            roleBinding = roleBindingSpec {
                role = "admin"
                subjects += Subject.newBuilder().setType(Subject.Type.TYPE_SERVICE_ACCOUNT).setName("root").build()
                namespaces += "*"
            }
        }
        store.apply(NamingRules.SYSTEM_NAMESPACE, listOf(Mutation.Put(admin), Mutation.Put(binding)), "test")
        caches.of(NamingRules.SYSTEM_NAMESPACE).views.first { it != null && it.revision >= 1 }
    }

    private fun bearer(token: String = adminToken.plaintext): String = "Bearer $token"

    @Test
    fun `the sign-in page learns how people sign in, before anyone has`() {
        val oidc = CoSkyProperties.Oidc(issuer = "https://idp.example", clientId = "dashboard", audience = "private")
        val client = client(authenticated = true, oidc)

        val config = client.get().uri("/v1/auth/config").exchange().expectStatus().isOk.json().getAsJsonObject("oidc")

        config["issuer"].asString.assert().isEqualTo("https://idp.example")
        config["clientId"].asString.assert().isEqualTo("dashboard")
        config.getAsJsonArray("scopes").map { it.asString }.assert().containsExactly("openid", "profile")
        config.keySet().assert().containsExactlyInAnyOrder("issuer", "clientId", "scopes")
    }

    @Test
    fun `without a whole OIDC client there is nothing to sign in with`() {
        listOf(
            CoSkyProperties.Oidc(),
            CoSkyProperties.Oidc(issuer = "https://idp.example"),
            CoSkyProperties.Oidc(clientId = "dashboard"),
        ).forEach { oidc ->
            val config = client(authenticated = true, oidc)
                .get().uri("/v1/auth/config").exchange().expectStatus().isOk.json()
            config.keySet().assert().isEmpty()
        }
    }

    @Test
    fun `without a token there is no answer, and with one there is`() = runBlocking<Unit> {
        bootstrapAdmin()
        val client = client(authenticated = true)
        client.get().uri("/v1/me").exchange().expectStatus().isUnauthorized
        client.get().uri(
            "/v1/me"
        ).header("Authorization", bearer(Tokens.generate().plaintext)).exchange().expectStatus().isUnauthorized
        val me = client.get().uri("/v1/me").header("Authorization", bearer()).exchange().expectStatus().isOk.json()
        me.getAsJsonObject("subject")["name"].asString.assert().isEqualTo("root")
        me.getAsJsonArray("rules").size().assert().isGreaterThan(0)
    }

    @Test
    fun `a failed sign-in counts by whether the token was missing or no good`() = runBlocking<Unit> {
        bootstrapAdmin()
        val registry = SimpleMeterRegistry()
        val client = client(authenticated = true, metrics = CoSkyMetrics(registry))
        client.get().uri("/v1/me").exchange().expectStatus().isUnauthorized
        client.get().uri("/v1/me").header("Authorization", bearer(Tokens.generate().plaintext)).exchange()
            .expectStatus().isUnauthorized
        client.get().uri("/v1/me").header("Authorization", bearer("not-a-token")).exchange()
            .expectStatus().isUnauthorized

        fun failures(reason: String) = registry.get("cosky_auth_failures_total").tag("reason", reason).counter().count()
        failures("missing").assert().isEqualTo(1.0)
        failures("invalid").assert().isEqualTo(2.0)
        failures("unavailable").assert().isEqualTo(0.0)
    }

    @Test
    fun `a token is shown once, works, and stops working when revoked`() = runBlocking<Unit> {
        bootstrapAdmin()
        val client = client(authenticated = true)
        val created = client.post().uri("/v1/serviceaccounts/root/tokens").header("Authorization", bearer()).exchange()
            .expectStatus().isOk.json()
        val token = created["token"].asString
        val id = created["id"].asString
        token.assert().startsWith("cosky_$id")

        caches.of(NamingRules.SYSTEM_NAMESPACE).views.first { it != null && it.revision >= 2 }
        client.get().uri("/v1/me").header("Authorization", bearer(token)).exchange().expectStatus().isOk

        val revoked = client.delete().uri("/v1/serviceaccounts/root/tokens/$id").header("Authorization", bearer())
            .exchange().expectStatus().isOk.json()
        revoked["deleted"].asBoolean.assert().isTrue()
        revoked["revision"].asLong.assert().isGreaterThan(created["revision"].asLong)
        caches.of(NamingRules.SYSTEM_NAMESPACE).views.first { it != null && it.revision >= 3 }
        client.get().uri("/v1/me").header("Authorization", bearer(token)).exchange().expectStatus().isUnauthorized
    }

    /** Signs in, and may do nothing. */
    private suspend fun nobody(): String {
        val token = Tokens.generate()
        val nobody = resource {
            meta = objectMeta {
                namespace = NamingRules.SYSTEM_NAMESPACE
                name = "nobody"
            }
            serviceAccount = serviceAccountSpec {
                tokens += TokenRef.newBuilder().setId(token.id).setSha256(Tokens.sha256Hex(token.secret)).build()
            }
        }
        store.apply(NamingRules.SYSTEM_NAMESPACE, listOf(Mutation.Put(nobody)), "test")
        caches.latestViewAt(NamingRules.SYSTEM_NAMESPACE, 3.seconds)
        return bearer(token.plaintext)
    }

    @Test
    fun `who may not write is told so before the body is read, and the audit log says who`() = runBlocking<Unit> {
        bootstrapAdmin()
        val nobody = nobody()
        val client = client(authenticated = true)
        val audit = LoggerFactory.getLogger("cosky.audit") as Logger
        val lines = ListAppender<ILoggingEvent>().apply { start() }
        val previous = audit.level
        audit.level = Level.INFO
        audit.addAppender(lines)
        try {
            // Reading any of these would answer 400.
            listOf(
                client.put().uri("/v1/roles/x"),
                client.put().uri("/v1/namespaces/$NAMESPACE/configs/a"),
                client.put().uri("/v1/namespaces/$NAMESPACE/instances/a"),
                client.post().uri("/v1/namespaces/$NAMESPACE/configs:import"),
                client.post().uri("/v1/namespaces/$NAMESPACE/configs/a:rollback"),
                client.post().uri("/v1/serviceaccounts/root/tokens"),
            ).forEach {
                it.header("Authorization", nobody).contentType(MediaType.APPLICATION_JSON).bodyValue("no JSON")
                    .exchange().expectStatus().isForbidden.reason().assert().isEqualTo("ERROR_REASON_PERMISSION_DENIED")
            }
            lines.list.map { it.formattedMessage }.forEach {
                it.assert().contains("serviceaccount:nobody").contains("\"result\":\"PERMISSION_DENIED\"")
            }
            lines.list.size.assert().isEqualTo(6)
        } finally {
            audit.detachAppender(lines)
            audit.level = previous
        }
    }

    @Test
    fun `an expiry left null never expires, and one that is not text is refused`() = runBlocking<Unit> {
        bootstrapAdmin()
        val client = client(authenticated = true)
        val uri = "/v1/serviceaccounts/root/tokens"
        val notText = listOf(
            """{"expiresAt":{}}""",
            """{"expiresAt":["2000-01-01T00:00:00Z"]}""",
            """{"expiresAt":0}""",
            "[]",
        )
        notText.forEach { body ->
            client.post().uri(uri).header("Authorization", bearer()).contentType(MediaType.APPLICATION_JSON)
                .bodyValue(body).exchange().violations().assert().containsExactly("expires_at" to INVALID_FORMAT)
        }
        client.post().uri(uri).header("Authorization", bearer()).contentType(MediaType.APPLICATION_JSON)
            .bodyValue("""{"expiresAt":null,"expiry":"never"}""").exchange()
            .violations().assert().containsExactly("expiry" to NOT_ALLOWED)
        client.post().uri(uri).header("Authorization", bearer()).contentType(MediaType.APPLICATION_JSON)
            .bodyValue("""{"expiresAt":null}""").exchange().expectStatus().isOk
            .json().has("expiresAt").assert().isFalse()
    }

    @Test
    fun `the bearer scheme is named in any case`() = runBlocking<Unit> {
        bootstrapAdmin()
        val client = client(authenticated = true)
        val token = bearer().removePrefix("Bearer ")
        listOf("bearer", "BEARER", "Bearer").forEach { scheme ->
            client.get().uri("/v1/me").header("Authorization", "$scheme $token").exchange().expectStatus().isOk
        }
        // Without a scheme, the header is taken as it is; another scheme is not a token.
        client.get().uri("/v1/me").header("Authorization", token).exchange().expectStatus().isOk
        client.get().uri("/v1/me").header("Authorization", "Basic $token").exchange().expectStatus().isUnauthorized
    }

    @Test
    fun `an account holds at most two valid tokens`() = runBlocking<Unit> {
        bootstrapAdmin()
        val client = client(authenticated = true)
        val uri = "/v1/serviceaccounts/root/tokens"
        client.post().uri(uri).header("Authorization", bearer()).exchange().expectStatus().isOk
        caches.of(NamingRules.SYSTEM_NAMESPACE).views.first { it != null && it.revision >= 2 }
        client.post().uri(uri).header("Authorization", bearer()).exchange().expectStatus().isBadRequest
    }

    @Test
    fun `an expiry must be a time, and a past one does not count`() = runBlocking<Unit> {
        bootstrapAdmin()
        val client = client(authenticated = true)
        val uri = "/v1/serviceaccounts/root/tokens"
        client.post().uri(uri).header("Authorization", bearer()).contentType(MediaType.APPLICATION_JSON)
            .bodyValue("""{"expiresAt":"soon"}""").exchange()
            .violations().assert().containsExactly("expires_at" to INVALID_FORMAT)
        val created = client.post().uri(uri).header("Authorization", bearer()).contentType(MediaType.APPLICATION_JSON)
            .bodyValue("""{"expiresAt":"2000-01-01T00:00:00Z"}""").exchange().expectStatus().isOk.json()
        caches.of(NamingRules.SYSTEM_NAMESPACE).views.first { it != null && it.revision >= 2 }
        client.get().uri(
            "/v1/me"
        ).header("Authorization", bearer(created["token"].asString)).exchange().expectStatus().isUnauthorized
        client.post().uri(uri).header("Authorization", bearer()).exchange().expectStatus().isOk
    }

    private companion object {
        const val NAMESPACE = "prod"

        /** What the directory of an archive unpacks to: a few hundred KiB of zip. */
        const val DIRECTORY_MIB = 256

        /** More JSON values than a body may hold. */
        const val VALUES = 120_000
        const val INVALID_FORMAT = "VIOLATION_CODE_INVALID_FORMAT"
        const val NOT_ALLOWED = "VIOLATION_CODE_NOT_ALLOWED"
        const val OUT_OF_RANGE = "VIOLATION_CODE_OUT_OF_RANGE"

        /** How a zip archive's central directory begins. */
        val CEN = byteArrayOf('P'.code.toByte(), 'K'.code.toByte(), 1, 2)
    }
}
