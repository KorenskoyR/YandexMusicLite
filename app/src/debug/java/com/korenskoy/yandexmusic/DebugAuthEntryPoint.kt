package com.korenskoy.yandexmusic

import com.korenskoy.yandexmusic.domain.repository.AuthRepository
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

/** Debug-only Hilt entry point used by instrumentation tests to seed or clear auth state without reflection. */
@EntryPoint
@InstallIn(SingletonComponent::class)
interface DebugAuthEntryPoint {
    fun authRepository(): AuthRepository
}
