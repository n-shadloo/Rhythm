package chromahub.rhythm.app.network

import java.text.Normalizer

/** Search leads only. Keep the source strings for display and never infer an ID or calendar. */
internal object RecordingComparison {
    const val VERSION = 1
    private val spaces = Regex("[\\s\\p{Z}\\u200c]+")
    private val prefix = Regex("(?<![\\p{L}\\p{N}])(ن?می) ?(?=[آ-ی])")
    private val collaboration = Regex(" *; *| +(?:با همکاری|feat\\.?|ft\\.?|featuring) +")

    fun key(text: String?): String {
        val folded = buildString {
            for (c in Normalizer.normalize(text.orEmpty(), Normalizer.Form.NFC).lowercase()) {
                when (c) {
                    'ي' -> append('ی')
                    'ك' -> append('ک')
                    in '۰'..'۹', in '٠'..'٩' -> append(c.digitToInt())
                    'ـ', in '\u064b'..'\u0652', '\u0670' -> Unit
                    else -> append(c)
                }
            }
        }
        return spaces.replace(folded, " ").trim().takeIf { it.any(Char::isLetterOrDigit) }.orEmpty()
    }

    // Only separate explicit collaboration markers. A standalone و can be part of a name.
    fun credits(text: String?) = key(text).split(collaboration).filter(String::isNotEmpty)

    fun variants(text: String, aliases: List<String> = emptyList()): List<String> {
        val normalized = key(text)
        if (normalized.isEmpty()) return emptyList()
        val leads = linkedSetOf(text.trim(), normalized)
        for (separator in listOf("", " ", "\u200c")) {
            leads.add(prefix.replace(normalized) { it.groupValues[1] + separator })
        }
        aliases.take(3).filter { key(it).isNotEmpty() }.forEach { leads.add(it.trim()) }
        return leads.take(8)
    }

    fun same(left: String?, right: String?): Boolean {
        val a = key(left)
        return a.isNotEmpty() && prefix.replace(a, "$1") == prefix.replace(key(right), "$1")
    }

    fun sameCredit(left: String?, right: String?): Boolean {
        val a = credits(left)
        val b = credits(right)
        return a.isNotEmpty() && a.size == b.size && a.indices.all { same(a[it], b[it]) }
    }

    private val editions = listOf("live|اجرای زنده|کنسرت", "remix|ریمیکس|ریمکس", "acoustic|آکوستیک",
        "instrumental|بی کلام", "demo|دمو", "remaster(?:ed)?|ریمستر").map { Regex("""\b(?:$it)\b""") }

    fun sameEdition(left: String, right: String?): Boolean {
        val a = key(left)
        val b = key(right)
        return editions.all { it.containsMatchIn(a) == it.containsMatchIn(b) }
    }

    private val stamp = Regex("""^\[(\d{1,4}):([0-5]\d(?:\.\d{1,3})?)\](.*)$""")

    fun timedText(text: String, seconds: Double): String? {
        var last = -1.0
        val lines = mutableListOf<String>()
        for (line in text.lineSequence().map(String::trim).filter(String::isNotEmpty)) {
            val match = stamp.matchEntire(line) ?: return null
            val time = match.groupValues[1].toInt() * 60 + match.groupValues[2].toDouble()
            if (time < last || time > seconds) return null
            last = time
            lines.add(match.groupValues[3])
        }
        return lines.joinToString("\n").takeIf { it.any(Char::isLetter) }
    }

    fun persianScript(value: String) = value.any { it in '\u0600'..'\u06ff' && it.isLetter() }

    fun lyrics(artist: String, title: String, results: List<LrcLibLyrics>, language: String = "und",
               seconds: Double? = null): LrcLibLyrics? {
        val matches = results.filter {
            sameCredit(artist, it.artistName) && same(title, it.trackName) && it.instrumental != true && it.hasLyrics()
        }
        if (matches.map { key(it.albumName) }.distinct().size > 1) return null
        // A native plain alternative is better evidence than the device locale.
        val native = language == "fa" || language == "und" && persianScript(title) &&
            matches.any { persianScript(it.plainLyrics.orEmpty()) }
        fun original(text: String) = text.any(Char::isLetter) && when {
            native -> persianScript(text)
            language == "en" -> !persianScript(text)
            else -> true
        }
        val checked = matches.map { row ->
            val timed = row.getSyncedLyricsOrNull()?.takeIf {
                timedText(it, seconds ?: row.duration ?: 0.0)?.let(::original) == true
            }
            row.copy(syncedLyrics = timed, plainLyrics = row.getPlainLyricsOrNull()?.takeIf(::original))
        }
        return checked.firstOrNull { it.hasSyncedLyrics() } ?: checked.firstOrNull { it.hasLyrics() }
    }

    fun album(albums: List<DeezerAlbum>, title: String, artist: String) = albums.singleOrNull {
        same(title, it.title) && sameCredit(artist, it.artist?.name)
    }
}
