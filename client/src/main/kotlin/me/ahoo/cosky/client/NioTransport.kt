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

package me.ahoo.cosky.client

import io.grpc.netty.shaded.io.netty.channel.EventLoopGroup
import io.grpc.netty.shaded.io.netty.channel.MultiThreadIoEventLoopGroup
import io.grpc.netty.shaded.io.netty.channel.nio.NioIoHandler
import io.grpc.netty.shaded.io.netty.util.concurrent.DefaultThreadFactory

/**
 * The NIO event loops of the default channels, shared by every client in the JVM. A client holds a connection or two
 * at a time, so two threads are plenty. They are daemons and live as long as the JVM, as gRPC's own shared loops do: a
 * channel does not own the loops it is given, and no client can know it is the last.
 */
internal object NioTransport {
    private const val THREADS = 2

    val group: EventLoopGroup by lazy {
        MultiThreadIoEventLoopGroup(THREADS, DefaultThreadFactory("cosky-grpc-nio", true), NioIoHandler.newFactory())
    }
}
