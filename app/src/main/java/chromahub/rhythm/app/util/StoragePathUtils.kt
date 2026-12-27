/*
 * SPDX-FileCopyrightText: 2024-2026 Anjishnu Nandi <https://github.com/cromaguy>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.util

import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.util.Log
import java.io.File
import java.util.Locale

/**
 * Centralized utility for resolving SAF Document Tree URIs, normalizing storage paths,
 * sanitizing corrupted paths, and evaluating folder hierarchies.
 */
object StoragePathUtils {
    private const val TAG = "StoragePathUtils"

    /** Only translate a granted tree on its own mounted volume. A document ID is not a path. */
    fun getPathFromTreeUri(context: Context, uri: Uri): String? {
        if (uri.scheme != "content" || !DocumentsContract.isTreeUri(uri)) return null
        if (context.contentResolver.persistedUriPermissions.none { it.isReadPermission && it.uri == uri }) return null
        return try {
            val id = DocumentsContract.getTreeDocumentId(uri)
            val primary = Environment.getExternalStorageDirectory()
            val root: File
            val relative: String
            when (uri.authority) {
                "com.android.externalstorage.documents" -> {
                    if (':' !in id) return null
                    val volume = id.substringBefore(':')
                    relative = id.substringAfter(':')
                    root = when (volume) {
                        "primary" -> primary
                        "home" -> File(primary, Environment.DIRECTORY_DOCUMENTS)
                        else -> {
                            val manager = context.getSystemService(android.os.storage.StorageManager::class.java)
                            val mounted = manager.storageVolumes.singleOrNull {
                                !it.isPrimary && it.uuid?.equals(volume, ignoreCase = true) == true
                            } ?: return null
                            if (Build.VERSION.SDK_INT >= 30) mounted.directory ?: return null
                            else context.getExternalFilesDirs(null).filterNotNull()
                                .singleOrNull { manager.getStorageVolume(it)?.uuid == mounted.uuid }
                                ?.parentFile?.parentFile?.parentFile ?: return null
                        }
                    }
                }
                "com.android.providers.downloads.documents" -> {
                    root = File(primary, Environment.DIRECTORY_DOWNLOADS)
                    relative = when {
                        id == "downloads" -> ""
                        id.startsWith("raw:$root/") -> id.removePrefix("raw:$root/")
                        else -> return null
                    }
                }
                else -> return null
            }
            if (relative.isNotEmpty() && relative.split('/').any { it.isBlank() || it == "." || it == ".." }) return null
            val path = File(root, relative)
            path.absolutePath.takeIf { path.isDirectory && path.canonicalFile == path && sanitizeAndNormalizePath(it) == it }
        } catch (e: Exception) {
            Log.w(TAG, "Unavailable directory grant", e)
            null
        }
    }

    /**
     * Sanitizes and normalizes filesystem storage paths:
     * - Heals duplicate storage prefixes (e.g. "/storage/emulated/0//storage/emulated/0/Download")
     * - Strips legacy prefixes like "raw:"
     * - Resolves symlinks (e.g. "/sdcard", "/storage/self/primary") to canonical storage paths
     * - Collapses consecutive slashes and trims trailing slashes
     */
    fun sanitizeAndNormalizePath(path: String?): String {
        if (path.isNullOrBlank()) return ""

        var normalized = path.trim().replace('\\', '/')

        if (normalized.startsWith("raw:", ignoreCase = true)) {
            normalized = normalized.substring(4).trim()
        }

        while (normalized.contains("//")) {
            normalized = normalized.replace("//", "/")
        }

        val emulatedPrefix = "/storage/emulated/0"
        while (normalized.startsWith("$emulatedPrefix$emulatedPrefix")) {
            normalized = normalized.removePrefix(emulatedPrefix)
        }
        while (normalized.startsWith("$emulatedPrefix/$emulatedPrefix")) {
            normalized = normalized.removePrefix(emulatedPrefix).trimStart('/')
            normalized = "$emulatedPrefix/$normalized"
        }

        if (normalized.length > 1 && normalized.endsWith('/')) {
            normalized = normalized.substring(0, normalized.length - 1)
        }

        try {
            val externalStorage = try {
                Environment.getExternalStorageDirectory()?.absolutePath
            } catch (_: Exception) { null } ?: "/storage/emulated/0"

            if (normalized.startsWith("/") && !normalized.startsWith(externalStorage)) {
                val candidate = File(normalized).canonicalPath
                if (candidate.startsWith(externalStorage)) {
                    normalized = candidate
                }
            }
        } catch (_: Exception) {}

        return normalized
    }

    /**
     * Set of standard audio file extensions.
     */
    val DEFAULT_AUDIO_EXTENSIONS = setOf(
        "mp3", "flac", "wav", "m4a", "aac", "ogg", "oga", "opus", "wma", "ape",
        "alac", "aiff", "dsd", "dsf", "dff", "mid", "midi"
    )

