/*
 * SPDX-FileCopyrightText: 2025-2027 Anjishnu Nandi <https://github.com/cromaguy>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.features.local.domain.library

import chromahub.rhythm.app.shared.data.model.Song
import chromahub.rhythm.app.features.local.data.database.entity.AssetBinding
import chromahub.rhythm.app.network.TagIds
import chromahub.rhythm.app.network.RecordingComparison
import kotlin.math.abs
import chromahub.rhythm.app.util.AudioQualityDetector
import chromahub.rhythm.app.util.AudioQualityDetector.Comparison
import chromahub.rhythm.app.util.DecodedAudio

internal object DuplicateFinder {
    data class Copy(
        val song: Song, val revision: Long = 0, val binding: AssetBinding? = null,
        val tags: TagIds = TagIds(), val audio: DecodedAudio? = null, val confirmedEdition: Boolean = false,
        val firstSeen: Long = binding?.validFrom ?: Long.MAX_VALUE
    ) {
        val id get() = song.id
        val duration get() = audio?.durationMs ?: song.duration
        val aliases get() = buildList {
            add("uri/${song.uri}")
            song.path?.let { add("path/$it") }
            binding?.asset?.let {
                it.fileKey?.let { key -> add("file/$key") }
                add("row/${it.installation}/${it.volume}/${it.namespace}/${it.epoch}/${it.alias}")
            }
        }
    }

    data class DuplicateGroup(val copies: List<Copy>, val comparison: Comparison) {
        val songs get() = copies.map { it.song }
        val recommendedKeepId get() = comparison.winner

        // A listening suggestion cannot approve a merge, an upgrade or a deletion.
        val listenFirst: String? = if (!comparison.equivalent && copies.size == 2)
            compareEncodes(copies.first(), copies.last()) else null
    }

    private fun compareEncodes(a: Copy, b: Copy): String? {
        val x = a.audio ?: return null
        val y = b.audio ?: return null
        if (!RecordingComparison.same(a.song.title, b.song.title) ||
            !RecordingComparison.sameCredit(a.song.artist, b.song.artist) ||
            !RecordingComparison.sameEdition(a.song.album, b.song.album) ||
            (a.tags.recording != null && b.tags.recording != null && a.tags.recording != b.tags.recording) ||
            x.channels != y.channels || x.rate != y.rate || x.pcm == y.pcm ||
            x.durationMs < 10000 || abs(x.durationMs - y.durationMs) > 350 ||
            x.bitsPerSecond <= 0 || y.bitsPerSecond <= 0 || x.clipped || y.clipped ||
            !x.seekable || !y.seekable || x.narrow || y.narrow) return null
        val size = minOf(x.regions.size, y.regions.size)
        fun near(l: Int, r: Int) = abs(l - r) <= maxOf(l, r) / 8 + 24
        val similar = (0 until size).count { i ->
            val l = x.regions[i]
            val r = y.regions[i]
            l.peak > 256 && r.peak > 256 && near(l.left, r.left) && near(l.right, r.right)
        }
        if (similar < 10 || similar * 10 < size * 9) return null
        return when {
            x.lossless != y.lossless -> if (x.lossless) a.id else b.id
            x.lossless || x.codec != y.codec -> null
            x.bitsPerSecond >= y.bitsPerSecond * 3 / 2 -> a.id
            y.bitsPerSecond >= x.bitsPerSecond * 3 / 2 -> b.id
            else -> null
        }
    }

    private val whitespace = Regex("\\s+")
    private fun normalize(value: String) = value.trim().lowercase().replace(whitespace, " ")

    fun findDuplicates(songs: List<Song>) = index(songs.map { Copy(it) })

    // Keep at most one posting per key and duration band. An edge is a search
    // hint only. Verify every member against one source before offering a merge.
    fun index(input: List<Copy>): List<DuplicateGroup> {
        val current = input.groupBy { it.id }.values.map { versions ->
            versions.maxBy { it.revision }
        }.sortedWith(compareBy<Copy> { it.firstSeen }
            .thenBy { it.song.dateAdded.takeIf { date -> date > 0 } ?: Long.MAX_VALUE }.thenBy { it.id })
        val parents = IntArray(current.size) { it }
        fun root(i: Int): Int {
            var n = i
            while (n != parents[n]) {
                parents[n] = parents[parents[n]]
                n = parents[n]
            }
            return n
        }
        val postings = mutableMapOf<String, Int>()
        fun post(key: String, index: Int) {
            val other = postings.putIfAbsent(key, index) ?: return
            parents[root(index)] = root(other)
        }
        val result = mutableListOf<DuplicateGroup>()
        val used = mutableSetOf<String>()
        fun collect(provenOnly: Boolean) {
            for (group in current.indices.filter { current[it].id !in used }.groupBy(::root).values) {
                if (group.size < 2) continue
                val copies = group.map(current::get)
                val compare = AudioQualityDetector.compare(copies)
                if (provenOnly && !compare.equivalent) continue
                result.add(DuplicateGroup(copies, compare))
                copies.mapTo(used) { it.id }
            }
        }
        current.forEachIndexed { i, copy ->
            copy.aliases.forEach { post(it, i) }
            copy.binding?.asset?.sha256?.takeIf { it.isNotBlank() }?.let { post("fileHash/$it", i) }
            copy.audio?.let { post("pcm/${it.channels}/${it.rate}/${it.reduced8}", i) }
        }
        // A similar title on a remaster must not swallow a proven set.
        collect(true)
        current.forEachIndexed { i, copy ->
            if (copy.id in used) return@forEachIndexed
            fun band(key: String) {
                val bucket = copy.duration / 3001
                post("$key/$bucket", i)
                post("$key/${bucket + 1}", i)
            }
            band("name/${normalize(copy.song.title)}/${normalize(copy.song.artist)}")
            val title = RecordingComparison.key(copy.song.title)
            val credit = RecordingComparison.key(copy.song.artist)
            if (title.isNotEmpty() && credit.isNotEmpty()) band("credit/$title/$credit")
            copy.tags.recording?.let { band("id/$it") }
            val audio = copy.audio ?: return@forEachIndexed
            band("fingerprint/${audio.fingerprint}")
            for (part in 0..2) {
                val start = (audio.regions.size - 3) * part / 2
                if (audio.regions.size < 3) break
                val window = audio.regions.subList(start, start + 3)
                if (window.size == 3 && window.all { it.peak > 256 }) {
                    band("segment/$part/" + window.joinToString { "${it.crossings / 100}-${it.left / 512}" })
                }
            }
        }
        collect(false)
        return result.sortedByDescending { it.copies.size }
    }
}

/**
 * Pure audio quality census across a library of [Song] items.
 */
