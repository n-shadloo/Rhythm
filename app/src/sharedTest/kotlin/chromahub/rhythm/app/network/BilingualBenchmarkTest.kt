package chromahub.rhythm.app.network

import chromahub.rhythm.app.features.local.data.database.entity.SongEntity
import chromahub.rhythm.app.util.MetadataHeuristics
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class BilingualBenchmarkTest {
    // Frozen MusicRepositoryImpl selectors from ac7e3508, with fixed API replies.
    private fun canonicalizeForMatch(str: String): String {
        val normalized = java.text.Normalizer.normalize(str.lowercase(), java.text.Normalizer.Form.NFD)
        val withoutAccents = Regex("\\p{InCombiningDiacriticalMarks}+").replace(normalized, "")
        return withoutAccents
            .replace(Regex("\\(.*?\\)"), "") // remove parenthetical content
            .replace(Regex("\\[.*?\\]"), "") // remove brackets content
            .replace(Regex("\\b(feat|ft|featuring|and|with|&|vs|prod|by)\\b"), "") // remove collaboration keywords
            .filter { it.isLetterOrDigit() }
    }

    private fun sanitizeSearchQuery(input: String): String {
        return input.trim()
            .replace(Regex("\\[.*?\\]"), "") // remove bracketed content like [Explicit], [Clean], [Official Video]
            .replace(Regex("\\(.*?\\)"), "") // remove parenthetical content like (Explicit), (feat. X)
            .replace(Regex("(?i)\\s*-\\s*explicit\\b"), "")
            .replace(Regex("(?i)\\s+explicit\\b"), "")
            .replace(Regex("(?i)\\s*-\\s*clean\\b"), "")
            .replace(Regex("(?i)\\s+clean\\b"), "")
            .replace(Regex("(?i)\\s*-\\s*official\\s+(?:video|audio|music\\s+video)\\b"), "")
            .trim()
    }

    private fun legacyLyrics(artist: String, title: String, results: List<LrcLibLyrics>): LrcLibLyrics? {
        if (artist.isBlank() || title.isBlank()) return null
        val cleanArtist = sanitizeSearchQuery(artist)
        val cleanTitle = sanitizeSearchQuery(title)
        val matchingResults = results.filter { result ->
            val resArtist = canonicalizeForMatch(result.artistName ?: "")
            val resTitle = canonicalizeForMatch(result.trackName ?: "")
            val targetArtist = canonicalizeForMatch(cleanArtist)
            val targetTitle = canonicalizeForMatch(cleanTitle)

            val artistMatch = resArtist.contains(targetArtist) || targetArtist.contains(resArtist)
            val titleMatch = resTitle.contains(targetTitle) || targetTitle.contains(resTitle)

            (artistMatch && titleMatch) && result.hasLyrics()
        }
        return matchingResults.firstOrNull { it.hasSyncedLyrics() }
            ?: matchingResults.firstOrNull { it.hasLyrics() }
    }

    private fun findBestAlbumMatch(albums: List<DeezerAlbum>, originalTitle: String, originalArtist: String): DeezerAlbum? {
        if (albums.isEmpty()) return null

        val lowerTitle = originalTitle.lowercase().trim()
        val lowerArtist = originalArtist.lowercase().trim()

        // First, try exact match (case insensitive) for both title and artist
        albums.find { album ->
            album.title.lowercase().trim() == lowerTitle &&
            (album.artist?.name?.lowercase()?.trim() == lowerArtist || lowerArtist.contains(album.artist?.name?.lowercase()?.trim() ?: ""))
        }?.let { return it }

        // Second, try exact title match with fuzzy artist match
        albums.find { album ->
            album.title.lowercase().trim() == lowerTitle
        }?.let { return it }

        // Third, try contains match for title
        albums.find { album ->
            album.title.lowercase().contains(lowerTitle) || lowerTitle.contains(album.title.lowercase())
        }?.let { return it }

        // Fourth, try word-by-word matching for title
        val titleWords = lowerTitle.split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (titleWords.isNotEmpty()) {
            albums.find { album ->
                val albumWords = album.title.lowercase().split(Regex("\\s+"))
                titleWords.any { titleWord ->
                    albumWords.any { albumWord ->
                        titleWord == albumWord ||
                        titleWord.startsWith(albumWord) ||
                        albumWord.startsWith(titleWord)
                    }
                }
            }?.let { return it }
        }

        // Finally, return the first result with the most tracks (most complete album)
        return albums.maxByOrNull { it.nbTracks }
    }


    @Test fun conflictingEdition() {
        val live = LrcLibLyrics(1, trackName = "می‌روم (اجرای زنده)", artistName = "کیان", albumName = null,
            duration = 100.0, plainLyrics = "fixture", syncedLyrics = null)
        assertEquals(live, legacyLyrics("کیان", "می‌روم", listOf(live)))
        assertNull(RecordingComparison.lyrics("کیان", "می‌روم", listOf(live)))
        assertFalse(RecordingComparison.same("North [Clean]", "North [Explicit]"))
        assertFalse(RecordingComparison.same("North", "Northern"))
        assertFalse(RecordingComparison.same("", ""))
    }

    @Test fun comparisonDoesNotRewriteDisplayOrGrantAliasIdentity() {
        val display = "كـِيـان ۲٣"
        assertEquals("کیان 23", RecordingComparison.key(display))
        val leads = RecordingComparison.variants("می‌روم", List(100) { "Mirom$it" })
        assertTrue(leads.containsAll(listOf("می‌روم", "می روم", "میروم", "Mirom0")))
        assertTrue(leads.size <= 8)
        assertEquals(leads.distinct(), leads)
        assertEquals(display, RecordingComparison.variants(display).first())
        assertFalse(RecordingComparison.same("می‌روم", "Mirom"))
        assertEquals(listOf("ماه و مهر", "باران"), RecordingComparison.credits("ماه و مهر با همکاری باران"))
        assertTrue(RecordingComparison.sameCredit("ماه و مهر feat. باران", "ماه و مهر با همکاری باران"))
        assertFalse(RecordingComparison.sameCredit("ماه و مهر", "ماه"))
    }

    private data class Family(val split: String, val script: String, val title: String, val artist: String,
        val album: String, val noisy: String)

    private val families = listOf(
        Family("dev", "fa", "می‌روم", "کیان با همکاری مه", "موج ۲", "مي روم"),
        Family("dev", "finglish", "Kooch", "Mahi", "Shab", "Kooch ۲"),
        Family("dev", "mixed", "ابر ۳", "Dara", "آبی", "ابـر ٣"),
        Family("dev", "en", "Pine Loop", "Sand Frame", "Ink", "Pine Loop"),
        Family("held", "fa", "می‌مانم", "آوا و نی", "آذر", "ميمانم"),
        Family("held", "finglish", "Rang", "Nava", "Sabz", "Raang"),
        Family("held", "mixed", "Drift 4", "کاوه", "Grid", "Drift ۴"),
        Family("held", "en", "Fog Relay", "Ice Loom", "Box", "Fog Relay")
    )

    // A labeled review, never a simulated automatic match. Count ambiguous masters as abstentions
    // and blocked lookups as unavailable even though the original catalog remains usable.
    @Test fun pairedFieldReview() = fieldReview("projection", 90_000)

    internal fun fieldReview(codec: String, durationMs: Long) {
        for (f in families) {
            val credit = Credit("artist", f.artist, "", emptyList())
            val edition = Edition("recording", "release", null, "track", f.title, emptyList(), listOf(credit),
                f.album, listOf(credit), null, null, "2020-04", "2017", 2, 3, "03", durationMs,
                listOf("Test"), listOf("Track tag"), 1)
            val expected = listOf(f.title, f.artist, f.album, f.artist, "2020-04", "Test", "2", "3", "front")
            val totals = Field.entries.associateWith { IntArray(4) }
            for (case in listOf("clean", "missing", "wrong", "alias", "competing", "offline")) {
                val song = SongEntity("key", f.title, f.artist, f.album, "one", durationMs, "file:///fixture", null,
                    3, 2020, "Test", 0, 0, f.artist, null, null, null, null, 2)
                val input = when (case) {
                    "missing" -> song.copy(title = "", artist = "", album = "", albumArtist = null, genre = null,
                        year = 0, discNumber = 1, trackNumber = 0)
                    "wrong" -> song.copy(title = "Live", artist = "Other", album = "Single", albumArtist = "Other",
                        year = 1402, genre = "Rock", discNumber = 1, trackNumber = 12)
                    else -> song
                }
                val candidate = if (case == "alias") edition.copy(title = f.noisy, aliases = listOf(f.title)) else edition
                val choices = if (case == "competing") listOf(candidate,
                    candidate.copy(track = "alt", album = "Remaster", release = "another", date = "2024"))
                    else listOf(candidate)
                val offers = if (case == "offline") emptyList() else candidate.compare(input, choices, "front")
                if (case == "competing") assertTrue(offers.single { it.field == Field.ALBUM }.alternatives.contains("Remaster"))
                if (case == "alias") assertTrue(offers.single { it.field == Field.TITLE }.preserve)
                for (field in Field.entries) {
                    val offer = offers.singleOrNull { it.field == field }
                    val outcome = when {
                        case == "offline" -> 3
                        case == "competing" || offer == null -> 2
                        (if (offer.preserve) offer.current else offer.proposed) == expected[field.ordinal] -> 0
                        else -> 1
                    }
                    totals.getValue(field)[outcome]++
                    val original = input.fields()[field]
                    val originalExpected = if (field == Field.DATE) "2020" else expected[field.ordinal]
                    val baseline = when {
                        original.isNullOrBlank() -> 2
                        original == originalExpected -> 0
                        else -> 1
                    }
                    println("field-case $codec ${f.split} ${f.script} $case $field $baseline $outcome")
                }
            }
            for ((field, counts) in totals) {
                println("review ${f.split} ${f.script} $field correct/wrong/abstain/unavailable=${counts.joinToString("/")}")
                assertEquals(listOf(4, 0, 1, 1), counts.toList())
            }
        }
    }

    @Test fun pairedCoverAndLyricRecovery() = runBlocking { recover("projection", 90_000) }

    internal suspend fun recover(codec: String, durationMs: Long) {
        for (f in families) {
            val english = f.script == "en"
            val language = if (english) "en" else "fa"
            val localAlbum = f.album + if (english) " 2" else " ۲"
            val releaseAlbum = f.album + if (english) " 2" else " ٢"
            val artist = DeezerAlbumArtist(1, f.artist)
            val front = DeezerAlbum(1, releaseAlbum, cover = "front", artist = artist)
            val wrongFront = DeezerAlbum(2, localAlbum, cover = "single", artist = DeezerAlbumArtist(2, "Other"))
            val plain = if (english) "Fixture wording" else "متن آزمایشی"
            val timed = "[00:02.00]$plain"
            val hit = LrcLibLyrics(1, trackName = f.title, artistName = f.artist, albumName = f.album,
                duration = durationMs / 1000.0, plainLyrics = plain, syncedLyrics = timed)
            val differentEdition = hit.copy(id = 2, trackName = f.title + " (Live)",
                plainLyrics = "Wrong edition", syncedLyrics = "[00:02.00]Wrong edition")
            val albumConflict = hit.copy(id = 3, albumName = f.album + " (Single)",
                plainLyrics = "Wrong release", syncedLyrics = "[00:02.00]Wrong release")
            val ambiguousFront = front.copy(id = 4, cover = "remaster")
            val alias = "Fixture ${families.indexOf(f)}"
            for (case in listOf("clean", "spelling", "live", "single", "remaster", "offline")) {
                val covers = when (case) {
                    "clean" -> listOf(front.copy(title = localAlbum))
                    "spelling" -> listOf(wrongFront, front)
                    "live", "single" -> listOf(wrongFront)
                    "remaster" -> listOf(front, ambiguousFront)
                    else -> emptyList()
                }
                val first = when (case) {
                    "clean" -> listOf(hit)
                    "spelling", "live" -> listOf(differentEdition)
                    "single" -> listOf(albumConflict)
                    "remaster" -> listOf(differentEdition, albumConflict)
                    else -> emptyList()
                }
                val baseCover = findBestAlbumMatch(covers, localAlbum, f.artist)?.cover
                val currentCover = RecordingComparison.album(covers, localAlbum, f.artist)?.cover
                val baseLyrics = legacyLyrics(f.artist, f.title, first)
                val key = LyricSearch.Key(listOf(f.title, case), f.artist, f.title, language,
                    album = f.album, durationMs = durationMs, titles = listOf(alias))
                val currentLyrics = try {
                    LyricSearch().lookup(key, false) { _, query ->
                        if (case == "offline") throw ProviderFailure(Block.OFFLINE)
                        if (case == "spelling" && query == alias) listOf(hit.copy(trackName = alias)) else first
                    }
                } catch (failure: ProviderFailure) {
                    assertEquals(if (case == "offline") Block.OFFLINE else Block.REJECTED, failure.reason)
                    null
                }
                fun outcome(actual: String?, expected: String) = when {
                    case == "offline" -> 3
                    actual == null -> 2
                    actual == expected -> 0
                    else -> 1
                }
                val baseline = listOf(outcome(baseCover, "front"), outcome(baseLyrics?.plainLyrics, plain),
                    outcome(baseLyrics?.syncedLyrics, timed))
                val current = listOf(outcome(currentCover, "front"), outcome(currentLyrics?.plainLyrics, plain),
                    outcome(currentLyrics?.syncedLyrics, timed))
                val expected = when (case) {
                    "clean", "spelling" -> 0
                    "offline" -> 3
                    else -> 2
                }
                assertEquals(f.script + " " + case, List(3) { expected }, current)
                if (case == "clean") assertEquals(current, baseline)
                if (case == "spelling" && !english) assertEquals(listOf(1, 1, 1), baseline)
                for ((index, field) in listOf("cover", "plain", "timed").withIndex()) {
                    println("recovery-case $codec ${f.split} ${f.script} $language $case $field ${baseline[index]} ${current[index]}")
                }
            }
        }
    }

    // Pair the same catalog projection and ordered replies. Step 15 has no field writer.
    // A bare year of unknown calendar is deliberately unscorable as a Gregorian date.
    @Test fun pairedBenchmark() {
        assertEquals(families.size, families.distinctBy { it.title }.size)
        assertEquals(families.size, families.distinctBy { it.artist }.size)
        assertEquals(families.size, families.distinctBy { it.album }.size)
        for (f in families) {
            val gold = linkedMapOf("title" to f.title, "artist" to f.artist, "album" to f.album,
                "albumArtist" to f.artist, "genre" to "Test", "date" to "2020", "disc" to "1", "track" to "3",
                "cover" to "front", "plain" to "line", "timed" to "[00:02.00]line")
            val single = DeezerAlbum(2, f.album + " (Single)", cover = "single", artist = DeezerAlbumArtist(2, f.artist))
            val front = DeezerAlbum(1, f.album, cover = "front", artist = DeezerAlbumArtist(1, f.artist))
            val hit = LrcLibLyrics(1, trackName = f.title, artistName = f.artist, albumName = f.album,
                duration = 90.0, plainLyrics = gold["plain"], syncedLyrics = gold["timed"])
            val live = hit.copy(id = 2, trackName = f.title + " (Live)", plainLyrics = "wrong", syncedLyrics = "[00:01.00]wrong")
            val homonym = hit.copy(id = 3, artistName = f.artist + " Duo", plainLyrics = "other", syncedLyrics = null)
            for (baseline in listOf(true, false)) {
                val totals = gold.keys.associateWith { IntArray(4) }
                for (case in listOf("clean", "noise", "edition", "homonym", "blank", "plain", "late", "absent", "blocked")) {
                    val tags = mapOf(
                        "title" to if (case == "noise") f.noisy else f.title,
                        "artist" to f.artist, "album" to f.album,
                        "albumArtist" to if (case == "edition") "Other" else f.artist,
                        "genre" to " Test ", "disc" to "1", "track" to "3",
                        "date" to if (case == "homonym") "۱۴۰۲" else "2020-04"
                    )
                    val observed = mutableMapOf<String, String>()
                    if (case != "blank") for ((field, tag) in tags) {
                        val value = when (field) {
                            "date" -> MetadataHeuristics.parseYear(tag).takeIf { it != 0 }?.toString()
                            "track", "disc" -> tag.toIntOrNull()?.toString()
                            else -> MetadataHeuristics.normalizeMetadataText(tag)
                        }
                        if (value != null) observed[field] = value
                    }
                    val artist = observed["artist"].orEmpty()
                    val title = observed["title"].orEmpty()
                    val album = observed["album"].orEmpty()
                    val covers = when (case) {
                        "edition" -> listOf(single)
                        "homonym" -> listOf(front.copy(cover = "other", artist = DeezerAlbumArtist(3, "Other")))
                        "blocked", "absent", "blank" -> emptyList()
                        else -> listOf(front)
                    }
                    val replies = when (case) {
                        "edition" -> listOf(live, hit)
                        "homonym" -> listOf(homonym)
                        "plain" -> listOf(hit.copy(syncedLyrics = null))
                        "late" -> listOf(hit.copy(syncedLyrics = "[09:00.00]line"))
                        "blocked", "absent" -> emptyList()
                        else -> listOf(hit)
                    }
                    val art = if (baseline) findBestAlbumMatch(covers, album, artist)
                        else RecordingComparison.album(covers, album, artist)
                    val lyrics = if (baseline) legacyLyrics(artist, title, replies)
                        else RecordingComparison.lyrics(artist, title, replies)
                    art?.cover?.let { observed["cover"] = it }
                    lyrics?.plainLyrics?.let { observed["plain"] = it }
                    lyrics?.syncedLyrics?.let { observed["timed"] = it }
                    for ((field, expected) in gold) {
                        val actual = observed[field]
                        val outcome = when {
                            case == "blocked" && field in setOf("cover", "plain", "timed") -> 3
                            actual.isNullOrBlank() -> 2
                            actual == expected -> 0
                            else -> 1
                        }
                        totals.getValue(field)[outcome]++
                        val mode = if (baseline) "base" else "current"
                        println("paired-case ${f.split} ${f.script} $case $mode $field $outcome")
                    }
                }
                for ((field, counts) in totals) {
                    assertEquals(9, counts.sum())
                    println("paired ${f.split} ${f.script} ${if (baseline) "base" else "current"} $field correct/wrong/abstain/unavailable=${counts.joinToString("/")}")
                }
                assertEquals(if (baseline) 2 else 0, totals.getValue("plain")[1])
                assertEquals(if (baseline) 2 else 0, totals.getValue("cover")[1])
                assertEquals(if (baseline) 2 else 0, totals.getValue("timed")[1])
                if (f.script == "en") {
                    assertEquals(if (baseline) 4 else 5, totals.getValue("plain")[0])
                    assertEquals(if (baseline) 2 else 3, totals.getValue("timed")[0])
                }
            }
        }
    }
}
