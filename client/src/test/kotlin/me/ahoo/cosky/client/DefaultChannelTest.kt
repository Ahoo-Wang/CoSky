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

import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder
import io.grpc.stub.StreamObserver
import me.ahoo.cosky.api.v1.LeaseServiceGrpc
import me.ahoo.cosky.api.v1.RevokeRequest
import me.ahoo.cosky.api.v1.RevokeResponse
import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import java.util.concurrent.TimeUnit

/**
 * The channel a client builds by default runs over Java's NIO, whose event loops are the client's own, and not over
 * epoll, whose loop spun at a whole core in Kubernetes when the server went away and after the client reconnected.
 */
class DefaultChannelTest {
    @Test
    fun `the default channel reaches a server over the client's NIO event loops`() {
        val server = NettyServerBuilder.forPort(0)
            .addService(object : LeaseServiceGrpc.LeaseServiceImplBase() {
                override fun revoke(request: RevokeRequest, responseObserver: StreamObserver<RevokeResponse>) {
                    responseObserver.onNext(RevokeResponse.getDefaultInstance())
                    responseObserver.onCompleted()
                }
            })
            .build()
            .start()
        val endpoint = "localhost:${server.port}"
        val channel = CoSkyClientOptions(listOf(endpoint)).channelFactory(endpoint)
        try {
            LeaseServiceGrpc.newBlockingStub(channel).withDeadlineAfter(10, TimeUnit.SECONDS)
                .revoke(RevokeRequest.newBuilder().setNamespace("default").setLease(1).build())
                .assert().isEqualTo(RevokeResponse.getDefaultInstance())
            Thread.getAllStackTraces().keys.map { it.name }.filter { it.startsWith("cosky-grpc-nio") }
                .assert().isNotEmpty()
        } finally {
            channel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS)
            server.shutdownNow().awaitTermination(5, TimeUnit.SECONDS)
        }
    }
}
