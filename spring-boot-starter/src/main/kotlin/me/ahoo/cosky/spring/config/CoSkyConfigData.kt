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

package me.ahoo.cosky.spring.config

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import me.ahoo.cosky.api.VirtualThreads
import me.ahoo.cosky.api.error.CoSkyException
import me.ahoo.cosky.api.v1.ConfigFormat
import me.ahoo.cosky.api.v1.Resource
import me.ahoo.cosky.spring.CoSkyApplicationClient
import me.ahoo.cosky.spring.CoSkyProperties
import me.ahoo.cosky.spring.ConfigPlace
import org.slf4j.LoggerFactory
import org.springframework.boot.context.config.ConfigData
import org.springframework.boot.context.config.ConfigDataLoader
import org.springframework.boot.context.config.ConfigDataLoaderContext
import org.springframework.boot.context.config.ConfigDataLocation
import org.springframework.boot.context.config.ConfigDataLocationResolver
import org.springframework.boot.context.config.ConfigDataLocationResolverContext
import org.springframework.boot.context.config.ConfigDataResource
import org.springframework.boot.context.config.ConfigDataResourceNotFoundException
import org.springframework.boot.context.config.Profiles
import org.springframework.boot.context.properties.bind.Bindable
import org.springframework.boot.env.PropertiesPropertySourceLoader
import org.springframework.boot.env.YamlPropertySourceLoader
import org.springframework.core.env.MapPropertySource
import org.springframework.core.env.PropertySource
import org.springframework.core.io.ByteArrayResource
import java.util.Objects

private const val PREFIX = "cosky:"

/**
 * One Config named by `spring.config.import=cosky:<name>` (design §7.7). Spring loads one only once in a run of the
 * imports, however many imports name it: the same Config, of the same namespace, the same way. The settings it loads
 * with stay inside, since they hold the token.
 */
class CoSkyConfigDataResource internal constructor(
    val config: String,
    internal val properties: CoSkyProperties,
    internal val applicationName: String?,
    val optional: Boolean = false,
) : ConfigDataResource() {
    override fun equals(other: Any?): Boolean = other is CoSkyConfigDataResource &&
        config == other.config &&
        properties.namespace == other.properties.namespace &&
        optional == other.optional

    override fun hashCode(): Int = Objects.hash(config, properties.namespace, optional)

    /**
     * What Spring reports it by. The rest holds the token.
     */
    override fun toString(): String = "$PREFIX$config"
}

class CoSkyConfigDataLocationResolver : ConfigDataLocationResolver<CoSkyConfigDataResource> {
    override fun isResolvable(context: ConfigDataLocationResolverContext, location: ConfigDataLocation): Boolean =
        location.hasPrefix(PREFIX)

    override fun resolve(
        context: ConfigDataLocationResolverContext,
        location: ConfigDataLocation,
    ): List<CoSkyConfigDataResource> {
        val applicationName = context.binder.bind("spring.application.name", String::class.java).orElse(null)
        val config = location.getNonPrefixedValue(PREFIX)
        return listOf(CoSkyConfigDataResource(config, propertiesOf(context), applicationName, location.isOptional))
    }

    /**
     * Spring resolves each import again once it knows the active profiles, and a document of one may set another
     * namespace or server by then. What was loaded before stays, and covers the same Config of the other namespace, so
     * the application would run on the Configs of another environment without a word: it does not start instead.
     *
     * Loading only here, as Spring Cloud Config does, would put a Config above every other import of its document,
     * whatever their order, and refuse one that sets `spring.profiles.active`: applications rely on both (design §7.7).
     */
    override fun resolveProfileSpecific(
        context: ConfigDataLocationResolverContext,
        location: ConfigDataLocation,
        profiles: Profiles,
    ): List<CoSkyConfigDataResource> {
        val properties = propertiesOf(context)
        val config = location.getNonPrefixedValue(PREFIX)
        val elsewhere = context.bootstrapContext.getOrElse(CoSkyApplicationClient::class.java, null)
            ?.takeIf { properties.enabled }
            ?.loadedElsewhere(config, properties)
        if (elsewhere != null) {
            throw ConfigLoadedElsewhereException(config, elsewhere, ConfigPlace.of(properties))
        }
        return emptyList()
    }

