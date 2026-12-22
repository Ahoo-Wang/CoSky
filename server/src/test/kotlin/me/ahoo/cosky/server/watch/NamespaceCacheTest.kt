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

package me.ahoo.cosky.server.watch

import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.cosky.api.v1.ConfigFormat
import me.ahoo.cosky.api.v1.Resource
import me.ahoo.cosky.api.v1.configSpec
import me.ahoo.cosky.api.v1.objectMeta
import me.ahoo.cosky.api.v1.resource
import me.ahoo.cosky.server.observe.CoSkyMetrics
import me.ahoo.cosky.store.ChangeBatch
import me.ahoo.cosky.store.Mutation
import me.ahoo.cosky.store.Position
import me.ahoo.cosky.store.RevisionGoneException
import me.ahoo.cosky.store.Store
import me.ahoo.cosky.store.StoreUnavailableException
import me.ahoo.cosky.store.memory.MemoryStore
import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class NamespaceCacheTest {
    private val registry = SimpleMeterRegistry()

    /**
     * A read that fails on demand, which is what a failover looks like from a follower. And an epoch that cannot be
     * replaced on demand, as on a primary that takes no writes without its replicas (`min-replicas-to-write`).
     */
    private class FlakyStore(private val delegate: Store) : Store by delegate {
        val failing = MutableStateFlow(false)
        val refusing = MutableStateFlow(false)
        val refused = MutableStateFlow(0)

        override suspend fun rotateEpoch(namespace: String, expected: String): Position {
            if (refusing.value) {
                refused.value += 1
                throw StoreUnavailableException("Redis: NOREPLICAS Not enough good replicas to write.")
            }
            return delegate.rotateEpoch(namespace, expected)
        }

        override fun changes(namespace: String, from: Position): Flow<ChangeBatch> = merge(
            delegate.changes(namespace, from),
            flow {
                failing.first { it }
                failing.value = false
                error("The read failed.")
            },
        )
    }

    @Test
    fun `a store that went back while a read failed counts as a lost timeline`() = runBlocking<Unit> {
        val memory = MemoryStore(keepRevisions = 16)
        val store = FlakyStore(memory)
        memory.createNamespace(NAMESPACE)
        memory.apply(NAMESPACE, listOf(Mutation.Put(config("1"))), "test")
        memory.apply(NAMESPACE, listOf(Mutation.Put(config("2"))), "test")
        val cache = NamespaceCache(NAMESPACE, store, WINDOW)
        withTimeout(10.seconds) {
            val following = launch { cache.run() }
            val before = cache.views.first { it != null && it.revision == 2L }!!

            store.failing.value = true
            delay(100.milliseconds)
            memory.loseWritesAfter(NAMESPACE, 1)

            // Under the same epoch a watcher at revision 2 would skip what the store writes as revision 2 next.
            val after = cache.views.first { it != null && it.revision == 1L }!!
            after.epoch.assert().isNotEqualTo(before.epoch)
            following.cancel()
        }
    }

    /**
     * A cache at revision 2, whose store went back to 1 and refuses to replace the epoch.
     */
    private fun refusedRotation(
        block: suspend (memory: MemoryStore, store: FlakyStore, cache: NamespaceCache, before: NamespaceView) -> Unit,
    ) = runBlocking<Unit> {
        val memory = MemoryStore(keepRevisions = 16)
        val store = FlakyStore(memory)
        memory.createNamespace(NAMESPACE)
        memory.apply(NAMESPACE, listOf(Mutation.Put(config("1"))), "test")
        memory.apply(NAMESPACE, listOf(Mutation.Put(config("lost"))), "test")
        val cache = NamespaceCache(NAMESPACE, store, WINDOW, metrics = CoSkyMetrics(registry))
        withTimeout(10.seconds) {
            val following = launch { cache.run() }
            val before = cache.views.first { it != null && it.revision == 2L }!!
            store.refusing.value = true
            store.failing.value = true
            delay(100.milliseconds)
            memory.loseWritesAfter(NAMESPACE, 1)
            store.refused.first { it > 0 }

            block(memory, store, cache, before)
            following.cancel()
        }
    }

    @Test
    fun `the view stays while the epoch of a lost timeline cannot be replaced`() =
        refusedRotation { _, store, cache, before ->
            store.refused.first { it > 1 }
            cache.views.value.assert().isSameAs(before)

            store.refusing.value = false
            val after = cache.views.first { it != null && it.revision == 1L }!!
            after.epoch.assert().isNotEqualTo(before.epoch)
            // One loss of writes, however often it took to replace the epoch.
            registry.get("cosky_revision_regression_total").counter().count().assert().isEqualTo(1.0)
        }

    @Test
    fun `a lost timeline is not forgotten once the revision has grown back`() =
        refusedRotation { memory, store, cache, before ->
            memory.apply(NAMESPACE, listOf(Mutation.Put(config("2"))), "test")
            store.refusing.value = false

            // Under the same epoch a watcher at revision 2 would keep what was lost, and never see this revision 2.
            val after = cache.views.first { it != null && it !== before }!!
            after.objects.values.single().config.content.assert().isEqualTo("2")
            after.epoch.assert().isNotEqualTo(before.epoch)
        }

    /**
     * Reloads, reading an object ahead of where it loads, at the worst moment for anti-entropy: after its scan and
     * the position after it, before it picks the view to compare with.
     */
    private class ReloadingStore(private val delegate: Store) : Store by delegate {
        val reload = MutableStateFlow(false)
        val tailHeld = MutableStateFlow(false)

        @Volatile
        var writeAhead: (suspend () -> Unit)? = null

        @Volatile
        var onPosition: (suspend () -> Unit)? = null

        @Volatile
        var positionsBeforeHook = 0

        override suspend fun position(namespace: String): Position? {
            val position = delegate.position(namespace)
            val hook = onPosition
            if (hook != null && --positionsBeforeHook == 0) {
                onPosition = null
                hook()
            }
            return position
        }

        override fun readAll(namespace: String): Flow<Resource> = flow {
            writeAhead?.let {
                writeAhead = null
                it()
            }
            emitAll(delegate.readAll(namespace))
        }

        override fun changes(namespace: String, from: Position): Flow<ChangeBatch> = merge(
            delegate.changes(namespace, from).onEach { tailHeld.first { !it } },
            flow {
                reload.first { it }
                reload.value = false
                throw RevisionGoneException(from.revision)
            },
        )
    }

    @Test
    fun `objects a reload read ahead of its position are no drift`() = runBlocking<Unit> {
        val memory = MemoryStore()
        val store = ReloadingStore(memory)
        memory.createNamespace(NAMESPACE)
        memory.apply(NAMESPACE, listOf(Mutation.Put(config("1"))), "test")
        val cache = NamespaceCache(NAMESPACE, store, WINDOW)
        withTimeout(10.seconds) {
            val following = launch { cache.run() }
            val epoch = cache.views.first { it != null && it.revision == 1L }!!.epoch
            // Right after the check has read where the store is after its scan.
            store.positionsBeforeHook = 2
            store.onPosition = {
                store.writeAhead = { memory.apply(NAMESPACE, listOf(Mutation.Put(config("ahead"))), "test") }
                store.tailHeld.value = true
                store.reload.value = true
                cache.views.first { view -> view?.objects?.values?.any { it.config.content == "ahead" } == true }
            }

            val checking = async { cache.checkAgainstStore() }
            delay(200.milliseconds)
            store.tailHeld.value = false

            checking.await().assert().isFalse()
            checkNotNull(memory.position(NAMESPACE)).epoch.assert().isEqualTo(epoch)
            following.cancel()
        }
    }

    private fun config(value: String) = resource {
        meta = objectMeta {
            namespace = NAMESPACE
            name = "a"
        }
        config = configSpec {
            format = ConfigFormat.CONFIG_FORMAT_TEXT
            content = value
        }
    }

    private companion object {
        const val NAMESPACE = "flaky"
        const val WINDOW = 16
    }
}
