package chromahub.rhythm.app.network

import chromahub.rhythm.app.shared.data.model.LyricsApiPriority
import chromahub.rhythm.app.shared.data.model.LyricsData
import chromahub.rhythm.app.shared.data.model.LyricOutcome
import chromahub.rhythm.app.util.RhythmLyricsParser
import com.google.gson.Gson
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal fun lyricOrder(first: LyricsApiPriority?, fallback: Boolean): List<LyricsApiPriority> {
    val order = listOf(LyricsApiPriority.LRCLIB_FIRST, LyricsApiPriority.BETTERLYRICS_FIRST,
        LyricsApiPriority.LYRICALLY_FIRST)
    if (first == null) return if (fallback) order else order.take(1)
    return if (fallback) listOf(first) + (order - first) else listOf(first)
}

internal suspend fun resolveLyrics(
    order: List<LyricsApiPriority>, consent: Long,
    access: (LyricsApiPriority) -> Block?, fetch: suspend (LyricsApiPriority) -> LyricsData?
): LyricsData {
    var plain: LyricsData? = null
    var failure: LyricOutcome? = null
    var searched = false
    for (provider in order) {
        currentCoroutineContext().ensureActive()
        if (consent != NetworkClient.revision) return LyricsData.unavailable(LyricOutcome.DISABLED)
        try {
            val denied = access(provider)
            if (denied == Block.DISABLED) continue
            if (denied != null) throw ProviderFailure(denied)
            val data = fetch(provider)
            currentCoroutineContext().ensureActive()
            if (consent != NetworkClient.revision || access(provider) != null)
                return LyricsData.unavailable(LyricOutcome.DISABLED)
            searched = true
            if (data == null) continue
            if (data.outcome == LyricOutcome.INSTRUMENTAL) {
                return if (plain == null) data else LyricsData.unavailable(LyricOutcome.REVIEW)
            }
            if (!data.hasLyrics()) throw ProviderFailure(Block.MALFORMED)
            if (data.hasSyncedLyrics()) return data
            if (plain == null) plain = data
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val outcome = when ((e as? ProviderFailure)?.reason) {
                Block.RIGHTS -> LyricOutcome.RIGHTS
                Block.DISABLED -> LyricOutcome.DISABLED
                Block.CREDENTIAL -> LyricOutcome.ACCESS
                Block.OFFLINE -> LyricOutcome.OFFLINE
                Block.CONNECTION, Block.CHARGING -> LyricOutcome.WAITING
                Block.QUOTA -> LyricOutcome.THROTTLED
                Block.REJECTED -> LyricOutcome.REVIEW
                else -> LyricOutcome.ERROR
            }
            if (failure == null || failure == LyricOutcome.RIGHTS) failure = outcome
        }
    }
    return plain ?: LyricsData.unavailable(failure ?: if (searched) LyricOutcome.MISS else LyricOutcome.DISABLED)
}

internal fun BetterLyricsResponse.toLyricsData(): LyricsData? {
    if (ttml.isNullOrBlank()) return null
    val lines = RhythmLyricsParser.parseTtmlLyrics(ttml)
    if (lines.isEmpty()) throw ProviderFailure(Block.MALFORMED)
    val json = Gson().toJson(lines)
    val parsed = RhythmLyricsParser.parseWordByWordLyrics(json)
    return LyricsData(RhythmLyricsParser.toPlainText(parsed), RhythmLyricsParser.toLRCFormat(parsed),
        json.takeIf { RhythmLyricsParser.hasWordTiming(parsed) }, "Better Lyrics", isCorrected = true)
}
