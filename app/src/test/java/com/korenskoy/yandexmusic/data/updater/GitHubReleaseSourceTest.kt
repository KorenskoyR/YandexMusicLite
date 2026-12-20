package com.korenskoy.yandexmusic.data.updater

import com.korenskoy.yandexmusic.presentation.update.UpdatePolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GitHubReleaseSourceTest {
    private val fork = "https://github.com/djmustdie-png/YandexMusicLite"
    private val upstream = "https://github.com/KorenskoyR/YandexMusicLite"
    private val apk = "$fork/releases/download/v1.9.6/YandexMusicLite.apk"

    @Test fun discoveryAndDisplayUseVerifiedFork() {
        assertEquals(fork, GitHubReleaseSource.PROJECT_URL)
        assertEquals("$fork/releases/latest", GitHubReleaseSource.LATEST_URL)
        assertEquals("https://api.github.com/repos/djmustdie-png/YandexMusicLite/releases/latest", GitHubReleaseSource.API_URL)
        assertEquals("v1.9.6", GitHubReleaseSource.tagFromLocation("$fork/releases/tag/v1.9.6?ref=latest"))
        assertNull(GitHubReleaseSource.tagFromLocation("$upstream/releases/tag/v1.9.6"))
        assertNull(GitHubReleaseSource.tagFromLocation("$fork/releases/tag/v1.9.6-beta.2"))
        assertNull(GitHubReleaseSource.tagFromLocation("$fork/releases"))
    }

    @Test fun onlyTheExpectedStableApkFromThisReleaseIsOffered() {
        val source = GitHubReleaseSource
        assertEquals(apk, source.apkUrl("v1.9.6"))
        assertTrue(source.matchesAsset("v1.9.6", "YandexMusicLite.apk", apk, 100, "application/vnd.android.package-archive"))
        assertFalse(source.matchesAsset("v1.9.6", "a-debug.apk", apk, 100, "application/octet-stream"))
        assertFalse(source.matchesAsset("v1.9.7", "YandexMusicLite.apk", apk, 100, "application/octet-stream"))
        assertFalse(source.matchesAsset("v1.9.6", "YandexMusicLite.apk", apk.replace(fork, upstream), 100, "application/octet-stream"))
        assertFalse(source.matchesAsset("v1.9.6", "YandexMusicLite.apk", apk, 100, "text/html"))
        assertFalse(source.matchesAsset("v1.9.6", "YandexMusicLite.apk", apk, 0, "application/octet-stream"))
    }

    @Test fun cdnIsAllowedOnlyAsARedirectFromTheFork() {
        val source = GitHubReleaseSource
        val cdn = "https://release-assets.githubusercontent.com/github-production-release-asset/123?token=fixture"
        assertTrue(source.isApkUrl(apk))
        assertFalse(source.isApkUrl(cdn))
        assertFalse(source.isApkUrl(apk.replace(fork, upstream)))
        assertFalse(source.isApkUrl(apk + "?unexpected=true"))
        assertFalse(source.isApkUrl(apk.replace("YandexMusicLite.apk", "fixture.zip")))
        assertTrue(source.isReleaseAssetRedirect(cdn))
        assertTrue(source.isReleaseAssetRedirect("https://objects.githubusercontent.com/github-production-release-asset/123"))
        assertFalse(source.isReleaseAssetRedirect(apk.replace(fork, upstream)))
        assertFalse(source.isReleaseAssetRedirect(cdn.replace("https", "http")))
        assertFalse(source.isReleaseAssetRedirect(cdn.replace("githubusercontent.com", "githubusercontent.com.example.org")))
    }
    @Test fun noPublishedReleaseUsesDifferentManualStatusAndKeepsAutomaticCheckQuiet() {
        assertEquals(UpdatePolicy.Status.NoPublishedRelease,
            UpdatePolicy.statusAfterCheck(null, false, null, null, false, noPublishedRelease = true))
        assertEquals(UpdatePolicy.Status.Keep,
            UpdatePolicy.statusAfterCheck(null, false, null, null, true, noPublishedRelease = true))
    }

}
