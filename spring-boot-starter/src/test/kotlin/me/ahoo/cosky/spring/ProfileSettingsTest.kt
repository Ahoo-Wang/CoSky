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
package me.ahoo.cosky.spring

import kotlinx.coroutines.runBlocking
import me.ahoo.cosky.api.v1.Resource
import me.ahoo.cosky.store.Mutation
import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.api.io.TempDir
import org.springframework.boot.autoconfigure.EnableAutoConfiguration
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.context.ConfigurableApplicationContext
import java.nio.file.Path
import kotlin.io.path.writeText

/**
 * Spring loads the imports of a document before it knows the active profiles, and resolves them again once it does. A
 * profile that has the application use another namespace or server comes too late for what is loaded by then: the
 * application must not go on with the Configs of another environment without a word.
 */
@ExtendWith(OutputCaptureExtension::class)
class ProfileSettingsTest {
    private val dev = TestCoSkyServer()
    private val prod = TestCoSkyServer()

    @TempDir
    lateinit var directory: Path

    @EnableAutoConfiguration
    class Application

    @AfterEach
    fun stop() {
        dev.close()
        prod.close()
    }

    private fun TestCoSkyServer.write(namespace: String, content: String): Unit = runBlocking {
        val config = TestCoSkyServer.config(CONFIG, content)
        val placed: Resource = config.toBuilder().apply { metaBuilder.namespace = namespace }.build()
        store.createNamespace(namespace)
        store.apply(namespace, listOf(Mutation.Put(placed)), "test")
    }

    private fun application(): ConfigurableApplicationContext =
        SpringApplicationBuilder(Application::class.java).run(
            "--spring.application.name=order",
            "--spring.grpc.server.enabled=false",
            "--spring.main.web-application-type=none",
            "--spring.config.location=file:$directory/",
            "--spring.profiles.active=prod",
            "--cosky.snapshot.enabled=false",
            "--cosky.config.load-timeout=3s",
        )

    private fun file(name: String, content: String) = directory.resolve(name).writeText(content.trimIndent())

    @Test
    fun `a profile that sets another namespace too late for its import stops the application`(output: CapturedOutput) {
        dev.write("dev", "db: dev")
        dev.write("prod", "db: prod")
        file(
            "application.yaml",
            """
            spring.config.import: "cosky:$CONFIG"
            cosky:
              endpoints: ${dev.endpoint}
              namespace: dev
              token: cosky_id_secret
            ---
            spring.config.activate.on-profile: prod
            cosky.namespace: prod
            """,
        )

        runCatching { application().close() }.isFailure.assert().isTrue()

        output.toString().assert()
            .contains("Config $CONFIG was loaded from namespace dev at ${dev.endpoint}")
            .contains("namespace prod at ${dev.endpoint}")
            .contains("spring.config.import")
            .doesNotContain("cosky_id_secret")
    }

    @Test
    fun `a profile that sets another server too late for its import stops the application`(output: CapturedOutput) {
        dev.write("shop", "db: dev")
        prod.write("shop", "db: prod")
        file(
            "application.yaml",
            """
            spring.config.import: "optional:cosky:$CONFIG"
            cosky:
              endpoints: ${dev.endpoint}
              namespace: shop
            ---
            spring.config.activate.on-profile: prod
            cosky.endpoints: ${prod.endpoint}
            """,
        )

        runCatching { application().close() }.isFailure.assert().isTrue()

        output.toString().assert()
            .contains("Config $CONFIG was loaded from namespace shop at ${dev.endpoint}")
            .contains("namespace shop at ${prod.endpoint}")
    }

    @Test
    fun `an import in the document of the profile loads with what that document sets`() {
        dev.write("shop", "db: dev")
        prod.write("prod", "db: prod")
        file(
            "application.yaml",
            """
            spring.config.activate.on-profile: dev
            spring.config.import: "cosky:$CONFIG"
            cosky:
              endpoints: ${dev.endpoint}
              namespace: shop
            ---
            spring.config.activate.on-profile: prod
            spring.config.import: "cosky:$CONFIG"
            cosky:
              endpoints: ${prod.endpoint}
              namespace: prod
            """,
        )

        application().use { it.environment.getProperty("db").assert().isEqualTo("prod") }
    }

    @Test
    fun `a namespace known only later loads what the first one does not have`() {
        dev.write("prod", "db: prod")
        file(
            "application.yaml",
            """
            spring.config.import: "optional:cosky:$CONFIG"
            cosky.endpoints: ${dev.endpoint}
            ---
            spring.config.activate.on-profile: prod
            cosky.namespace: prod
            """,
        )

        application().use { it.environment.getProperty("db").assert().isEqualTo("prod") }
    }

    @Test
    fun `a profile may set anything else`() {
        dev.write("dev", "db: dev")
        file(
            "application.yaml",
            """
            spring.config.import: "cosky:$CONFIG"
            cosky:
              endpoints: ${dev.endpoint}
              namespace: dev
            ---
            spring.config.activate.on-profile: prod
            cosky.registry.weight: 5
            """,
        )

        application().use {
            it.environment.getProperty("db").assert().isEqualTo("dev")
            it.environment.getProperty("cosky.registry.weight").assert().isEqualTo("5")
        }
    }

    @Test
    fun `a profile that turns CoSky off starts whatever else it sets, and is not warned`(output: CapturedOutput) {
        dev.write("dev", "db: dev")
        file(
            "application.yaml",
            """
            spring.config.import: "cosky:$CONFIG"
            cosky:
              endpoints: ${dev.endpoint}
              namespace: dev
            ---
            spring.config.activate.on-profile: prod
            cosky:
              enabled: false
              endpoints: ${prod.endpoint}
              namespace: elsewhere
            """,
        )

        application().use { it.environment.getProperty("cosky.enabled").assert().isEqualTo("false") }

        output.toString().assert().doesNotContain("cosky.namespace is").doesNotContain("cosky.endpoints is")
    }

    @Test
    fun `settings in the file of a profile, which no import before it sees, are warned about`(output: CapturedOutput) {
        dev.write("dev", "db: dev")
        file(
            "application.yaml",
            """
            spring.config.import: "cosky:$CONFIG"
            cosky:
              endpoints: ${dev.endpoint}
              namespace: dev
            """,
        )
        file("application-prod.yaml", "cosky:\n  namespace: prod\n  endpoints: ${prod.endpoint}")

        application().use { it.environment.getProperty("db").assert().isEqualTo("dev") }

        output.toString().assert()
            .contains("connected to ${dev.endpoint}")
            .contains("cosky.endpoints is ${prod.endpoint}")
            .contains("Config $CONFIG was loaded from namespace dev, while cosky.namespace is prod")
    }

    private companion object {
        const val CONFIG = "order.yaml"
    }
}
