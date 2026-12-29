package chromahub.rhythm.app

import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import chromahub.rhythm.app.network.ProviderSettings
import chromahub.rhythm.app.shared.data.model.AppSettings
import chromahub.rhythm.app.shared.presentation.screens.settings.ApiManagementSettingsScreen
import org.junit.Rule
import androidx.test.platform.app.InstrumentationRegistry
import chromahub.rhythm.app.network.NetworkClient
import chromahub.rhythm.app.util.ImageUtils
import coil.Coil
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

class ProviderAndroidTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun localOnlyAndSeparateTrackIdPermission() {
        val settings = AppSettings.getInstance(compose.activity)
        val original = settings.integrationsEnabled.value
        val providers = settings.providers
        val acoust = ProviderSettings.ACOUSTID in providers.choices.value
        val allowed = ProviderSettings.ITUNES in providers.choices.value
        try {
            settings.setIntegrationsEnabled(false)
            providers.set(ProviderSettings.ITUNES, false)
            providers.set(ProviderSettings.ACOUSTID, false)
            compose.setContent { ApiManagementSettingsScreen {} }
            val local = compose.activity.getString(R.string.provider_local)
            val trackId = compose.activity.getString(R.string.provider_itunes)
            compose.onNodeWithText(local).assertExists()
            val master = compose.onNode(isToggleable() and isEnabled())
            master.assertIsOff().performClick()
            compose.onNodeWithText(trackId).performScrollTo().performClick()
            compose.runOnIdle {
                assertEquals(true, ProviderSettings.ITUNES in providers.choices.value)
                assertEquals(false, NetworkClient.isLyricallyApiEnabled())
            }
            compose.onNodeWithText(trackId).performClick()
            compose.runOnIdle { assertEquals(false, ProviderSettings.ITUNES in providers.choices.value) }
            val lookup = compose.activity.getString(R.string.acoustid_permission)
            compose.onNodeWithText(lookup).performScrollTo().performClick()
            compose.runOnIdle {
                assertEquals(true, ProviderSettings.ACOUSTID in providers.choices.value)
                assertEquals(false, ProviderSettings.ITUNES in providers.choices.value)
            }
            compose.onNodeWithText(lookup).performClick()
            compose.runOnIdle { assertEquals(false, ProviderSettings.ACOUSTID in providers.choices.value) }
        } finally {
            providers.set(ProviderSettings.ACOUSTID, acoust)
            providers.set(ProviderSettings.ITUNES, allowed)
            settings.setIntegrationsEnabled(original)
        }
    }

    @Test fun lyricRightsRemainSeparateFromNetworkConsent() {
        val settings = AppSettings.getInstance(compose.activity)
        val previous = settings.integrationsEnabled.value
        val enabled = settings.lrclibApiEnabled.value
        val first = chromahub.rhythm.app.shared.data.model.LyricsApiPriority.LRCLIB_FIRST
        try {
            NetworkClient.initialize(settings)
            settings.setIntegrationsEnabled(true)
            settings.setLrcLibApiEnabled(false)
            assertEquals(chromahub.rhythm.app.network.Block.DISABLED, NetworkClient.lyricAccess(first))
            settings.setLrcLibApiEnabled(true)
            val block = if (BuildConfig.ENABLE_LRCLIB) chromahub.rhythm.app.network.Block.RIGHTS
                else chromahub.rhythm.app.network.Block.DISABLED
            assertEquals(block, NetworkClient.lyricAccess(first))
        } finally {
            settings.setLrcLibApiEnabled(enabled)
            settings.setIntegrationsEnabled(previous)
        }
    }

    @Test fun deniedImageCannotFallBackToAnUnguardedConnection() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val original = Coil.imageLoader(context)
        val guarded = original.newBuilder().okHttpClient(NetworkClient.genericHttpClient).build()
        val calls = AtomicInteger()
        ServerSocket(0, 4, InetAddress.getByName("127.0.0.1")).use { server ->
            val listener = thread {
                try {
                    while (!server.isClosed) server.accept().use { socket ->
                        calls.incrementAndGet()
                        socket.getOutputStream().write("HTTP/1.1 403 Forbidden\r\nContent-Length: 0\r\n\r\n".toByteArray())
                    }
                } catch (error: SocketException) {
                    if (!server.isClosed) throw error
                }
            }
            try {
                Coil.setImageLoader(guarded)
                val uri = Uri.parse("http://127.0.0.1:${server.localPort}/fixture")
                assertNull(runBlocking { ImageUtils.loadArtworkBitmap(context, uri) })
            } finally {
                Coil.setImageLoader(original)
                server.close()
                listener.join()
            }
        }
        assertEquals(0, calls.get())
    }
}
