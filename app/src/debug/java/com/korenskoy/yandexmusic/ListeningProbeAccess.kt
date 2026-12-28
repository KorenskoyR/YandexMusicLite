package com.korenskoy.yandexmusic

import com.korenskoy.yandexmusic.data.history.ListeningSync
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

@EntryPoint
@InstallIn(SingletonComponent::class)
interface ListeningProbeAccess {
    fun listeningSync(): ListeningSync
    fun retrofit(): retrofit2.Retrofit
}
