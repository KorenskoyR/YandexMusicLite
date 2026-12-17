package com.korenskoy.yandexmusic.di

import com.korenskoy.yandexmusic.data.network.TimeSync
import com.korenskoy.yandexmusic.data.network.YandexMusicApi
import android.content.Context
import retrofit2.converter.kotlinx.serialization.asConverterFactory
import com.korenskoy.yandexmusic.BuildConfig
import com.korenskoy.yandexmusic.data.network.AuthInterceptor
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import kotlinx.serialization.json.Json
import okhttp3.Cache
import okhttp3.ConnectionPool
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.logging.HttpLoggingInterceptor
import retrofit2.Retrofit
import java.io.File
import java.util.concurrent.TimeUnit
import javax.inject.Qualifier
import javax.inject.Singleton

/** The client for GitHub: everything that isn't Yandex must not see the Yandex token. */
@Qualifier
annotation class UpdateClient

/** Shared pooled OkHttp client for Media3 audio streaming (no Auth header, no HTTP disk cache). */
@Qualifier
annotation class StreamClient

@Module
@InstallIn(SingletonComponent::class)
object NetworkModule {

    @Provides
    @Singleton
    fun provideJson(): Json = Json {
        ignoreUnknownKeys = true
        coerceInputValues = true
        isLenient = true
    }

    @Provides
    @Singleton
    fun provideOkHttpClient(
        authInterceptor: AuthInterceptor,
        @ApplicationContext context: Context
    ): OkHttpClient {
        val loggingInterceptor = HttpLoggingInterceptor().apply {
            level = if (BuildConfig.DEBUG) HttpLoggingInterceptor.Level.HEADERS else HttpLoggingInterceptor.Level.NONE
            // Never print the OAuth token, even in debug logcat
            redactHeader("Authorization")
            redactHeader("Cookie")
        }

        val cacheSize = 20L * 1024 * 1024 // 20 MB
        val cache = Cache(File(context.cacheDir, "http_cache"), cacheSize)

        return OkHttpClient.Builder()
            .addInterceptor(authInterceptor)
            .addInterceptor(loggingInterceptor)
            // Network interceptor so cached OkHttp responses never rewind TimeSync with stale Date headers.
            .addNetworkInterceptor { chain ->
                val request = chain.request()
                val response = chain.proceed(request)
                if (AuthInterceptor.isYandexHost(request.url.host)) {
                    TimeSync.updateFromHttpDate(response.header("Date"))
                }
                response
            }
            .connectionPool(ConnectionPool(5, 3, TimeUnit.MINUTES))
            .cache(cache)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .build()
    }

    /** The shared client with its cache, pool and timeouts, minus the Yandex auth headers. */
    @Provides
    @Singleton
    @UpdateClient
    fun provideUpdateClient(client: OkHttpClient): OkHttpClient =
        client.newBuilder()
            .apply { interceptors().removeAll { it is AuthInterceptor } }
            .build()

    /** Shared audio streaming client with pooled HTTP/2 sockets, longer read timeout and no HTTP cache. */
    @Provides
    @Singleton
    @StreamClient
    fun provideStreamClient(client: OkHttpClient): OkHttpClient =
        client.newBuilder()
            .apply {
                interceptors().removeAll { it is AuthInterceptor || it is HttpLoggingInterceptor }
            }
            .followRedirects(true)
            .followSslRedirects(true)
            .cache(null)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .build()

    @Provides
    @Singleton
    fun provideRetrofit(okHttpClient: OkHttpClient, json: Json): Retrofit {
        val contentType = "application/json".toMediaType()
        return Retrofit.Builder()
            .baseUrl("https://api.music.yandex.net/")
            .client(okHttpClient)
            .addConverterFactory(json.asConverterFactory(contentType))
            .build()
    }

    @Provides
    @Singleton
    fun provideYandexMusicApi(retrofit: Retrofit): YandexMusicApi {
        return retrofit.create(YandexMusicApi::class.java)
    }
}
