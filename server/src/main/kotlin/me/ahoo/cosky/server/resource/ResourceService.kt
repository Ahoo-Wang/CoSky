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

package me.ahoo.cosky.server.resource

import me.ahoo.cosky.api.configFormatOf
import me.ahoo.cosky.api.error.CoSkyException
import me.ahoo.cosky.api.kind
import me.ahoo.cosky.api.v1.DeleteRequest
import me.ahoo.cosky.api.v1.DeleteResponse
import me.ahoo.cosky.api.v1.GetRequest
import me.ahoo.cosky.api.v1.HistoryRequest
import me.ahoo.cosky.api.v1.HistoryResponse
import me.ahoo.cosky.api.v1.Kind
import me.ahoo.cosky.api.v1.ListRequest
import me.ahoo.cosky.api.v1.ListResponse
import me.ahoo.cosky.api.v1.PutRequest
import me.ahoo.cosky.api.v1.PutResponse
import me.ahoo.cosky.api.v1.Resource
import me.ahoo.cosky.api.v1.ResourceKey
import me.ahoo.cosky.api.v1.Verb
import me.ahoo.cosky.api.v1.ViolationCode
import me.ahoo.cosky.api.v1.configSpec
import me.ahoo.cosky.api.validation.Limits
import me.ahoo.cosky.api.validation.Validator
import me.ahoo.cosky.api.validation.Violation
import me.ahoo.cosky.api.validation.requireValid
import me.ahoo.cosky.server.audit.AuditLogger
import me.ahoo.cosky.server.auth.Authorizer
import me.ahoo.cosky.server.auth.Caller
import me.ahoo.cosky.server.auth.Grant
import me.ahoo.cosky.server.auth.NamespaceAccounts
import me.ahoo.cosky.server.auth.Permission
import me.ahoo.cosky.server.auth.Principal
import me.ahoo.cosky.server.auth.Tokens
import me.ahoo.cosky.server.auth.authorizedName
import me.ahoo.cosky.server.lease.LeaseService
import me.ahoo.cosky.server.watch.NamespaceView
import me.ahoo.cosky.server.watch.WatchCache
import me.ahoo.cosky.server.watch.chunkedByBytes
import me.ahoo.cosky.store.ApplyResult
import me.ahoo.cosky.store.Mutation
import me.ahoo.cosky.store.Store
import me.ahoo.cosky.store.key
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * The resource operations (design §4.3, §7.1, §7.2), behind both protocols. Reads come from the Watch Cache, and only
 * writes and history go to the store.
 */
