package chromahub.rhythm.app

import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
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

    @Test fun integrationsExposeLyricsWithoutRetiredMetadataServices() {
        val settings = AppSettings.getInstance(compose.activity)
        val original = settings.integrationsEnabled.value
        val allowed = settings.lrclibApiEnabled.value
        try {
            settings.setLrcLibApiEnabled(false)
            settings.setIntegrationsEnabled(false)
            compose.setContent { ApiManagementSettingsScreen {} }
            compose.onNodeWithText(compose.activity.getString(R.string.provider_local)).assertExists()
            compose.onNode(isToggleable() and isEnabled()).assertIsOff().performClick()
            compose.onNodeWithText(compose.activity.getString(R.string.onboarding_integration_lrclib))
                .performScrollTo().performClick()
            compose.runOnIdle { assertEquals(true, settings.lrclibApiEnabled.value) }
            compose.onNodeWithText(compose.activity.getString(R.string.musicbrainz_permission)).assertDoesNotExist()
            compose.onNodeWithText(compose.activity.getString(R.string.acoustid_permission)).assertDoesNotExist()
        } finally {
            settings.setLrcLibApiEnabled(allowed)
            settings.setIntegrationsEnabled(original)
        }
    }

    @Test fun enabledLyricsRespectNetworkAndMasterSwitch() {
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
            val block = if (BuildConfig.ENABLE_LRCLIB) settings.providers.connection(false, false)
                else chromahub.rhythm.app.network.Block.DISABLED
            assertEquals(block, NetworkClient.lyricAccess(first))
            settings.setIntegrationsEnabled(false)
            assertEquals(chromahub.rhythm.app.network.Block.DISABLED, NetworkClient.lyricAccess(first))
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
