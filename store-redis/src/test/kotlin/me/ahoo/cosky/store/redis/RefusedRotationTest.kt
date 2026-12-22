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
package me.ahoo.cosky.store.redis

import io.lettuce.core.RedisCommandExecutionException
import io.lettuce.core.codec.StringCodec
import io.lettuce.core.output.StatusOutput
import io.lettuce.core.protocol.AsyncCommand
import io.lettuce.core.protocol.Command
import io.lettuce.core.protocol.CommandType
import io.lettuce.core.pubsub.StatefulRedisPubSubConnection
import io.lettuce.core.pubsub.api.sync.RedisPubSubCommands
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.cosky.store.Position
import me.ahoo.cosky.store.TimelineDivergedException
import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import java.lang.reflect.Proxy
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A primary that takes no writes without its replicas (`min-replicas-to-write`), as one just promoted, still answers
 * reads: a follower finds that the timeline forked, and cannot have the epoch replaced yet.
 */
class RefusedRotationTest {
    private val asked = mutableListOf<String>()

    private val commands = commandsAnswering { method, args ->
        check(method.name == "evalsha") { "Only evalsha was expected, not ${method.name}." }
        // By their keys: tail.lua reads the log as well, epoch_rotate.lua only what it replaces.
        val script = if ((args[2] as Array<*>).size == TAIL_KEYS) "tail" else "rotate"
        asked += script
        command().apply {
            when {
                script == "tail" -> complete(reply("DIVERGED"))
                asked.count { it == "rotate" } <= REFUSALS -> completeExceptionally(
                    RedisCommandExecutionException("NOREPLICAS Not enough good replicas to write."),
                )
                else -> complete(reply("replaced", "7"))
            }
        }
    }

    private val store = RedisStore(
        commands,
        hints(),
        tailPollInterval = 10.milliseconds,
    )

    @Test
    fun `a fork ends the changes only once the epoch is replaced`() = runBlocking<Unit> {
        val failure = withTimeout(5.seconds) {
            runCatching { store.changes("prod", Position("forked", 9)).collect {} }.exceptionOrNull()
        }

        // Ending before would forget the position that found the fork, which the revision may since have grown past.
        failure.assert().isInstanceOf(TimelineDivergedException::class.java)
        (failure as TimelineDivergedException).current.assert().isEqualTo(Position("replaced", 7))
        asked.assert().containsExactly("tail", "rotate", "tail", "rotate", "tail", "rotate")
    }

    /** A subscription that never brings a hint. */
    private fun hints(): StatefulRedisPubSubConnection<String, ByteArray> {
        val subscribing = answering<RedisPubSubCommands<String, ByteArray>> { null }
        return answering { method -> subscribing.takeIf { method == "sync" } }
    }

    private inline fun <reified T> answering(crossinline answer: (method: String) -> Any?): T =
        Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, _ ->
            answer(method.name)
        } as T

    private fun reply(vararg fields: String): List<Any?> = fields.map { it.encodeToByteArray() }

    @Suppress("UNCHECKED_CAST")
    private fun command(): AsyncCommand<String, ByteArray, Any?> =
        AsyncCommand(
            Command(CommandType.EVALSHA, StatusOutput(StringCodec.UTF8))
        ) as AsyncCommand<String, ByteArray, Any?>

    private companion object {
        const val TAIL_KEYS = 4
        const val REFUSALS = 2
    }
}
