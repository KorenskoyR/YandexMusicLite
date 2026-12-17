package com.korenskoy.yandexmusic

import org.robolectric.annotation.Config
import org.robolectric.pluginapi.Sdk
import org.robolectric.pluginapi.UsesSdk
import org.robolectric.pluginapi.config.ConfigurationStrategy
import org.robolectric.plugins.DefaultSdkPicker
import org.robolectric.plugins.SdkCollection
import java.util.Properties
import javax.annotation.Priority
import javax.inject.Inject

/**
 * Restricts the `-PauditSdks` filter to the 5-SDK parameterized `LayoutAuditPart*Test` shards so
 * targeted `@Config(sdk = [27])`, `[28]`, and `[33]` regression tests always execute instead of
 * being silently skipped by a global `robolectric.enabledSdks=35`.
 */
@Priority(1)
class AuditSdkPicker @Inject constructor(
    sdkCollection: SdkCollection,
    systemProperties: Properties
) : DefaultSdkPicker(sdkCollection, systemProperties) {

    private val auditSdks: Set<Int> = systemProperties.getProperty("auditSdks", "35")
        .split(',')
        .mapNotNull { it.trim().toIntOrNull() }
        .toSet()
        .ifEmpty { setOf(35) }

    override fun selectSdks(
        configuration: ConfigurationStrategy.Configuration,
        usesSdk: UsesSdk
    ): List<Sdk> {
        val selected = super.selectSdks(configuration, usesSdk)
        val config = configuration.get(Config::class.java)
        if (config == null || config.sdk.toSet() != AUDIT_MATRIX_SDKS) return selected
        return selected.filter { it.apiLevel in auditSdks }
    }

    private companion object {
        val AUDIT_MATRIX_SDKS = setOf(28, 30, 33, 35, 36)
    }
}
