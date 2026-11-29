package com.anisync.android.data

import android.content.Context
import android.content.SharedPreferences
import com.anisync.android.domain.CoverImage
import com.anisync.android.domain.LibraryEntry
import com.anisync.android.domain.MediaDetails
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import java.io.File
import java.io.IOException
import android.graphics.BitmapFactory
import com.anisync.android.data.media.MediaHttp
import okhttp3.Request
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class MediaStyle(val alias: String? = null, val poster: String? = null, val banner: String? = null) {
    fun applyTo(entry: LibraryEntry) = entry.copy(
        displayAlias = alias,
        cover = poster?.let { CoverImage(extraLarge = it) } ?: entry.cover,
        coverUrl = poster ?: entry.coverUrl, bannerUrl = banner ?: entry.bannerUrl
    )

    fun applyTo(details: MediaDetails) = details.copy(
        cover = poster?.let { CoverImage(extraLarge = it) } ?: details.cover,
        coverUrl = poster ?: details.coverUrl, bannerUrl = banner ?: details.bannerUrl
    )
}

object LocalMediaStyle {
    private lateinit var artworkDir: File
    private val original = Regex("""https://image\.tmdb\.org/t/p/original/([A-Za-z0-9_-]+\.(?:jpg|jpeg|png|webp))""")
    private lateinit var prefs: SharedPreferences
    private val records = MutableStateFlow(emptyMap<Int, MediaStyle>())
    val styles = records.asStateFlow()

    fun init(context: Context) {
        artworkDir = File(context.noBackupFilesDir, "selected_artwork")
        prefs = context.getSharedPreferences("local_media_style", Context.MODE_PRIVATE)
        records.value = buildMap {
            prefs.all.forEach { (key, value) ->
                val id = key.toIntOrNull() ?: return@forEach
                val json = (value as? String)?.let { runCatching { JSONObject(it) }.getOrNull() } ?: return@forEach
                fun field(name: String) = json.optString(name).takeIf { it.isNotBlank() }
                put(id, MediaStyle(field("alias"), field("poster"), field("banner")))
            }
        }
    }

    @Synchronized
    fun edit(id: Int, change: (MediaStyle) -> MediaStyle) {
        val value = change(records.value[id] ?: MediaStyle())
        val editor = prefs.edit()
        if (value == MediaStyle()) editor.remove(id.toString())
        else editor.putString(id.toString(), JSONObject().put("alias", value.alias)
            .put("poster", value.poster).put("banner", value.banner).toString())
        editor.apply()
        records.value = if (value == MediaStyle()) records.value - id else records.value + (id to value)
    }

    fun pinnedFile(url: String): File? {
        if (!::artworkDir.isInitialized) return null
        val name = original.matchEntire(url)?.groupValues?.get(1) ?: return null
        return File(artworkDir, name).takeIf { it.isFile }
    }

    suspend fun saveArtwork(id: Int, poster: Boolean, url: String) = withContext(Dispatchers.IO) {
        val name = original.matchEntire(url)?.groupValues?.get(1) ?: throw IOException("Invalid artwork")
        if (pinnedFile(url) == null) {
            artworkDir.mkdirs()
            val temp = File.createTempFile("art-", ".tmp", artworkDir)
            try {
                MediaHttp.imageClient.newCall(Request.Builder().url(url).build()).execute().use { response ->
                    if (!response.isSuccessful) throw IOException("Artwork unavailable")
                    response.body.byteStream().use { input ->
                        temp.outputStream().use { output ->
                            val buffer = ByteArray(32768)
                            var size = 0L
                            while (true) {
                                val count = input.read(buffer)
                                if (count < 0) break
                                size += count
                                if (size > 64L * 1024 * 1024) throw IOException("Artwork too large")
                                output.write(buffer, 0, count)
                            }
                        }
                    }
                }
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(temp.path, bounds)
                if (bounds.outWidth <= 0 || bounds.outHeight <= 0) throw IOException("Invalid image")
                if (!temp.renameTo(File(artworkDir, name)) && pinnedFile(url) == null) throw IOException("Cannot save artwork")
            } finally { temp.delete() }
        }
        edit(id) { if (poster) it.copy(poster = url) else it.copy(banner = url) }
    }

    // AniList's image sizes carry the same media id (e.g. bx123-... and b123-...).
    private val cdnArt = Regex("""https://(?:s4\.anilist\.co|s\.anilist\.co)/file/anilistcdn/media/(anime|manga)/(cover/(?:large|medium|small)|banner)/[a-z]*(\d+)(?:[-.].*)""")
    fun replacement(url: String, styles: Map<Int, MediaStyle> = records.value): String? {
        if (styles.isEmpty()) return null
        val match = cdnArt.matchEntire(url) ?: return null
        val style = styles[match.groupValues[3].toIntOrNull()] ?: return null
        return if (match.groupValues[2] == "banner") style.banner else style.poster
    }
}
