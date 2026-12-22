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

import me.ahoo.cosky.spring.ConfigPlace
import org.springframework.boot.diagnostics.AbstractFailureAnalyzer
import org.springframework.boot.diagnostics.FailureAnalysis

/**
 * A Config was loaded from one place before the settings that say another were known (design §7.7).
 */
internal class ConfigLoadedElsewhereException(config: String, loaded: ConfigPlace, now: ConfigPlace) :
    IllegalStateException(
        "Config $config was loaded from $loaded, while cosky.namespace and cosky.endpoints now say $now.",
    )

/**
 * Says why, and where to put the settings for the import to load with them.
 */
internal class ConfigLoadedElsewhereFailureAnalyzer : AbstractFailureAnalyzer<ConfigLoadedElsewhereException>() {
    override fun analyze(rootFailure: Throwable, cause: ConfigLoadedElsewhereException): FailureAnalysis =
        FailureAnalysis(
            "${cause.message} Spring loads the imports of a document before it knows the active profiles, so what " +
                "the document of a profile sets came too late for this one.",
            "Move spring.config.import into the documents that set cosky.* for each profile, or set " +
                "cosky.namespace and cosky.endpoints where every import sees them, as in the environment " +
                "(COSKY_NAMESPACE, COSKY_ENDPOINTS).",
            cause,
        )
}