    /**
     * Checks if child is equal to or a subdirectory of parent.
     * Enforces path boundary check to avoid false matches (e.g., "Music2" will NOT match "Music").
     */
    fun isFolderSubdirectoryOrEqual(parentFolder: String, childPath: String): Boolean {
        val normParent = sanitizeAndNormalizePath(parentFolder)
        val normChild = sanitizeAndNormalizePath(childPath)

        if (normParent.isEmpty() || normChild.isEmpty()) return false

        if (normParent.equals(normChild, ignoreCase = true)) return true

        val parentPrefix = if (normParent.endsWith('/')) normParent else "$normParent/"
        return normChild.startsWith(parentPrefix, ignoreCase = true)
    }

    /**
     * Checks if childPath belongs to any of the specified parentFolders.
     */
    fun isPathInFolders(childPath: String?, parentFolders: Collection<String>): Boolean {
        if (parentFolders.isEmpty() || childPath.isNullOrBlank()) return false
        val normChild = sanitizeAndNormalizePath(childPath)
        val normParents = parentFolders.map { sanitizeAndNormalizePath(it) }.filter { it.isNotEmpty() }

        return normParents.any { normParent ->
            normParent.equals(normChild, ignoreCase = true) ||
                normChild.startsWith(if (normParent.endsWith('/')) normParent else "$normParent/", ignoreCase = true)
        }
    }

    /**
     * Checks if the given filename or path has an audio extension.
     */
    fun isAudioFile(fileNameOrPath: String, customAllowedFormats: Set<String>? = null): Boolean {
        val ext = fileNameOrPath.substringAfterLast('.', "").lowercase(Locale.ROOT)
        if (ext.isEmpty()) return false
        return customAllowedFormats?.contains(ext) ?: DEFAULT_AUDIO_EXTENSIONS.contains(ext)
    }

    /**
     * Extracts the relative folder path of a file with respect to a base folder.
     */
    fun extractFolderRelativePath(baseFolder: String, fullFilePath: String): String {
        val normBase = sanitizeAndNormalizePath(baseFolder)
        val normFull = sanitizeAndNormalizePath(fullFilePath)
        val parentDir = normFull.substringBeforeLast('/', "")
        if (parentDir.isEmpty() || parentDir.equals(normBase, ignoreCase = true)) {
            return ""
        }
        val basePrefix = if (normBase.endsWith('/')) normBase else "$normBase/"
        return if (parentDir.startsWith(basePrefix, ignoreCase = true)) {
            parentDir.removePrefix(basePrefix)
        } else {
            ""
        }
    }

    /**
     * Returns a list of standard common music/audio folders on the device that actually exist.
     * Useful for suggestions in MediaScanSettingsScreen even when the song library is empty.
     */
    fun getCommonMediaFolders(context: Context): List<String> {
        val candidates = mutableListOf<String>()

        try {
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC)?.absolutePath?.let { candidates.add(it) }
        } catch (_: Exception) {}

        try {
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)?.absolutePath?.let { candidates.add(it) }
        } catch (_: Exception) {}

        try {
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PODCASTS)?.absolutePath?.let { candidates.add(it) }
        } catch (_: Exception) {}

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_AUDIOBOOKS)?.absolutePath?.let { candidates.add(it) }
            } catch (_: Exception) {}
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_RECORDINGS)?.absolutePath?.let { candidates.add(it) }
            } catch (_: Exception) {}
        }

        val extStorage = try {
            Environment.getExternalStorageDirectory()
        } catch (_: Exception) { null } ?: File("/storage/emulated/0")

        listOf("Music", "Download", "Podcasts", "Audiobooks", "Recordings").forEach { sub ->
            candidates.add(File(extStorage, sub).absolutePath)
        }

        try {
            val storageDir = File("/storage")
            if (storageDir.exists() && storageDir.isDirectory) {
                storageDir.listFiles()?.forEach { file ->
                    if (file.isDirectory && file.name != "emulated" && file.name != "self" && !file.name.startsWith(".")) {
                        val musicSub = File(file, "Music")
                        if (musicSub.exists() && musicSub.isDirectory) {
                            candidates.add(musicSub.absolutePath)
                        } else {
                            candidates.add(file.absolutePath)
                        }
                    }
                }
            }
        } catch (_: Exception) {}

        return candidates
            .map { sanitizeAndNormalizePath(it) }
            .filter { path ->
                path.isNotEmpty() && try {
                    val file = File(path)
                    file.exists() && file.isDirectory && file.canRead()
                } catch (_: Exception) {
                    false
                }
            }
            .distinct()
            .sorted()
    }
}
