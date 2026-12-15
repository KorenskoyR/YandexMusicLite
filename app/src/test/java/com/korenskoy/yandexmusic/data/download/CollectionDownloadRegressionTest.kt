package com.korenskoy.yandexmusic.data.download

import androidx.work.ExistingWorkPolicy
import androidx.work.WorkInfo
import androidx.work.workDataOf
import com.korenskoy.yandexmusic.presentation.main.CollectionDownloadDecision
import com.korenskoy.yandexmusic.presentation.main.CollectionDownloadRules
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.UUID

/**
 * Regression suite for «Скачать всю коллекцию» button, WorkManager queue replacement,
 * first-run outcome emission, and LikedTracksDownloadWorker likes sync rules.
 */
class CollectionDownloadRegressionTest {

    @Test
    fun collectionDownloadRulesCoverEveryButtonPressCase() {
        assertEquals(
            CollectionDownloadDecision.BlockedNoPlus,
            CollectionDownloadRules.decide(plusBlocked = true, isRunning = false, likedCount = 10, missingCount = 10, online = true)
        )
        assertEquals(
            CollectionDownloadDecision.AlreadyRunning,
            CollectionDownloadRules.decide(plusBlocked = false, isRunning = true, likedCount = 10, missingCount = 5, online = true)
        )
        assertEquals(
            CollectionDownloadDecision.EmptyNoNetwork,
            CollectionDownloadRules.decide(plusBlocked = false, isRunning = false, likedCount = 0, missingCount = 0, online = false)
        )
        assertEquals(
            CollectionDownloadDecision.EmptyNoLikes,
            CollectionDownloadRules.decide(plusBlocked = false, isRunning = false, likedCount = 0, missingCount = 0, online = true)
        )
        assertEquals(
            CollectionDownloadDecision.AllAlreadyDownloaded,
            CollectionDownloadRules.decide(plusBlocked = false, isRunning = false, likedCount = 25, missingCount = 0, online = true)
        )
        assertEquals(
            CollectionDownloadDecision.StartNow(missingCount = 12),
            CollectionDownloadRules.decide(plusBlocked = false, isRunning = false, likedCount = 25, missingCount = 12, online = true)
        )
        assertEquals(
            CollectionDownloadDecision.QueuedWaitingNetwork(missingCount = 12),
            CollectionDownloadRules.decide(plusBlocked = false, isRunning = false, likedCount = 25, missingCount = 12, online = false)
        )
    }

    @Test
    fun enqueuePolicyReplacesStuckEnqueuedWorkButKeepsActiveRunningWork() {
        assertEquals(ExistingWorkPolicy.REPLACE, enqueuePolicyForAllWork(isRunning = false, replaceIfNotRunning = true))
        assertEquals(ExistingWorkPolicy.KEEP, enqueuePolicyForAllWork(isRunning = true, replaceIfNotRunning = true))
        assertEquals(ExistingWorkPolicy.KEEP, enqueuePolicyForAllWork(isRunning = false, replaceIfNotRunning = false))
    }

    @Test
    fun firstDownloadAllOutcomeWithFailedTracksIsNotDropped() = runBlocking {
        val job1 = UUID.randomUUID()
        val job2 = UUID.randomUUID()
        val emissions = flowOf(
            listOf(workInfo(job1, WorkInfo.State.ENQUEUED)),
            listOf(workInfo(job1, WorkInfo.State.RUNNING)),
            listOf(workInfo(job1, WorkInfo.State.SUCCEEDED, done = 18, failed = 2)),
            listOf(workInfo(job1, WorkInfo.State.SUCCEEDED, done = 18, failed = 2)),
            listOf(workInfo(job2, WorkInfo.State.SUCCEEDED, done = 5, failed = 0))
        ).newSucceededOutcomes().toList()

        assertEquals(listOf(DownloadOutcome(done = 18, failed = 2)), emissions)
    }

    @Test
    fun staleSucceededWorkBeforeSubscriptionIsIgnoredWhileSubsequentRunsEmit() = runBlocking {
        val oldJob = UUID.randomUUID()
        val newJob = UUID.randomUUID()
        val emissions = flowOf(
            listOf(workInfo(oldJob, WorkInfo.State.SUCCEEDED, done = 9, failed = 1)),
            listOf(workInfo(newJob, WorkInfo.State.RUNNING)),
            listOf(workInfo(newJob, WorkInfo.State.SUCCEEDED, done = 10, failed = 3))
        ).newSucceededOutcomes().toList()

        assertEquals(listOf(DownloadOutcome(done = 10, failed = 3)), emissions)
    }

    @Test
    fun workerSyncsFreshLikesForFullCollectionEvenWhenCacheIsNotEmpty() {
        assertEquals(
            true,
            LikedTracksDownloadWorker.shouldSyncLikesForWork(
                cachedEmpty = false,
                singleTrackId = null,
                upgrade = false,
                newLikesOnly = false,
                online = true
            )
        )
        assertEquals(
            false,
            LikedTracksDownloadWorker.shouldSyncLikesForWork(
                cachedEmpty = false,
                singleTrackId = "123",
                upgrade = false,
                newLikesOnly = false,
                online = true
            )
        )
        assertEquals(
            false,
            LikedTracksDownloadWorker.shouldSyncLikesForWork(
                cachedEmpty = false,
                singleTrackId = null,
                upgrade = true,
                newLikesOnly = false,
                online = true
            )
        )
        assertEquals(
            false,
            LikedTracksDownloadWorker.shouldSyncLikesForWork(
                cachedEmpty = false,
                singleTrackId = null,
                upgrade = false,
                newLikesOnly = false,
                online = false
            )
        )
        assertEquals(
            true,
            LikedTracksDownloadWorker.shouldSyncLikesForWork(
                cachedEmpty = true,
                singleTrackId = null,
                upgrade = false,
                newLikesOnly = false,
                online = false
            )
        )
    }

    @Test
    fun stuckEnqueuedWorkWithNetworkIsNotActivelyRunningAndGetsReplaced() {
        assertEquals(
            DownloadQueueState.RUNNING,
            queueStateOf(listOf(WorkInfo.State.ENQUEUED), connected = true)
        )
        assertEquals(false, isActivelyRunningWork(listOf(WorkInfo.State.ENQUEUED)))
        assertEquals(true, isActivelyRunningWork(listOf(WorkInfo.State.RUNNING)))
        assertEquals(
            ExistingWorkPolicy.REPLACE,
            enqueuePolicyForAllWork(isRunning = isActivelyRunningWork(listOf(WorkInfo.State.ENQUEUED)), replaceIfNotRunning = true)
        )
    }

    @Test
    fun onlineButtonPressAlwaysSyncsLikesEvenWhenCacheNonEmpty() {
        assertEquals(true, CollectionDownloadRules.shouldSyncLikesBeforeCheck(online = true))
        assertEquals(false, CollectionDownloadRules.shouldSyncLikesBeforeCheck(online = false))
    }

    private fun workInfo(id: UUID, state: WorkInfo.State, done: Int = 0, failed: Int = 0): WorkInfo =
        WorkInfo(
            id = id,
            state = state,
            tags = emptySet(),
            outputData = workDataOf(
                LikedTracksDownloadWorker.KEY_DONE to done,
                LikedTracksDownloadWorker.KEY_FAILED to failed
            )
        )
}
