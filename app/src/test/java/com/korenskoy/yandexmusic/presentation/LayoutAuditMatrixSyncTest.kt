package com.korenskoy.yandexmusic.presentation

import com.korenskoy.yandexmusic.DeviceMatrixFiles
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Plain JVM guard verifying that [LayoutAuditMatrix] loads every cluster from `devices_and_dpi.json`
 * without silent fallback, keeps `FALLBACK_SIZES` in sync for CI, and partitions all 8 shards cleanly.
 */
class LayoutAuditMatrixSyncTest {

    @get:Rule
    val tempDir = TemporaryFolder()

    @Test
    fun fallbackSizesAreValidUniqueAndComplete() {
        val fallback = LayoutAuditMatrix.FALLBACK_SIZES
        assertTrue("FALLBACK_SIZES must cover at least 312 clusters, got ${fallback.size}", fallback.size >= 312)
        val seen = linkedSetOf<Pair<String, Float>>()
        val duplicates = mutableListOf<String>()
        for ((q, scale) in fallback) {
            assertTrue("Invalid qualifier in FALLBACK_SIZES: $q", LayoutAuditMatrix.QUALIFIER_REGEX.matches(q))
            assertTrue("Scale must be positive for $q, got $scale", scale > 0f && scale.isFinite())
            if (!seen.add(q to scale)) duplicates.add("$q x$scale")
        }
        assertTrue("Duplicate entries in FALLBACK_SIZES: $duplicates", duplicates.isEmpty())
    }

    @Test
    fun eightShardsPartitionAllSizesWithoutDropsOrOverlap() {
        val expected = LayoutAuditMatrix.ALL_SIZES.toSet()
        val seen = linkedSetOf<Pair<String, Float>>()
        val overlaps = mutableListOf<Pair<String, Float>>()
        for (shard in 0 until 8) {
            val shardSizes = LayoutAuditMatrix.casesForShard(shard, 8)
                .map { row -> (row[1] as String) to (row[2] as Float) }
                .distinct()
            assertTrue("Shard $shard must not be empty", shardSizes.isNotEmpty())
            for (pair in shardSizes) {
                if (!seen.add(pair)) overlaps.add(pair)
            }
        }
        assertTrue("Shards overlapped on: $overlaps", overlaps.isEmpty())
        assertEquals("Shards dropped or added profiles", expected, seen)
    }

    @Test
    fun whenDevicesJsonExistsMatrixAndFallbackCoverEveryCluster() {
        val jsonFile = DeviceMatrixFiles.findDevicesJson() ?: return
        val expected = LayoutAuditMatrix.loadDevicesJson(jsonFile)
        val loaded = LayoutAuditMatrix.loaded
        assertNotNull("Expected LayoutAuditMatrix to load from ${jsonFile.path}, not fall back", loaded.sourceFile)
        assertEquals(jsonFile.canonicalFile, loaded.sourceFile!!.canonicalFile)
        assertEquals("LayoutAuditMatrix must load every profile from JSON", expected, loaded.jsonProfiles)
        assertTrue("ALL_SIZES must contain every JSON profile", loaded.allSizes.toSet().containsAll(expected))

        assertEquals("Shard order must match CI", LayoutAuditMatrix.FALLBACK_SIZES, expected)
        val fallbackSet = LayoutAuditMatrix.FALLBACK_SIZES.toSet()
        val missingFromFallback = expected.filterNot { it in fallbackSet }
        assertTrue(
            "FALLBACK_SIZES is missing ${missingFromFallback.size} profile(s) from ${jsonFile.path}: $missingFromFallback",
            missingFromFallback.isEmpty()
        )
    }

    @Test
    fun loadDevicesJsonFailsLoudlyOnInvalidInput() {
        val cases = mapOf(
            "malformed.json" to "{ not valid json",
            "missing_devices.json" to """{"version":"3.0"}""",
            "empty_devices.json" to """{"devices":[]}""",
            "missing_qualifiers.json" to """{"devices":[{"scale":1.0}]}""",
            "bad_qualifier.json" to """{"devices":[{"qualifiers":"not-a-qualifier","scale":1.0}]}""",
            "bad_scale.json" to """{"devices":[{"qualifiers":"w360dp-h800dp-port-xhdpi","scale":"wide"}]}""",
            "scale_zero.json" to """{"devices":[{"qualifiers":"w320dp-h480dp-port-mdpi","scale":0}]}""",
            "scale_above_limit.json" to """{"devices":[{"qualifiers":"w320dp-h480dp-port-mdpi","scale":2.1}]}""",
            "scale_string.json" to """{"devices":[{"qualifiers":"w320dp-h480dp-port-mdpi","scale":"1.0"}]}""",
            "duplicate_pair.json" to """{"devices":[{"qualifiers":"w360dp-h800dp-port-xhdpi","scale":1.0},{"qualifiers":"w360dp-h800dp-port-xhdpi","scale":1}]}"""
        )
        for ((name, payload) in cases) {
            val file = tempDir.newFile(name).apply { writeText(payload, Charsets.UTF_8) }
            val threw = try {
                LayoutAuditMatrix.loadDevicesJson(file)
                false
            } catch (_: Exception) {
                true
            }
            if (!threw) fail("Expected loadDevicesJson to reject $name")
        }
    }
}