class ResourceService(
    private val store: Store,
    private val caches: WatchCache,
    private val limits: Limits = Limits.DEFAULT,
    private val minRevisionTimeout: Duration = 3.seconds,
    private val authorizer: Authorizer = Authorizer.ALLOW_ALL,
    private val audit: AuditLogger = AuditLogger(),
    private val leases: LeaseService = LeaseService(store, authorizer, limits),
    private val namespaces: NamespaceLifecycle = NamespaceLifecycle(store, caches, minRevisionTimeout),
    private val accounts: NamespaceAccounts? = null,
) {
    private val validator = Validator(limits)

    suspend fun get(request: GetRequest, caller: Caller): Resource {
        requireValid(validator.validate(request))
        val key = request.key
        val permission = permissionOf(caller.principal, Verb.VERB_GET, key.kind, key.namespace)
        // An Instance is authorized by its service, which takes reading it.
        if (key.kind != Kind.KIND_INSTANCE) {
            requireAllowed(permission, key.name)
        }
        val resource = viewOf(key.namespace, request.minRevision).objects[key]
            ?: throw CoSkyException.resourceNotFound(key)
        requireAllowed(permission, resource.authorizedName)
        return resource
    }

    /**
     * A rule limited to some names filters the list rather than refusing it (design §7.8).
     */
    suspend fun list(request: ListRequest, caller: Caller): ListResponse {
        requireValid(validator.validate(request))
        val permission = permissionOf(caller.principal, Verb.VERB_GET, request.kind, request.namespace)
        val token = PageTokens.list(request.pageToken)
        val view = viewOf(request.namespace, request.minRevision).let { reached ->
            // A later page reads no earlier than the first, wherever it lands, or it would leave out what the first
            // page's revision promises (design §4.6). Another timeline is refused below instead of waited for.
            if (token != null && token.epoch == reached.epoch && token.revision > reached.revision) {
                viewOf(request.namespace, token.revision)
            } else {
                reached
            }
        }
        if (token != null && token.epoch != view.epoch) {
            throw PageTokens.invalid("The timeline changed since this page was requested; list from the first page.")
        }
        val pageSize = request.pageSize.takeIf { it != 0 } ?: limits.defaultPageSize
        val candidates = if (request.service.isEmpty()) view.objects.values else view.instancesOf(request.service)
        val page = candidates.asSequence()
            .filter { it.meta.name > token?.after.orEmpty() && matches(it, request) }
            .filter { permission.allows(it.authorizedName) }
            .sortedBy { it.meta.name }
            .take(pageSize + 1)
            .toList()
            .chunkedByBytes(limits.maxMessageBytes) { it.serializedSize }
        val items = page.firstOrNull().orEmpty().take(pageSize)
        val revision = token?.revision ?: view.revision
        return ListResponse.newBuilder()
            .addAllItems(items)
            .setRevision(revision)
            .setEpoch(view.epoch)
            .setNextPageToken(
                if (page.sumOf { it.size } > items.size) {
                    PageTokens.encode(ListPageToken(view.epoch, revision, items.last().meta.name))
                } else {
                    ""
                },
            )
            .build()
    }

    suspend fun put(request: PutRequest, caller: Caller): PutResponse {
        requireValid(validator.validate(request))
        val key = request.resource.key
        return audit.audited(caller, Verb.VERB_PUT, key, PutResponse::getRevision) {
            val written = if (key.kind == Kind.KIND_INSTANCE) {
                putInstance(request, key, caller.principal)
            } else {
                putOther(request, key, caller.principal)
            }
            if (key.kind == Kind.KIND_NAMESPACE) {
                // Once the directory has it: a write it rejects must leave no namespace behind, which the reconciler,
                // going by the directory, would never find. One that stops in between, the reconciler creates.
                namespaces.create(key)
                namespaces.latest(key)?.takeIf { !it.namespace.terminating }?.let { accounts?.tryEnsure(it) }
            }
            PutResponse.newBuilder().setRevision(written.revision).setChanged(written.changed).build()
        }
    }

    /**
     * Every kind but Instance. A write without an expected revision that changed nothing is made again should the
     * object change before its revision is read (see [writtenOrNull]), which places it after that change.
     */
    private suspend fun putOther(request: PutRequest, key: ResourceKey, principal: Principal): Written {
        val permission = permissionOf(principal, Verb.VERB_PUT, key.kind, key.namespace)
        requireAllowed(permission, request.resource.authorizedName)
        // A Role or RoleBinding gives no more than its writer holds (design §7.8).
        Grant.of(request.resource)?.let { authorizer.requireHeld(principal, it) }
        repeat(JUDGE_ATTEMPTS) {
            val write = withStoredLabels(withStoredTokens(withContentHash(namespaces.guard(request))))
            val mutation = Mutation.Put(write.resource, write.expectedRevision)
            val applied = apply(key, mutation, write.expectedRevision, principal.id)
            writtenOrNull(key, applied, write.expectedRevision)?.let { return it }
        }
        throw CoSkyException.revisionConflict(key, request.expectedRevision, latestRevisionOf(key))
    }

    /**
     * What a Put answers (design §4.5): the revision it created, or, when it changed nothing, the revision the object
     * already has, so that either serves as the next expected revision. A compare-and-set that changed nothing found
     * the object at the revision it expected. Without one, the object is read as of the store's answer, which is a
     * revision of the namespace: null when it has changed since, and its revision then is no longer what was written.
     *
     * @param expected the revision the store compared with.
     */
    private suspend fun writtenOrNull(key: ResourceKey, applied: ApplyResult.Applied, expected: Long): Written? =
        when {
            applied.changed > 0 -> Written(applied.revision, changed = true)
            expected > 0 -> Written(expected, changed = false)
            else -> viewOf(key.namespace, applied.revision).objects[key]?.meta?.revision
                ?.takeIf { it <= applied.revision }
                ?.let { Written(it, changed = false) }
        }

    private suspend fun latestRevisionOf(key: ResourceKey): Long =
        latestViewOf(key.namespace).objects[key]?.meta?.revision ?: 0

    suspend fun delete(request: DeleteRequest, caller: Caller): DeleteResponse {
        requireValid(validator.validate(request))
        val key = request.key
        return audit.audited(caller, Verb.VERB_DELETE, key, DeleteResponse::getRevision) {
            val permission = permissionOf(caller.principal, Verb.VERB_DELETE, key.kind, key.namespace)
            val applied = when (key.kind) {
                Kind.KIND_INSTANCE -> {
                    judgedAgainstStored(key, request.expectedRevision, caller.principal.id) { existing, expected ->
                        existing?.let { requireAllowed(permission, it.authorizedName) }
                        Mutation.Delete(key, expected)
                    }.applied
                }

                Kind.KIND_NAMESPACE -> {
                    requireAllowed(permission, key.name)
                    val deleted = namespaces.delete(key, request.expectedRevision, caller.principal.id)
                    accounts?.tryRemove(key.name)
                    return@audited deleted
                }

                else -> {
                    requireAllowed(permission, key.name)
                    val mutation = Mutation.Delete(key, request.expectedRevision)
                    apply(key, mutation, request.expectedRevision, caller.principal.id)
                }
            }
            DeleteResponse.newBuilder().setRevision(applied.revision).setDeleted(applied.changed > 0).build()
        }
    }

    /**
     * Puts the content of an earlier revision again, which also recreates a deleted Config (design §4.5, §7.1).
     *
     * @param toRevision a revision the history holds; any other is out of range, whether or not the Config exists.
     * @param expectedRevision as for a Put, of the current object.
     */
    suspend fun rollback(key: ResourceKey, toRevision: Long, expectedRevision: Long, caller: Caller): PutResponse {
        requireValid(validator.validate(key).under("key"))
        requireAllowed(permissionOf(caller.principal, Verb.VERB_GET, key.kind, key.namespace), key.name)
        val earlier = store.history(key, 0).firstOrNull { it.meta.revision == toRevision }
            ?: throw CoSkyException.invalidArgument(
                listOf(
                    Violation(
                        "to_revision",
                        ViolationCode.VIOLATION_CODE_OUT_OF_RANGE,
                        "The history of ${key.name} holds no revision $toRevision.",
                    ),
                ),
            )
        val request = PutRequest.newBuilder().setResource(earlier).setExpectedRevision(expectedRevision).build()
        return put(request, caller)
    }

    /**
     * Refuses a write that the caller may not make whatever its body says, before that is read: reading it takes many
     * times its size in memory, which a caller without any permission must not get.
     *
     * @param key its name may be left out, for a write of several objects.
     */
    fun requireWritable(key: ResourceKey, caller: Caller) = audit.refusing(caller, Verb.VERB_PUT, key) {
        val permission = permissionOf(caller.principal, Verb.VERB_PUT, key.kind, key.namespace)
        // An Instance is authorized by its service, which only the body tells.
        if (key.kind != Kind.KIND_INSTANCE && key.name.isNotEmpty()) {
            requireAllowed(permission, key.name)
        }
    }

    /**
     * Refuses what importing Config [name] would be refused for whatever the store holds: its name, and who may write
     * it. An archive is checked this way before any of it is written, so that one refused for it leaves nothing behind.
     */
    fun requireImportable(namespace: String, name: String, caller: Caller) {
        val key = ResourceKey.newBuilder().setNamespace(namespace).setKind(Kind.KIND_CONFIG).setName(name).build()
        // As the Put of the entry would name them.
        requireValid(validator.validate(key).under("resource.meta"))
        requireWritable(key, caller)
    }

    /**
     * Writes one entry of an archive, which holds nothing but the content: what else a Config has already stays. It is
     * read as of the store's latest write and kept by compare-and-set, so that neither a replica that is behind nor a
     * write meanwhile has its labels or format undone.
     */
    suspend fun importConfig(namespace: String, name: String, content: String, caller: Caller): PutResponse {
        val key = ResourceKey.newBuilder().setNamespace(namespace).setKind(Kind.KIND_CONFIG).setName(name).build()
        val existing = latestViewOf(namespace).objects[key]
        val resource = Resource.newBuilder().apply {
            metaBuilder.setNamespace(namespace).setName(name).putAllLabels(existing?.meta?.labelsMap.orEmpty())
            config = configSpec {
                format = existing?.config?.format ?: configFormatOf(name)
                this.content = content
            }
        }.build()
        val request = PutRequest.newBuilder()
            .setResource(resource)
            .setExpectedRevision(existing?.meta?.revision ?: Mutation.MUST_NOT_EXIST)
            .build()
        return put(request, caller)
    }

    suspend fun history(request: HistoryRequest, caller: Caller): HistoryResponse {
        requireValid(validator.validate(request))
        val key = request.key
        requireAllowed(permissionOf(caller.principal, Verb.VERB_GET, key.kind, key.namespace), key.name)
        val limit = request.limit.takeIf { it in 1..limits.configHistorySize } ?: limits.configHistorySize
        val page = PageTokens.history(request.pageToken) ?: HistoryPageToken(Long.MAX_VALUE, limit)
        // From the cursor on rather than the newest few: versions written since the first page are the newest, and
        // would push out as many of those still to come (design §4.6). A Config keeps no more than history-size.
        val remaining = store.history(key, 0).filter { it.meta.revision < page.before }.take(page.remaining)
        val items = remaining.chunkedByBytes(limits.maxMessageBytes) { it.serializedSize }.firstOrNull().orEmpty()
        return HistoryResponse.newBuilder()
            .addAllRevisions(items)
            .setNextPageToken(
                if (remaining.size > items.size) {
                    PageTokens.encode(HistoryPageToken(items.last().meta.revision, page.remaining - items.size))
                } else {
                    ""
                },
            )
            .build()
    }

    private fun permissionOf(principal: Principal, verb: Verb, kind: Kind, namespace: String): Permission {
        val permission = authorizer.permission(principal, verb, kind, namespace)
        if (permission == Permission.None) {
            throw CoSkyException.permissionDenied(
                "${principal.id} may not ${verb.name.removePrefix("VERB_")} ${kind.name.removePrefix("KIND_")} " +
                    "in namespace $namespace.",
            )
        }
        return permission
    }

    private fun requireAllowed(permission: Permission, name: String) {
        if (!permission.allows(name)) {
            throw CoSkyException.permissionDenied("This does not extend to $name.")
        }
    }

    /**
     * For an Instance both the new and the existing service count, or an account could take over another service's
     * instance, and only after that does it matter that the service cannot change (design §7.1). Attaching one to a
     * lease is only for the lease's owner (design §7.8); keeping it on the lease it is on is not attaching, or an
     * operator could not drain an instance an application registered.
     */
    private suspend fun putInstance(request: PutRequest, key: ResourceKey, principal: Principal): Written {
        val resource = request.resource
        val permission = permissionOf(principal, Verb.VERB_PUT, key.kind, key.namespace)
        requireAllowed(permission, resource.authorizedName)
        val judged = judgedAgainstStored(key, request.expectedRevision, principal.id) { existing, expected ->
            existing?.let { requireAllowed(permission, it.authorizedName) }
            if (existing != null && existing.instance.service != resource.instance.service) {
                throw CoSkyException.invalidArgument(
                    listOf(
                        Violation(
                            "resource.instance.service",
                            ViolationCode.VIOLATION_CODE_NOT_ALLOWED,
                            "An Instance stays in its service: delete it, then create it again.",
                        ),
                    ),
                )
            }
            val lease = resource.meta.lease
            if (lease != 0L && lease != existing?.meta?.lease) {
                leases.requireOwner(key.namespace, lease, principal)
            }
            Mutation.Put(resource, expected)
        }
        // Always a compare-and-set, so one that changed nothing found the object at the revision it expected.
        return checkNotNull(writtenOrNull(key, judged.applied, judged.expected))
    }

    /**
     * Applies the mutation [judge] makes once it has judged the object [key] holds, which must be the object the
     * mutation applies to:
     * - With an expected revision, the object is read as of it, and the store checks it.
     * - Without one, it is read as of the store's latest write, and the mutation is kept to it by compare-and-set. A
     *   replica that is behind would otherwise let it through to an object the replica has not seen yet. A write in
     *   between has the object judged again.
     * - A revision the store has not reached cannot match, and waiting for this replica would not change that. The
     *   store refuses it at once, with the revision the object is at, whatever this replica has seen.
     *
     * @param judge gets the object, and the revision the mutation is to expect.
     */
    private suspend fun judgedAgainstStored(
        key: ResourceKey,
        expected: Long,
        actor: String,
        judge: suspend (existing: Resource?, expected: Long) -> Mutation,
    ): Judged {
        var result: ApplyResult = ApplyResult.Conflict(0, null)
        repeat(JUDGE_ATTEMPTS) {
            val stored = store.position(key.namespace)?.revision ?: 0
            val unreached = expected > stored
            val existing = viewOf(
                key.namespace,
                when {
                    unreached -> 0
                    expected == Mutation.NO_CHECK -> stored
                    else -> expected.coerceAtLeast(0)
                },
            ).objects[key]
            val kept = when {
                unreached -> UNMATCHABLE
                expected == Mutation.NO_CHECK -> existing?.meta?.revision ?: Mutation.MUST_NOT_EXIST
                else -> expected
            }
            result = store.apply(key.namespace, listOf(judge(existing, kept)), actor)
            if (result !is ApplyResult.Conflict || expected != Mutation.NO_CHECK) {
                return Judged(result.requireApplied(key, expected), kept)
            }
        }
        // A conflict each time: this throws.
        return Judged(result.requireApplied(key, expected), expected)
    }

    /**
     * The hash of a Config is the server's to state, whatever the request says (design §7.1).
     */
    private fun withContentHash(request: PutRequest): PutRequest {
        val resource = request.resource
        if (!resource.hasConfig()) {
            return request
        }
        val sha256 = Tokens.sha256Hex(resource.config.content)
        return request.toBuilder()
            .setResource(resource.toBuilder().apply { configBuilder.setSha256(sha256) })
            .build()
    }

    /**
     * Tokens are not for writing: a ServiceAccount keeps the ones it has, whatever the request says (design §7.8). The
     * compare-and-set keeps a token created meanwhile from being lost, and reading at the revision it expects keeps a
     * replica that is behind from bringing back a token revoked since. One that must not exist has none to keep: a
     * replica that has not yet seen it deleted would otherwise hand the new account the tokens of the old.
     */
    private suspend fun withStoredTokens(request: PutRequest): PutRequest {
        val resource = request.resource
        if (!resource.hasServiceAccount()) {
            return request
        }
        val namespace = resource.key.namespace
        val stored = when (val expected = request.expectedRevision) {
            Mutation.MUST_NOT_EXIST -> null
            Mutation.NO_CHECK -> latestViewOf(namespace).objects[resource.key]
            else -> viewOf(namespace, expected).objects[resource.key]
        }
        val tokens = stored?.serviceAccount?.tokensList.orEmpty()
        return request.toBuilder()
            .setResource(resource.toBuilder().apply { serviceAccountBuilder.clearTokens().addAllTokens(tokens) })
            .setExpectedRevision(
                when {
                    request.expectedRevision != Mutation.NO_CHECK -> request.expectedRevision
                    else -> stored?.meta?.revision ?: Mutation.MUST_NOT_EXIST
                },
            )
            .build()
    }

    /**
     * Whether an account or a binding is a namespace's own is the server's to state (design D45). Only a write to one
     * that is has to be kept to what was read: the labels of any other are taken off, whatever it is by then.
     */
    private suspend fun withStoredLabels(request: PutRequest): PutRequest {
        val resource = request.resource
        if (!resource.hasServiceAccount() && !resource.hasRoleBinding()) {
            return request
        }
        // One that must not exist has none to keep, and need not wait for this replica to see it gone.
        val stored = if (request.expectedRevision == Mutation.MUST_NOT_EXIST) {
            null
        } else {
            latestViewOf(resource.key.namespace).objects[resource.key]?.takeIf { NamespaceAccounts.isManaged(it) }
        }
        val kept = request.toBuilder().setResource(NamespaceAccounts.withStoredLabels(resource, stored))
        if (stored != null && request.expectedRevision == Mutation.NO_CHECK) {
            kept.expectedRevision = stored.meta.revision
        }
        return kept.build()
    }

    private suspend fun viewOf(namespace: String, minRevision: Long): NamespaceView =
        caches.viewAt(namespace, minRevision, minRevisionTimeout)

    private suspend fun latestViewOf(namespace: String): NamespaceView = caches.latestViewAt(
        namespace,
        minRevisionTimeout
    )

    private fun matches(resource: Resource, request: ListRequest): Boolean =
        resource.kind == request.kind &&
            (request.service.isEmpty() || resource.instance.service == request.service) &&
            request.labelSelectorMap.all { (label, value) -> resource.meta.labelsMap[label] == value }

    private suspend fun apply(
        key: ResourceKey,
        mutation: Mutation,
        expected: Long,
        actor: String,
    ): ApplyResult.Applied = store.apply(key.namespace, listOf(mutation), actor).requireApplied(key, expected)

    /**
     * @param revision the object's revision after a Put.
     */
    private data class Written(val revision: Long, val changed: Boolean)

    /**
     * @param expected the revision the store compared with.
     */
    private data class Judged(val applied: ApplyResult.Applied, val expected: Long)

    private companion object {
        /** Writes in between that a write without an expected revision outlasts, before it gives up as a conflict. */
        const val JUDGE_ATTEMPTS = 3

        /** An expected revision beyond any a namespace reaches. */
        const val UNMATCHABLE = Long.MAX_VALUE
    }
}

/**
 * Violations of a message that is the field [parent] of the request.
 */
private fun List<Violation>.under(parent: String): List<Violation> = map { it.copy(field = "$parent.${it.field}") }

/**
 * @throws CoSkyException saying why a write of [key] that expected revision [expected] did not apply.
 */
internal fun ApplyResult.requireApplied(key: ResourceKey, expected: Long): ApplyResult.Applied = when (this) {
    is ApplyResult.Applied -> this
    is ApplyResult.Conflict -> throw CoSkyException.revisionConflict(key, expected, currentRevision ?: 0)
    is ApplyResult.LeaseNotFound -> throw CoSkyException.leaseNotFound(key.namespace, lease)
    ApplyResult.NamespaceNotActive -> throw CoSkyException.namespaceNotFound(key.namespace)
    ApplyResult.BatchTooLarge -> error("A single mutation cannot exceed the batch limit.")
}
