package com.korenskoy.yandexmusic.data.repository

import com.korenskoy.yandexmusic.data.network.YandexMusicApi
import com.korenskoy.yandexmusic.domain.repository.AccountSession
import java.io.IOException
import retrofit2.HttpException

internal enum class Delivery { SENT, RETRY, REFUSED }

/** One serialized pass, one fresh read per list. The queue contains at most one action per track. */
internal class ReactionDelivery(private val api: YandexMusicApi, private val login: AccountSession) {
    private val snapshots = mutableMapOf<String, Set<String>>()

    private suspend fun contains(collection: String, id: String): Boolean {
        login.checkCurrent()
        val known = snapshots.getOrPut(collection) {
            val response = api.getReactionState(login.uid, collection, login)
            val state = response.result?.takeIf { response.error == null }
            if (state == null || state.library == null && state.directTracks.isEmpty()) {
                throw IOException("Incomplete reaction state")
            }
            val owner = state.library?.uid ?: state.uid
            if (owner != null && login.uid != "me" && owner.toString().trim('"') != login.uid) {
                throw IOException("Unexpected reaction owner")
            }
            state.allTracks.mapTo(hashSetOf()) { it.idString }
        }
        return id in known
    }

    private suspend fun removeLike(id: String): Boolean {
        val removed = api.unlikeTrack(login.uid, id, login)
        return removed.error == null && removed.result != null
    }

    suspend fun send(change: PendingReaction, retry: Boolean = false, previouslyLiked: Boolean = true): Delivery {
        val id = change.trackId
        val uid = login.uid
        var reading = retry
        return try {
            val liked = if (retry) contains("likes", id) else previouslyLiked
            val disliked = retry && change.kind == PendingReaction.Kind.DISLIKE && contains("dislikes", id)
            reading = false
            login.checkCurrent()
            val response = when (change.kind) {
                PendingReaction.Kind.LIKE -> if (retry && liked) return Delivery.SENT else api.likeTrack(uid, id, login)
                PendingReaction.Kind.UNLIKE -> if (retry && !liked) return Delivery.SENT else api.unlikeTrack(uid, id, login)
                PendingReaction.Kind.DISLIKE -> {
                    if (liked && !removeLike(id)) return Delivery.RETRY
                    login.checkCurrent()
                    if (disliked) return Delivery.SENT
                    api.dislikeTrack(uid, id, login)
                }
            }
            when {
                response.error != null -> Delivery.REFUSED
                response.result == null -> Delivery.RETRY
                else -> Delivery.SENT
            }
        } catch (e: HttpException) {
            if (reading || LibraryRepository.isRetryableHttpCode(e.code()) || e.code() in setOf(401, 408)) {
                Delivery.RETRY
            } else {
                Delivery.REFUSED
            }
        } catch (_: IOException) {
            Delivery.RETRY
        } catch (_: IllegalArgumentException) {
            Delivery.RETRY
        }
    }
}
