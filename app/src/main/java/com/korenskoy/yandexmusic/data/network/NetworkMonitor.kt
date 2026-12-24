package com.korenskoy.yandexmusic.data.network

import java.util.concurrent.TimeUnit
import okhttp3.Request
import okhttp3.OkHttpClient
import android.util.Log
import java.io.IOException
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.withContext
import com.korenskoy.yandexmusic.data.player.DeliveryRoute
import com.korenskoy.yandexmusic.data.player.DeliveryTransport
import kotlinx.coroutines.flow.MutableStateFlow
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class NetworkMonitor @Inject constructor(
    @ApplicationContext private val context: Context
) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val connectivityManager =
        context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    fun isCurrentlyConnected(): Boolean = hasActiveInternetExcluding(null)

    private fun hasActiveInternetExcluding(lost: Network?): Boolean {
        return try {
            val activeNetwork = connectivityManager.activeNetwork ?: return false
            val caps = connectivityManager.getNetworkCapabilities(activeNetwork)
            val hasInternet = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
            isConnectedAfterLoss(lost, activeNetwork, hasInternet)
        } catch (e: Exception) {
            Log.e("NetworkMonitor", "Unexpected error", e)
            false
        }
    }

    private val _route = MutableStateFlow(DeliveryRoute())
    internal val route: StateFlow<DeliveryRoute> = _route

    private fun reportRoute(network: Network?, caps: NetworkCapabilities?) {
        val transport = when {
            network == null -> DeliveryTransport.NONE
            caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true -> DeliveryTransport.WIFI
            caps?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true -> DeliveryTransport.ETHERNET
            caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true -> DeliveryTransport.CELLULAR
            else -> DeliveryTransport.OTHER
        }
        val fixed = transport == DeliveryTransport.WIFI || transport == DeliveryTransport.ETHERNET
        val metered = !fixed || caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) != true
        _route.value = DeliveryRoute(
            network?.networkHandle ?: 0L, metered,
            metered && runCatching { connectivityManager.restrictBackgroundStatus == ConnectivityManager.RESTRICT_BACKGROUND_STATUS_ENABLED }.getOrDefault(false),
            caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true,
            transport
        )
    }

    private val restrictions = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: Context, intent: android.content.Intent) {
            val network = connectivityManager.activeNetwork
            reportRoute(network, network?.let(connectivityManager::getNetworkCapabilities))
        }
    }

    val isConnectedFlow: StateFlow<Boolean> = callbackFlow {
        // A callback can arrive before registration finishes. A stale activeNetwork
        // snapshot must never supersede an event, especially onLost during startup.
        val callback = object : ConnectivityManager.NetworkCallback() {
            private var receivedEvent = false

            @Synchronized
            fun publishInitial(network: Network?, caps: NetworkCapabilities?) {
                if (receivedEvent) return
                reportRoute(network, caps)
                trySend(caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true)
            }

            @Synchronized
            fun publishFallback() {
                if (!receivedEvent) trySend(true)
            }

            @Synchronized
            override fun onAvailable(network: Network) {
                super.onAvailable(network)
                receivedEvent = true
                reportRoute(network, null)
                trySend(true)
            }

            // On Android 7–16, activeNetwork may still point to the lost network inside onLost(); exclude it while keeping Wi-Fi <-> LTE handoffs.
            @Synchronized
            override fun onLost(network: Network) {
                super.onLost(network)
                receivedEvent = true
                if (_route.value.network == network.networkHandle) reportRoute(null, null)
                trySend(hasActiveInternetExcluding(network))
            }

            @Synchronized
            override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                super.onCapabilitiesChanged(network, networkCapabilities)
                receivedEvent = true
                reportRoute(network, networkCapabilities)
                val hasInternet = networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                trySend(hasInternet || hasActiveInternetExcluding(network))
            }
        }

        try {
            connectivityManager.registerDefaultNetworkCallback(callback)
            androidx.core.content.ContextCompat.registerReceiver(
                context, restrictions, android.content.IntentFilter(ConnectivityManager.ACTION_RESTRICT_BACKGROUND_CHANGED),
                androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED
            )

            val activeNetwork = connectivityManager.activeNetwork
            callback.publishInitial(activeNetwork, activeNetwork?.let(connectivityManager::getNetworkCapabilities))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e("NetworkMonitor", "Unexpected error", e)
            callback.publishFallback()
        }

        awaitClose {
            runCatching { context.unregisterReceiver(restrictions) }
            try {
                connectivityManager.unregisterNetworkCallback(callback)
            } catch (e: Exception) {
                Log.e("NetworkMonitor", "Unexpected error", e)
            }
        }
    }.distinctUntilChanged().stateIn(scope, SharingStarted.Eagerly, isCurrentlyConnected())

    /** Its own small client: no account token, no cache; the connections of the app's client are not waited for. */
    private val probeClient by lazy { OkHttpClient.Builder().followRedirects(false).retryOnConnectionFailure(false).build() }

    /**
     * Does Yandex's music server answer at all? The way the music itself goes: every address of the name (a
     * network that hands out an IPv6 address with no IPv6 route behind it is common on boxes and head units),
     * the system's proxy and DNS. A bare socket to the first address said "no server" on such networks forever.
     */
    suspend fun isYandexReachable(timeoutMs: Int = 1500): Boolean = withContext(Dispatchers.IO) {
        answers(probeClient, PROBE_URL, timeoutMs)
    }

    /** Any answer from [url] (a server of streams): with no data to speak of, nothing of the account sent. */
    suspend fun isReachable(url: String, timeoutMs: Int = 1500): Boolean = withContext(Dispatchers.IO) {
        answers(probeClient, url, timeoutMs)
    }

    companion object {
        private const val PROBE_URL = "https://api.music.yandex.net/"

        internal fun <T> isConnectedAfterLoss(lost: T?, active: T?, activeHasInternet: Boolean): Boolean =
            active != null && active != lost && activeHasInternet

        /** Any HTTP answer, even an error page, means the server is there. */
        internal fun answers(client: OkHttpClient, url: String, timeoutMs: Int): Boolean = try {
            client.newBuilder()
                .connectTimeout(timeoutMs.toLong(), TimeUnit.MILLISECONDS)
                .callTimeout(timeoutMs.toLong(), TimeUnit.MILLISECONDS)
                .build()
                .newCall(Request.Builder().url(url).head().build())
                .execute()
                .use { true }
        } catch (e: IOException) {
            // Unreachable, timed out or refused: all the same here
            Log.d("NetworkMonitor", "No answer from $url: ${e.message}")
            false
        }
    }
}