    private fun propertiesOf(context: ConfigDataLocationResolverContext): CoSkyProperties =
        context.binder.bindOrCreate(CoSkyProperties.PREFIX, Bindable.of(CoSkyProperties::class.java))
}

/**
 * Loading blocks startup, so it runs on a virtual thread and gives up after a timeout. A Config that is not there, or
 * cannot be known without a server and a snapshot, fails startup unless the location is `optional:` (design §7.5).
 */
class CoSkyConfigDataLoader : ConfigDataLoader<CoSkyConfigDataResource> {
    override fun load(context: ConfigDataLoaderContext, resource: CoSkyConfigDataResource): ConfigData {
        val properties = resource.properties
        if (!properties.enabled) {
            return ConfigData.EMPTY
        }
        val application = CoSkyApplicationClient.of(context.bootstrapContext, properties, resource.applicationName)
        val hold = application.holdOf(properties.namespace, resource.config)
        var refusal: CoSkyException? = null
        val config = try {
            runBlocking(VirtualThreads.dispatcher) {
                withTimeoutOrNull(properties.configLoadTimeout) { hold.load() }
            }
        } catch (e: CoSkyException) {
            refusal = e
            null
        }
        // Also when there is nothing: an optional Config that appears later is a change too.
        application.markImported(this, properties.namespace, resource.config, config)
        val loaded = config ?: if (resource.optional) null else kept(application, resource, refusal)
        val current = loaded?.let { parse(resource.config, it) }.orEmpty()
        val names = current.mapTo(HashSet()) { it.name }
        val gone = application.addSources(properties.namespace, resource.config, names, loaded) - names
        if (loaded == null && gone.isEmpty() && resource.optional) {
            throw ConfigDataResourceNotFoundException(resource, refusal)
        }
        // A refresh only adds and replaces property sources, so what no longer exists has to be replaced by nothing.
        // Every time, since a refresh that failed kept what it should have replaced.
        return ConfigData(current + gone.map { MapPropertySource(it, emptyMap()) })
    }

    /**
     * What a required Config that is not there leaves. At startup there is nothing to fall back on, so it fails. In a
     * refresh it keeps what it was last loaded from, if anything (design §7.7): failing would also keep every other
     * import from refreshing for as long as it stays away.
     */
    private fun kept(
        application: CoSkyApplicationClient,
        resource: CoSkyConfigDataResource,
        refusal: CoSkyException?,
    ): Resource? {
        if (!application.handedOver) {
            throw ConfigDataResourceNotFoundException(resource, refusal)
        }
        log.warn(
            "Config {} is required, and {}: the application keeps what it held until it is back.",
            resource,
            refusal?.let { "refused: ${it.message}" } ?: "not there",
        )
        return application.lastLoaded(resource.properties.namespace, resource.config)
    }

    private fun parse(name: String, config: Resource): List<PropertySource<*>> {
        val content = ByteArrayResource(config.config.contentBytes.toByteArray())
        val sourceName = "$PREFIX$name"
        return when (config.config.format) {
            ConfigFormat.CONFIG_FORMAT_PROPERTIES ->
                PropertiesPropertySourceLoader().load(sourceName, ByteArrayResource(escaped(config.config.content)))

            // JSON is a subset of YAML, so one parser serves both.
            ConfigFormat.CONFIG_FORMAT_YAML, ConfigFormat.CONFIG_FORMAT_JSON ->
                YamlPropertySourceLoader().load(sourceName, content)

            else -> listOf(MapPropertySource(sourceName, mapOf(name to config.config.content)))
        }
    }

    /**
     * The loader reads ISO-8859-1, as is the tradition of `.properties` files, so everything else goes in as an escape.
     */
    private fun escaped(content: String): ByteArray = buildString(content.length) {
        content.forEach { char ->
            if (char.code < FIRST_NON_ASCII) append(char) else append("\\u%04x".format(char.code))
        }
    }.encodeToByteArray()

    private companion object {
        const val FIRST_NON_ASCII = 128
        val log = LoggerFactory.getLogger(CoSkyConfigDataLoader::class.java)
    }
}
