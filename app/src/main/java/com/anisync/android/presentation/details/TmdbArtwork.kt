package com.anisync.android.presentation.details

import android.content.Context
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import coil3.compose.AsyncImage
import com.anisync.android.R
import com.anisync.android.data.LocalMediaStyle
import com.anisync.android.domain.MediaDetails
import com.anisync.android.presentation.components.downloadImage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

private object Tmdb {
    val client = OkHttpClient.Builder().callTimeout(18, TimeUnit.SECONDS).followRedirects(false).build()
    private val imagePath = Regex("""/[A-Za-z0-9_-]+\.(?:jpg|jpeg|png|webp)""")

    fun credential(context: Context) = EncryptedSharedPreferences.create(
        context, "tmdb_access", MasterKey.Builder(context, "tmdb_artwork_key")
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build(),
        EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
        EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
    )

    fun fetch(key: String, path: String, query: String? = null): JSONObject {
        val url = "https://api.themoviedb.org/3/$path".toHttpUrl().newBuilder()
        val request = Request.Builder()
        if (key.matches(Regex("[a-fA-F0-9]{32}"))) url.addQueryParameter("api_key", key)
        else request.header("Authorization", "Bearer $key")
        if (query != null) url.addQueryParameter("query", query)
        return client.newCall(request.url(url.build()).build()).execute().use {
            if (!it.isSuccessful) throw IOException("HTTP ${it.code}")
            JSONObject(it.body.string())
        }
    }

    fun images(json: JSONObject, poster: Boolean): List<String> {
        val images = json.optJSONArray(if (poster) "posters" else "backdrops") ?: return emptyList()
        return buildList {
            for (i in 0 until images.length()) {
                val path = images.optJSONObject(i)?.optString("file_path") ?: continue
                if (imagePath.matches(path)) add(path)
            }
        }.distinct()
    }
}

private data class Match(val route: String, val label: String)

