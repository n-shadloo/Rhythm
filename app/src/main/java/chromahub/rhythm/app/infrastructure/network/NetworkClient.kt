/*
 * SPDX-FileCopyrightText: 2024-2026 Anjishnu Nandi <https://github.com/cromaguy>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.network

import chromahub.rhythm.app.BuildConfig
import chromahub.rhythm.app.shared.data.model.LyricsApiPriority
import chromahub.rhythm.app.shared.data.model.AppSettings
import chromahub.rhythm.app.shared.data.model.CanvasNetworkMode
import com.google.gson.GsonBuilder
import com.google.gson.Strictness
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import java.util.concurrent.atomic.AtomicLong

object NetworkClient {
    @Volatile private var appSettings: AppSettings? = null
    private val generation = AtomicLong()
    internal val revision get() = generation.get()
    private val access = ProviderAccess(::authorize, { appSettings?.providers?.credential(it).orEmpty() })
    internal val releases by lazy { ReleaseLookup(client(Purpose.MUSICBRAINZ)) }
    internal val covers by lazy { CoverArchive(client(Purpose.COVER)) }
    internal val acoustId by lazy { AcoustIdLookup(client(Purpose.ACOUSTID)) }

    private fun bulk(use: Purpose) = access.client(use) {
        val settings = appSettings
        if (settings == null || ProviderSettings.BULK !in settings.providers.choices.value) Block.DISABLED
        else settings.providers.connection(bulk = true, wifiOnly = true)
    }
    internal val bulkReleases by lazy { ReleaseLookup(bulk(Purpose.MUSICBRAINZ)) }
    internal val bulkCovers by lazy { CoverArchive(bulk(Purpose.COVER)) }
    internal val bulkAcoustId by lazy { AcoustIdLookup(bulk(Purpose.ACOUSTID)) }

    fun initialize(appSettings: AppSettings) {
        this.appSettings = appSettings
        permissionsChanged()
    }

    internal fun permissionsChanged() {
        generation.incrementAndGet()
        access.revoke()
    }

    internal fun lyricAccess(provider: LyricsApiPriority): Block? {
        val enabled = when (provider) {
            LyricsApiPriority.LRCLIB_FIRST -> isLrcLibApiEnabled()
            LyricsApiPriority.BETTERLYRICS_FIRST -> isBetterLyricsApiEnabled()
            LyricsApiPriority.LYRICALLY_FIRST -> isLyricallyApiEnabled()
        }
        return if (!enabled) Block.DISABLED else Block.RIGHTS
    }

    private fun authorize(use: Purpose): Block? {
        // Provider consent does not establish rights to lyric bodies or release artwork.
        if (use in setOf(Purpose.LYRICS, Purpose.SETUP, Purpose.TTML, Purpose.WORDS, Purpose.TRACK_ID,
                Purpose.DEEZER_RELEASE_ART, Purpose.YOUTUBE_ART)) return Block.RIGHTS
        val settings = appSettings ?: return Block.DISABLED
        if (!settings.integrationsEnabled.value) return Block.DISABLED
        val options = settings.providers.choices.value
        val enabled = when (use) {
            Purpose.LYRICS -> isLrcLibApiEnabled()
            Purpose.TTML -> isBetterLyricsApiEnabled()
            Purpose.WORDS -> isLyricallyApiEnabled()
            Purpose.TRACK_ID -> isLyricallyApiEnabled() && ProviderSettings.ITUNES in options
            Purpose.DEEZER_ART -> isDeezerApiEnabled()
            Purpose.DEEZER_RELEASE_ART, Purpose.YOUTUBE_ART -> false
            Purpose.SPOTIFY_SEARCH -> isSpotifyApiEnabled()
            Purpose.SUMMARY -> isWikipediaApiEnabled()
            Purpose.CANVAS -> settings.appleCanvasEnabled.value
            Purpose.MUSICBRAINZ -> ProviderSettings.MUSICBRAINZ in options
            Purpose.COVER -> ProviderSettings.COVER in options
            Purpose.ACOUSTID -> ProviderSettings.ACOUSTID in options
            Purpose.NOTES -> ProviderSettings.NOTES in options
            Purpose.SETUP -> false
        }
        if (!enabled) return Block.DISABLED
        return settings.providers.connection(use.bulk,
            use == Purpose.CANVAS && settings.appleCanvasNetworkMode.value == CanvasNetworkMode.WIFI_ONLY)
    }

    internal fun client(use: Purpose) = access.client(use)

    private inline fun <reified T> service(use: Purpose, enabled: Boolean, path: String = ""): T? {
        if (!enabled) return null
        return Retrofit.Builder()
            .baseUrl("https://${use.host}/$path")
            .client(client(use))
            .addConverterFactory(GsonConverterFactory.create(GsonBuilder().setStrictness(Strictness.STRICT).create()))
            .build().create(T::class.java)
    }

    val deezerApiService by lazy { service<DeezerApiService>(Purpose.DEEZER_ART, BuildConfig.ENABLE_DEEZER) }
    val lrclibApiService by lazy { service<LRCLibApiService>(Purpose.LYRICS, BuildConfig.ENABLE_LRCLIB) }
    val betterLyricsApiService by lazy { service<BetterLyricsApiService>(Purpose.TTML, BuildConfig.ENABLE_BETTERLYRICS) }
    val ytmusicApiService by lazy { service<YTMusicApiService>(Purpose.YOUTUBE_ART, BuildConfig.ENABLE_YOUTUBE_MUSIC) }
    val spotifySearchApiService by lazy { service<SpotifySearchApiService>(Purpose.SPOTIFY_SEARCH, BuildConfig.ENABLE_SPOTIFY_SEARCH, "v1/") }
    val rhythmLyricsApiService by lazy { service<RhythmLyricsApiService>(Purpose.WORDS, BuildConfig.ENABLE_LYRICALLY_API) }
    val itunesSearchApiService by lazy { service<ITunesSearchApiService>(Purpose.TRACK_ID, BuildConfig.ENABLE_LYRICALLY_API) }
    private val setup by lazy { service<LRCLibApiService>(Purpose.SETUP, BuildConfig.ENABLE_LRCLIB) }
    internal suspend fun setupCandidate(run: chromahub.rhythm.app.core.domain.backup.SetupRun, title: String, artist: String): Boolean {
        if (!run.search || run.published != null) throw ProviderFailure(Block.DISABLED)
        val results = checkNotNull(setup).searchLyrics(trackName = title, artistName = artist)
        return results.validated().isNotEmpty()
    }

    internal fun isArtworkUrl(value: String): Boolean {
        val url = value.toHttpUrlOrNull() ?: return false
        return url.isHttps && url.port == 443 && url.username.isEmpty() && url.password.isEmpty() &&
            Purpose.artwork(url.host) != null
    }

    val genericHttpClient: OkHttpClient by lazy { access.client(null) }

    private fun integrationsOn(): Boolean = appSettings?.integrationsEnabled?.value ?: false
    fun isDeezerApiEnabled(): Boolean = BuildConfig.ENABLE_DEEZER && integrationsOn() && (appSettings?.deezerApiEnabled?.value ?: false)
    fun isLrcLibApiEnabled(): Boolean = BuildConfig.ENABLE_LRCLIB && integrationsOn() && (appSettings?.lrclibApiEnabled?.value ?: false)
    fun isBetterLyricsApiEnabled(): Boolean = BuildConfig.ENABLE_BETTERLYRICS && integrationsOn() && (appSettings?.betterLyricsApiEnabled?.value ?: false)
    fun isYTMusicApiEnabled(): Boolean = BuildConfig.ENABLE_YOUTUBE_MUSIC && integrationsOn() && (appSettings?.ytMusicApiEnabled?.value ?: false)
    fun isSpotifyApiEnabled(): Boolean = BuildConfig.ENABLE_SPOTIFY_SEARCH && integrationsOn() && (appSettings?.spotifyApiEnabled?.value ?: false)
    fun isLyricallyApiEnabled(): Boolean = BuildConfig.ENABLE_LYRICALLY_API && integrationsOn() && (appSettings?.lyricallyApiEnabled?.value ?: false)
    fun isWikipediaApiEnabled(): Boolean = BuildConfig.ENABLE_WIKIPEDIA && integrationsOn() && (appSettings?.wikipediaApiEnabled?.value ?: false)

    // Get Spotify API credentials
    fun getSpotifyClientId(): String = appSettings?.spotifyClientId?.value ?: ""
    fun getSpotifyClientSecret(): String = appSettings?.spotifyClientSecret?.value ?: ""
}