object LibraryAudioStats {

    data class Breakdown(
        val totalTracks: Int,
        val losslessTracks: Int,
        val hiResTracks: Int,
        val surroundTracks: Int,
        val lossyTracks: Int,
        val topCodecs: List<Pair<String, Int>>
    ) {
        val losslessPercent: Float
            get() = if (totalTracks > 0) (losslessTracks * 100f / totalTracks) else 0f

        val hiResPercent: Float
            get() = if (totalTracks > 0) (hiResTracks * 100f / totalTracks) else 0f
    }

    private val losslessCodecs = setOf(
        "flac", "alac", "wav", "pcm", "aiff", "aif", "ape", "wv", "wavpack", "dsd", "dsf", "dff", "tta"
    )

    fun isLosslessSong(song: Song): Boolean {
        val codecLower = song.codec?.trim()?.lowercase().orEmpty()
        if (losslessCodecs.any { codecLower.contains(it) }) return true
        val ext = song.path?.substringAfterLast('.', "")?.lowercase().orEmpty()
        return ext in losslessCodecs
    }

    fun isHiResSong(song: Song): Boolean {
        val sr = song.sampleRate ?: 0
        if (sr >= 88_200) return true
        val codecLower = song.codec?.trim()?.lowercase().orEmpty()
        return codecLower.contains("dsd") || codecLower.contains("24-bit") || codecLower.contains("24bit")
    }

    fun computeBreakdown(songs: List<Song>): Breakdown {
        if (songs.isEmpty()) {
            return Breakdown(0, 0, 0, 0, 0, emptyList())
        }
        var lossless = 0
        var hiRes = 0
        var surround = 0
        val codecCounts = HashMap<String, Int>()

        for (song in songs) {
            val isLossless = isLosslessSong(song)
            if (isLossless) lossless++
            if (isHiResSong(song)) hiRes++
            if ((song.channels ?: 2) > 2) surround++
            val label = song.codec?.trim()?.uppercase()?.takeIf { it.isNotEmpty() }
                ?: song.path?.substringAfterLast('.', "")?.uppercase()?.takeIf { it.length in 2..6 }
                ?: "OTHER"
            codecCounts[label] = (codecCounts[label] ?: 0) + 1
        }

        return Breakdown(
            totalTracks = songs.size,
            losslessTracks = lossless,
            hiResTracks = hiRes,
            surroundTracks = surround,
            lossyTracks = (songs.size - lossless).coerceAtLeast(0),
            topCodecs = codecCounts.entries
                .sortedByDescending { it.value }
                .take(4)
                .map { it.key to it.value }
        )
    }
}
