package com.korenskoy.yandexmusic

import java.io.File

/**
 * Resolves local gitignored files stored under `.gemini/devices/` across both a standard checkout
 * and a linked `git worktree` (by following the `.git` file's `gitdir:` / `commondir` pointer).
 *
 * Returns `null` only when the local `.gemini/devices/` directory does not exist (such as CI).
 */
internal object DeviceMatrixFiles {
    const val DEVICES_JSON_PROPERTY = "yml.devicesJson"
    const val DEVICES_DIR_PROPERTY = "yml.devicesDir"
    const val DEVICES_JSON_NAME = "devices_and_dpi.json"
    const val PLATFORM_QUIRKS_NAME = "platform_quirks_matrix.json"

    fun findDevicesJson(): File? {
        val explicit = System.getProperty(DEVICES_JSON_PROPERTY)?.trim()?.takeIf { it.isNotEmpty() }
        if (explicit != null) {
            val file = File(explicit)
            require(file.isFile) { "System property -D$DEVICES_JSON_PROPERTY points to missing file: $explicit" }
            return file
        }
        return find(DEVICES_JSON_NAME)
    }

    fun find(fileName: String): File? {
        val explicitDir = System.getProperty(DEVICES_DIR_PROPERTY)?.trim()?.takeIf { it.isNotEmpty() }
        if (explicitDir != null) {
            val file = File(explicitDir, fileName)
            require(file.isFile) { "System property -D$DEVICES_DIR_PROPERTY does not contain $fileName: $explicitDir" }
            return file
        }

        val roots = linkedSetOf<File>()
        val cwd = File(".").absoluteFile.normalize()
        cwd.parentFile?.let { roots.add(it) }
        roots.add(cwd)

        val candidates = linkedSetOf<File>()
        for (root in roots) {
            candidates.add(File(root, ".gemini/devices/$fileName"))
            resolveCommonRepoRoot(root)?.let { commonRoot ->
                candidates.add(File(commonRoot, ".gemini/devices/$fileName"))
            }
        }
        return candidates.firstOrNull { it.isFile }
    }

    private fun resolveCommonRepoRoot(dir: File): File? {
        val dotGit = File(dir, ".git")
        if (!dotGit.isFile) return null
        val firstLine = dotGit.useLines(Charsets.UTF_8) { it.firstOrNull() }?.trim() ?: return null
        if (!firstLine.startsWith("gitdir:")) return null
        val rawGitDir = firstLine.removePrefix("gitdir:").trim()
        if (rawGitDir.isEmpty()) return null
        val gitDir = resolveAgainst(dir, rawGitDir)
        if (!gitDir.isDirectory) return null

        val commonDirFile = File(gitDir, "commondir")
        if (commonDirFile.isFile) {
            val rawCommon = commonDirFile.readText(Charsets.UTF_8).trim()
            if (rawCommon.isNotEmpty()) {
                val commonGitDir = resolveAgainst(gitDir, rawCommon)
                return commonGitDir.parentFile
            }
        }
        if (gitDir.parentFile?.name == "worktrees") {
            return gitDir.parentFile.parentFile?.parentFile
        }
        return null
    }

    private fun resolveAgainst(base: File, rawPath: String): File {
        val candidate = File(rawPath)
        return (if (candidate.isAbsolute) candidate else File(base, rawPath)).canonicalFile
    }
}
