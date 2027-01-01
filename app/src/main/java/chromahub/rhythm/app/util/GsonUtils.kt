/*
 * SPDX-FileCopyrightText: 2025-2027 Anjishnu Nandi <https://github.com/cromaguy>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.util

import android.net.Uri
import chromahub.rhythm.app.infrastructure.provider.RhythmAlbumArtProvider
import com.google.gson.*
import java.lang.reflect.Type
import androidx.core.net.toUri

/**
 * Provides a single Gson instance configured with custom type adapters that the whole app can reuse.
 * Currently registers an adapter for android.net.Uri so that Uri objects can be safely
 * serialized / deserialized to / from JSON.
 */
object GsonUtils {
    private class UriAdapter : JsonSerializer<Uri>, JsonDeserializer<Uri> {
        override fun serialize(src: Uri?, typeOfSrc: Type?, context: JsonSerializationContext?): JsonElement {
            return JsonPrimitive(src?.toString())
        }

        override fun deserialize(json: JsonElement?, typeOfT: Type?, context: JsonDeserializationContext?): Uri? {
            if (json == null || json is JsonNull) return null
            val uri = json.asString.toUri()
            if (uri.scheme != "content") return uri
            return when (uri.authority) {
                "chromahub.rhythm.app.albumart", "chromahub.rhythm.app.debug.albumart",
                "app.nima.rhythm.albumart", "app.nima.rhythm.debug.albumart", "app.nima.rhythm.benchmark.albumart" ->
                    uri.buildUpon().authority(RhythmAlbumArtProvider.PROVIDER_AUTHORITY).build()
                else -> uri
            }
        }
    }

    val gson: Gson = GsonBuilder()
        .registerTypeAdapter(Uri::class.java, UriAdapter())
        .create()
}