@Composable
internal fun TmdbArtwork(details: MediaDetails, poster: Boolean, onView: () -> Unit, onClose: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var token by remember { mutableStateOf<String?>(null) }
    var editKey by remember { mutableStateOf(false) }
    var input by remember { mutableStateOf("") }
    var query by rememberSaveable(details.id) { mutableStateOf(details.titleEnglish ?: details.titleRomaji ?: details.titleUserPreferred) }
    var search by remember { mutableStateOf(query) }
    var match by remember { mutableStateOf<Match?>(null) }
    var seasons by remember { mutableStateOf(emptyList<Match>()) }
    var seasonMenu by remember { mutableStateOf(false) }
    var matches by remember { mutableStateOf(emptyList<Match>()) }
    var images by remember { mutableStateOf(emptyList<String>()) }
    var selected by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf(false) }
    var loading by remember { mutableStateOf(false) }
    var retry by remember { mutableIntStateOf(0) }
    var pendingKey by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) {
        try { token = withContext(Dispatchers.IO) { Tmdb.credential(context).getString("key", "").orEmpty() } }
        catch (e: Exception) { if (e is CancellationException) throw e; error = true; token = "" }
    }
    LaunchedEffect(pendingKey) {
        val key = pendingKey ?: return@LaunchedEffect
        loading = true; error = false
        try {
            withContext(Dispatchers.IO) {
                if (key.isNotBlank()) Tmdb.fetch(key, "authentication")
                Tmdb.credential(context).edit().putString("key", key).apply()
            }
            token = key; input = ""; editKey = false
        } catch (e: Exception) { if (e is CancellationException) throw e; error = true }
        finally { loading = false; pendingKey = null }
    }
    LaunchedEffect(token, search, match, retry, editKey) {
        val key = token?.takeIf { it.isNotBlank() && !editKey } ?: return@LaunchedEffect
        val route = match?.route
        matches = emptyList(); seasons = emptyList(); images = emptyList(); selected = null; loading = true; error = false
        try {
            if (route == null) {
                matches = withContext(Dispatchers.IO) {
                    val results = Tmdb.fetch(key, "search/multi", search).getJSONArray("results")
                    buildList {
                        for (i in 0 until results.length()) {
                            val row = results.getJSONObject(i)
                            val type = row.optString("media_type")
                            if (type !in listOf("movie", "tv")) continue
                            val title = row.optString(if (type == "tv") "name" else "title")
                            val year = row.optString(if (type == "tv") "first_air_date" else "release_date").take(4)
                            add(Match("$type/${row.getInt("id")}", listOf(title, year, type.uppercase()).filter(String::isNotBlank).joinToString(" · ")))
                        }
                    }
                }
            } else {
                images = withContext(Dispatchers.IO) { Tmdb.images(Tmdb.fetch(key, "$route/images"), poster) }
                if (poster && route.startsWith("tv/") && "/season/" !in route) {
                    seasons = withContext(Dispatchers.IO) {
                        val rows = Tmdb.fetch(key, route).optJSONArray("seasons")
                        buildList {
                            for (i in 0 until (rows?.length() ?: 0)) {
                                val season = rows?.optJSONObject(i) ?: continue
                                add(Match("$route/season/${season.getInt("season_number")}", season.getString("name")))
                            }
                        }
                    }
                }
            }
        } catch (e: Exception) { if (e is CancellationException) throw e; error = true }
        finally { loading = false }
    }
    Dialog(onDismissRequest = onClose) {
        Surface(shape = RoundedCornerShape(20.dp)) {
            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(stringResource(if (poster) R.string.custom_poster else R.string.custom_banner), style = MaterialTheme.typography.titleLarge)
                Row {
                    TextButton(onClick = onView, enabled = if (poster) details.cover != null || details.coverUrl != null else details.bannerUrl != null || details.trailer?.thumbnail != null) { Text(stringResource(R.string.custom_view)) }
                    TextButton(onClick = { editKey = !editKey; input = ""; error = false }) { Text("TMDB API") }
                }
                if (token == "" || editKey) {
                    OutlinedTextField(input, { input = it }, singleLine = true,
                        label = { Text(stringResource(R.string.custom_api_key)) },
                        visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth())
                    Row {
                        TextButton(onClick = { pendingKey = input.trim() }, enabled = input.isNotBlank() && !loading) { Text(stringResource(R.string.save)) }
                        if (!token.isNullOrEmpty()) TextButton(onClick = { pendingKey = "" }, enabled = !loading) { Text(stringResource(R.string.custom_disconnect)) }
                    }
                    androidx.compose.foundation.Image(androidx.compose.ui.res.painterResource(R.drawable.tmdb_attribution),
                        contentDescription = "TMDB", modifier = Modifier.width(90.dp).height(16.dp))
                    Text("This product uses the TMDB API but is not endorsed or certified by TMDB.", style = MaterialTheme.typography.bodySmall)
                } else if (!token.isNullOrEmpty()) {
                    if (match == null) {
                        OutlinedTextField(query, { query = it }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                            label = { Text(stringResource(R.string.search)) })
                        TextButton(onClick = { search = query.trim(); retry++ }, enabled = query.isNotBlank()) { Text(stringResource(R.string.search)) }
                        LazyColumn(Modifier.weight(1f, fill = false)) {
                            items(matches, key = { it.route }) { result ->
                                Text(result.label, Modifier.fillMaxWidth().clickable { match = result }.padding(vertical = 10.dp))
                            }
                        }
                    } else if (selected == null) {
                        TextButton(onClick = { match = null }) { Text("‹  ${match?.label.orEmpty()}") }
                        if (seasons.isNotEmpty()) Box {
                            TextButton(onClick = { seasonMenu = true }) { Text(stringResource(R.string.stat_season)) }
                            DropdownMenu(expanded = seasonMenu, onDismissRequest = { seasonMenu = false }) {
                                seasons.forEach { season ->
                                    DropdownMenuItem(text = { Text(season.label) }, onClick = { seasonMenu = false; match = season })
                                }
                            }
                        }
                        LazyVerticalGrid(GridCells.Adaptive(if (poster) 76.dp else 120.dp), Modifier.weight(1f, fill = false),
                            horizontalArrangement = Arrangement.spacedBy(4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            items(images, key = { it }) { path ->
                                AsyncImage("https://image.tmdb.org/t/p/${if (poster) "w342" else "w300"}$path", stringResource(R.string.custom_view),
                                    Modifier.fillMaxWidth().aspectRatio(if (poster) 0.67f else 1.78f)
                                        .clip(RoundedCornerShape(6.dp)).clickable { selected = path }, contentScale = ContentScale.Fit)
                            }
                        }
                    } else {
                        val url = "https://image.tmdb.org/t/p/original$selected"
                        AsyncImage(url, null, Modifier.fillMaxWidth().weight(1f, fill = false).aspectRatio(if (poster) 0.67f else 1.78f), contentScale = ContentScale.Fit)
                        Row {
                            TextButton(onClick = { selected = null }) { Text(stringResource(R.string.back)) }
                            TextButton(onClick = { downloadImage(context, url) }) { Text(stringResource(R.string.cd_download)) }
                            TextButton(enabled = !loading, onClick = {
                                loading = true
                                error = false
                                scope.launch {
                                    try { LocalMediaStyle.saveArtwork(details.id, poster, url); onClose() }
                                    catch (e: Exception) { if (e is CancellationException) throw e; error = true }
                                    finally { loading = false }
                                }
                            }) { Text(stringResource(R.string.apply)) }
                        }
                    }
                    if (!loading && !error && (if (match == null) matches.isEmpty() else images.isEmpty()))
                        Text(stringResource(R.string.custom_no_art))
                }
                if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (error) {
                    Text(stringResource(R.string.custom_network_error))
                    if (!token.isNullOrEmpty() && !editKey) TextButton(onClick = { retry++ }) { Text(stringResource(R.string.retry)) }
                }
                val style = LocalMediaStyle.styles.value[details.id]
                if ((if (poster) style?.poster else style?.banner) != null)
                    TextButton(onClick = {
                        LocalMediaStyle.edit(details.id) { if (poster) it.copy(poster = null) else it.copy(banner = null) }; onClose()
                    }) { Text(stringResource(R.string.custom_restore)) }
            }
        }
    }
}

@Composable
internal fun ArtworkDialog(details: MediaDetails, poster: Boolean, onClose: () -> Unit) {
    var full by rememberSaveable(details.id, poster) { mutableStateOf(false) }
    val images = listOfNotNull(details.cover?.extraLarge ?: details.coverUrl,
        details.bannerUrl ?: details.trailer?.thumbnail).distinct()
    if (full && images.isNotEmpty()) {
        com.anisync.android.presentation.components.ImageViewerDialog(images,
            if (poster) 0 else images.lastIndex, onDismiss = { full = false })
    } else TmdbArtwork(details, poster, onView = { full = images.isNotEmpty() }, onClose = onClose)
}
