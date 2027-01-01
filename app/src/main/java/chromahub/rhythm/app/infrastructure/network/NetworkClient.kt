/*
 * SPDX-FileCopyrightText: 2025-2027 Anjishnu Nandi <https://github.com/cromaguy>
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

    fun initialize(appSettings: AppSettings) {
        this.appSettings = appSettings
        permissionsChanged()
    }

    internal fun permissionsChanged() {
        generation.incrementAndGet()
        access.revoke()
    }

    internal fun lyricAccess(provider: LyricsApiPriority): Block? = authorize(when (provider) {
        LyricsApiPriority.LRCLIB_FIRST -> Purpose.LYRICS
        LyricsApiPriority.BETTERLYRICS_FIRST -> Purpose.TTML
        LyricsApiPriority.LYRICALLY_FIRST -> Purpose.WORDS
    })

    private fun authorize(use: Purpose): Block? {
        if (use in setOf(Purpose.SETUP,
                Purpose.DEEZER_RELEASE_ART, Purpose.YOUTUBE_ART)) return Block.RIGHTS
        val settings = appSettings ?: return Block.DISABLED
        if (!settings.integrationsEnabled.value) return Block.DISABLED
        val enabled = when (use) {
            Purpose.LYRICS -> isLrcLibApiEnabled()
            Purpose.TTML -> isBetterLyricsApiEnabled()
            Purpose.WORDS, Purpose.TRACK_ID -> isLyricallyApiEnabled()
            Purpose.DEEZER_ART -> isDeezerApiEnabled()
            Purpose.DEEZER_RELEASE_ART, Purpose.YOUTUBE_ART -> false
            Purpose.SPOTIFY_SEARCH -> isSpotifyApiEnabled()
            Purpose.SUMMARY -> isWikipediaApiEnabled()
            Purpose.CANVAS -> settings.appleCanvasEnabled.value && backgroundMediaNetworkAllowed() &&
                settings.liteModeState.value.allowsHeavyVisuals
            Purpose.MUSICBRAINZ, Purpose.COVER, Purpose.ACOUSTID, Purpose.NOTES, Purpose.SETUP -> false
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
    private fun backgroundMediaNetworkAllowed(): Boolean = appSettings?.isBackgroundMediaNetworkAllowed?.value ?: true
    fun isDeezerApiEnabled(): Boolean = BuildConfig.ENABLE_DEEZER && integrationsOn() && backgroundMediaNetworkAllowed() && (appSettings?.deezerApiEnabled?.value ?: false)
    fun isLrcLibApiEnabled(): Boolean = BuildConfig.ENABLE_LRCLIB && integrationsOn() && (appSettings?.lrclibApiEnabled?.value ?: false)
    fun isBetterLyricsApiEnabled(): Boolean = BuildConfig.ENABLE_BETTERLYRICS && integrationsOn() && (appSettings?.betterLyricsApiEnabled?.value ?: false)
    fun isYTMusicApiEnabled(): Boolean = BuildConfig.ENABLE_YOUTUBE_MUSIC && integrationsOn() && (appSettings?.ytMusicApiEnabled?.value ?: false)
    fun isSpotifyApiEnabled(): Boolean = BuildConfig.ENABLE_SPOTIFY_SEARCH && integrationsOn() && (appSettings?.spotifyApiEnabled?.value ?: false)
    fun isLyricallyApiEnabled(): Boolean = BuildConfig.ENABLE_LYRICALLY_API && integrationsOn() && (appSettings?.lyricallyApiEnabled?.value ?: false)
    fun isWikipediaApiEnabled(): Boolean = BuildConfig.ENABLE_WIKIPEDIA && integrationsOn() && backgroundMediaNetworkAllowed() && (appSettings?.wikipediaApiEnabled?.value ?: false)

    // Get Spotify API credentials
    fun getSpotifyClientId(): String = appSettings?.spotifyClientId?.value ?: ""
    fun getSpotifyClientSecret(): String = appSettings?.spotifyClientSecret?.value ?: ""
}
