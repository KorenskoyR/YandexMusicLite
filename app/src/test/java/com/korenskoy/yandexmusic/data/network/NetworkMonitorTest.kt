package com.korenskoy.yandexmusic.data.network

import android.app.Application
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetwork
import org.robolectric.shadows.ShadowNetworkCapabilities

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class NetworkMonitorTest {

    @Test
    fun isConnectedAfterLossHandlesAndroidRaceAndHandoff() {
        val wifi = "wifi_net"
        val lte = "lte_net"

        // Race: activeNetwork still points to the just-lost network with NET_CAPABILITY_INTERNET
        assertFalse(NetworkMonitor.isConnectedAfterLoss(lost = wifi, active = wifi, activeHasInternet = true))
        // Last network lost and activeNetwork cleared
        assertFalse(NetworkMonitor.isConnectedAfterLoss(lost = wifi, active = null, activeHasInternet = false))
        // Seamless Wi-Fi -> LTE handoff: activeNetwork already switched to LTE
        assertTrue(NetworkMonitor.isConnectedAfterLoss(lost = wifi, active = lte, activeHasInternet = true))
        // Replacement network lacks internet capability
        assertFalse(NetworkMonitor.isConnectedAfterLoss(lost = wifi, active = lte, activeHasInternet = false))
    }

    @Test
    fun isConnectedFlowEmitsFalseWhenActiveNetworkEqualsLostNetworkInOnLost() = runBlocking {
        val context: Context = ApplicationProvider.getApplicationContext()
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val shadowCm = shadowOf(cm)

        val net = cm.activeNetwork ?: ShadowNetwork.newInstance(100).also {
            shadowCm.setDefaultNetworkActive(true)
        }
        val caps = ShadowNetworkCapabilities.newInstance()
        shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        shadowCm.setNetworkCapabilities(net, caps)

        val monitor = NetworkMonitor(context)
        assertTrue(withTimeout(5_000) { monitor.isConnectedFlow.first { it } })

        // Wait for SharingStarted.Eagerly dispatcher to invoke registerDefaultNetworkCallback
        val callbacks = withTimeout(5_000) {
            while (shadowCm.networkCallbacks.isEmpty()) delay(10)
            shadowCm.networkCallbacks.toList()
        }
        assertTrue(callbacks.isNotEmpty())
        // Simulate Android's onLost callback arriving while activeNetwork still returns `net`
        callbacks.forEach { it.onLost(net) }

        assertFalse(withTimeout(5_000) { monitor.isConnectedFlow.first { !it } })
    }
}
