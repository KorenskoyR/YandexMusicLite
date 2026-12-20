package com.korenskoy.yandexmusic.data.podcast

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Protocol
import java.io.IOException
import java.net.InetAddress
import java.net.Proxy
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit

/** Exact official audio only, with TLS unchanged. Route virtual addresses through the network that assigned them. */
internal object RadioTVpnRoute {
    private const val HOST = "cdn.radio-t.com"

    internal fun fakeIpv4(address: InetAddress): Boolean = address.address.let {
        it.size == 4 && (it[0].toInt() and 255) == 198 && (it[1].toInt() and 255) in 18..19
    }

    internal fun vpnAddresses(hostname: String, addresses: List<InetAddress>): List<InetAddress> {
        if (hostname != HOST) throw UnknownHostException("Только официальный аудиосервер Радио-Т")
        return if (addresses.isNotEmpty() && addresses.all(::fakeIpv4)) addresses
            else PodcastNetwork.publicCandidates(addresses, hostname)
    }

    fun onActiveVpn(context: Context): OkHttpClient? {
        val manager = context.getSystemService(ConnectivityManager::class.java) ?: return null
        val network = manager.activeNetwork ?: return null
        fun stillActive(): Boolean =
            manager.activeNetwork == network && manager.getNetworkCapabilities(network)?.let {
                it.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                    it.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            } == true
        if (!stillActive()) return null
        // New isolated session, no cookies/credentials, no redirect, no custom trust or hostname verifier.
        return OkHttpClient.Builder().proxy(Proxy.NO_PROXY).socketFactory(network.socketFactory)
            .protocols(listOf(Protocol.HTTP_1_1)).followRedirects(false).followSslRedirects(false)
            .retryOnConnectionFailure(false).connectTimeout(7, TimeUnit.SECONDS).readTimeout(5, TimeUnit.SECONDS)
            .dns(object : Dns {
                override fun lookup(hostname: String): List<InetAddress> {
                    if (hostname != HOST || !stillActive()) throw UnknownHostException("Активный VPN изменился")
                    return vpnAddresses(hostname, network.getAllByName(hostname).toList())
                }
            })
            .addInterceptor { chain ->
                val request = chain.request()
                if (request.method != "GET" || !RadioTOfficial.supportsAudio(request.url) || !stillActive()) {
                    throw IOException("Маршрут Радио-Т через активный VPN недоступен")
                }
                val outgoing = okhttp3.Request.Builder().url(request.url).also { builder ->
                    for (header in listOf("Range", "If-Range", "Accept-Encoding", "User-Agent")) {
                        request.header(header)?.let { builder.header(header, it) }
                    }
                }.build()
                chain.proceed(outgoing)
            }.build()
    }
}
