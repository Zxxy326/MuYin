package tv.music.player.core.theme

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.util.LruCache
import android.util.Size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.core.graphics.ColorUtils
import androidx.palette.graphics.Palette
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import tv.music.player.core.lyrics.EmbeddedTags
import tv.music.player.core.playback.DemoTrack
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

class CoverArt(val image: ImageBitmap, val accent: Color)

/** 封面缺失时由音源 JS pic 动作补全（对齐上游 v1.7.2）。 */
val LocalTrackPicProvider = compositionLocalOf<(suspend (DemoTrack) -> String?)?> { null }

/** 低清或缺失封面时按歌名/歌手查找高清封面。 */
val LocalTrackCoverFallback = compositionLocalOf<(suspend (DemoTrack, Int) -> String?)?> { null }

private val coverCache = object : LruCache<String, CoverArt>(8) {}
private val thumbCache = object : LruCache<String, CoverArt>(64) {}
private val fallbackCoverArt: CoverArt by lazy { buildCoverArt() }

private fun cacheFor(maxSize: Int): LruCache<String, CoverArt> =
    if (maxSize >= 480) coverCache else thumbCache

private fun cacheKey(url: String, maxSize: Int, needAccent: Boolean): String =
    "$maxSize|${if (needAccent) 1 else 0}|$url"
private val coverClient = OkHttpClient.Builder()
    .connectTimeout(8, TimeUnit.SECONDS)
    .readTimeout(12, TimeUnit.SECONDS)
    .build()

private const val MAX_COVER_BYTES = 12 * 1024 * 1024

@Composable
fun rememberCoverArt(
    url: String? = null,
    maxSize: Int = 960,
    needAccent: Boolean = true,
): CoverArt {
    val fallback = fallbackCoverArt
    val context = LocalContext.current.applicationContext
    val cache = cacheFor(maxSize)
    var art by remember(url, maxSize, needAccent) {
        mutableStateOf(url?.let { cache.get(cacheKey(it, maxSize, needAccent)) } ?: fallback)
    }
    LaunchedEffect(url, maxSize, needAccent) {
        val target = url?.trim().orEmpty()
        if (target.isBlank()) {
            art = fallback
            return@LaunchedEffect
        }
        val key = cacheKey(target, maxSize, needAccent)
        cache.get(key)?.let {
            art = it
            return@LaunchedEffect
        }
        val loaded = withContext(Dispatchers.IO) { loadCover(context, target, maxSize, needAccent) }
        if (loaded != null) {
            cache.put(key, loaded)
            art = loaded
        }
    }
    return art
}

@Composable
fun rememberTrackCoverArt(
    track: DemoTrack,
    maxSize: Int = 960,
    needAccent: Boolean = true,
): CoverArt {
    val picProvider = LocalTrackPicProvider.current
    val fallbackProvider = LocalTrackCoverFallback.current
    val context = LocalContext.current.applicationContext
    val cache = cacheFor(maxSize)
    var url by remember(track.id, track.artworkUrl) { mutableStateOf(track.artworkUrl) }
    var art by remember(track.id, track.artworkUrl, maxSize, needAccent) {
        mutableStateOf(
            url.takeIf { it.isNotBlank() }?.let { cache.get(cacheKey(it, maxSize, needAccent)) }
                ?: fallbackCoverArt
        )
    }
    LaunchedEffect(track.id, track.artworkUrl) {
        if (url.isBlank() && picProvider != null) {
            val pic = withContext(Dispatchers.IO) { runCatching { picProvider.invoke(track) }.getOrNull() }
            if (!pic.isNullOrBlank()) url = pic
        }
    }
    LaunchedEffect(url, maxSize, needAccent, fallbackProvider) {
        val target = url.trim()
        val minWidth = minimumCoverWidth(maxSize)
        val primary = if (target.isBlank()) null else loadCachedCover(context, target, maxSize, needAccent)
        primary?.let { art = it }
        if (maxSize < FALLBACK_MIN_SIZE || fallbackProvider == null) {
            if (primary == null) art = fallbackCoverArt
            return@LaunchedEffect
        }
        if (primary != null && primary.isSharpEnough(minWidth)) return@LaunchedEffect
        val fallbackUrl = withContext(Dispatchers.IO) {
            runCatching { fallbackProvider.invoke(track, minWidth) }.getOrNull()
        }?.trim().orEmpty()
        if (fallbackUrl.isBlank() || fallbackUrl == target) {
            if (primary == null) art = fallbackCoverArt
            return@LaunchedEffect
        }
        val fallback = loadCachedCover(context, fallbackUrl, maxSize, needAccent)
        if (fallback != null && (primary == null || fallback.isLargerThan(primary))) {
            art = fallback
        } else if (primary == null) {
            art = fallbackCoverArt
        }
    }
    return art
}

private const val FALLBACK_MIN_SIZE = 480

private fun minimumCoverWidth(maxSize: Int): Int = when {
    maxSize >= 1280 -> 800
    maxSize >= 960 -> 600
    maxSize >= 480 -> 400
    else -> 0
}

private fun CoverArt.isSharpEnough(minWidth: Int): Boolean =
    minWidth <= 0 || maxOf(image.width, image.height) >= minWidth

private fun CoverArt.isLargerThan(other: CoverArt): Boolean =
    maxOf(image.width, image.height) > maxOf(other.image.width, other.image.height)

private suspend fun loadCachedCover(
    context: Context,
    url: String,
    maxSize: Int,
    needAccent: Boolean,
): CoverArt? {
    val key = cacheKey(url, maxSize, needAccent)
    cacheFor(maxSize).get(key)?.let { return it }
    val loaded = withContext(Dispatchers.IO) { loadCover(context, url, maxSize, needAccent) } ?: return null
    cacheFor(maxSize).put(key, loaded)
    return loaded
}

suspend fun prefetchCover(context: Context, url: String?, maxSize: Int = 1280) {
    val target = url?.trim().orEmpty()
    if (target.isBlank()) return
    val key = cacheKey(target, maxSize, true)
    if (cacheFor(maxSize).get(key) != null) return
    withContext(Dispatchers.IO) {
        if (cacheFor(maxSize).get(key) != null) return@withContext
        loadCover(context, target, maxSize, true)?.let { cacheFor(maxSize).put(key, it) }
    }
}

private fun loadCover(context: Context, url: String, maxSize: Int, needAccent: Boolean): CoverArt? = runCatching {
    val decoded = if (url.startsWith("content://") || url.startsWith("file://")) {
        decodeLocal(context, url)
    } else {
        decodeHttp(context, url, maxSize)
    } ?: return null
    val bitmap = if (decoded.width > maxSize || decoded.height > maxSize) {
        val ratio = maxSize.toFloat() / maxOf(decoded.width, decoded.height)
        Bitmap.createScaledBitmap(
            decoded,
            (decoded.width * ratio).toInt().coerceAtLeast(1),
            (decoded.height * ratio).toInt().coerceAtLeast(1),
            true,
        )
    } else {
        decoded
    }
    if (!needAccent) {
        return CoverArt(bitmap.asImageBitmap(), fallbackCoverArt.accent)
    }
    val paletteSize = 96
    val scaled = Bitmap.createScaledBitmap(bitmap, paletteSize, paletteSize, true)
    val palette = Palette.from(scaled).maximumColorCount(16).generate()
    val swatch = palette.lightVibrantSwatch
        ?: palette.vibrantSwatch
        ?: palette.mutedSwatch
        ?: palette.dominantSwatch
    val accent = normalizeAccent(Color(swatch?.rgb ?: 0xFF9ED8CC.toInt()))
    CoverArt(bitmap.asImageBitmap(), accent)
}.getOrNull()

private fun decodeHttp(context: Context, url: String, maxSize: Int): Bitmap? {
    for (candidate in coverMirrors(url, maxSize)) {
        CoverDiskCache.read(context, candidate)?.let { bytes ->
            val bitmap = runCatching { BitmapFactory.decodeByteArray(bytes, 0, bytes.size) }.getOrNull()
            if (bitmap != null) return bitmap
            CoverDiskCache.remove(context, candidate)
        }
        val downloaded = runCatching {
            val request = Request.Builder()
                .url(candidate)
                .header("User-Agent", "TVMusic/1.0")
                .build()
            coverClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@use null
                val bytes = response.body.bytes()
                if (bytes.size < 256 || bytes.size > MAX_COVER_BYTES) return@use null
                val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return@use null
                bytes to bitmap
            }
        }.getOrNull() ?: continue
        CoverDiskCache.write(context, candidate, downloaded.first)
        return downloaded.second
    }
    return null
}

private fun coverMirrors(raw: String, maxSize: Int): List<String> {
    val url = raw.trim()
    if (url.isBlank()) return emptyList()
    val https = if (url.startsWith("http://")) {
        "https://" + url.removePrefix("http://")
    } else {
        url
    }
    val mirrors = linkedSetOf<String>()
    when {
        https.contains("y.gtimg.cn/") || https.contains("y.qq.com/") -> {
            val sizes = when {
                maxSize >= 1280 -> listOf(1500, 1200, 800, 500)
                maxSize >= 480 -> listOf(1200, 800, 500)
                else -> emptyList()
            }
            val base = https.replace("y.qq.com", "y.gtimg.cn")
            for (size in sizes) {
                mirrors += base.replace(Regex("R\\d+x\\d+"), "R${size}x${size}")
            }
            mirrors += https
            mirrors += https.replace("y.gtimg.cn", "y.qq.com")
        }
        https.contains("music.126.net/") -> {
            val base = https.substringBefore('?')
            if (maxSize >= 480) {
                mirrors += "$base?param=1300y1300"
                mirrors += "$base?param=1024y1024"
                mirrors += "$base?param=800y800"
            } else {
                mirrors += "$base?param=320y320"
            }
            mirrors += https
        }
        https.contains("coverartarchive.org/") -> {
            mirrors += https
            if (https.contains("/front-1200")) {
                mirrors += https.replace("/front-1200", "/front-500")
                mirrors += https.replace("/front-1200", "/front")
            }
        }
        else -> mirrors += https
    }
    return mirrors.toList()
}

private object CoverDiskCache {
    private const val MAX_ENTRY_BYTES = 6 * 1024 * 1024
    private const val MAX_TOTAL_BYTES = 48L * 1024 * 1024
    private val lock = Any()

    private fun dir(context: Context): File =
        File(context.filesDir, "cover_cache").also { it.mkdirs() }

    private fun file(context: Context, url: String): File =
        File(dir(context), sha256(url) + ".img")

    fun read(context: Context, url: String): ByteArray? = runCatching {
        synchronized(lock) {
            val file = file(context, url)
            if (!file.isFile || file.length() !in 1..MAX_ENTRY_BYTES.toLong()) return null
            file.readBytes()
        }
    }.getOrNull()

    fun write(context: Context, url: String, bytes: ByteArray) {
        if (bytes.size > MAX_ENTRY_BYTES) return
        runCatching {
            synchronized(lock) {
                val file = file(context, url)
                if (file.isFile && file.length() == bytes.size.toLong()) return
                val temp = File(file.parentFile, file.name + ".tmp")
                temp.writeBytes(bytes)
                if (!temp.renameTo(file)) {
                    temp.copyTo(file, overwrite = true)
                    temp.delete()
                }
                prune(context)
            }
        }
    }

    fun remove(context: Context, url: String) {
        runCatching { synchronized(lock) { file(context, url).delete() } }
    }

    private fun prune(context: Context) {
        val files = dir(context).listFiles()?.filter { it.isFile } ?: return
        var total = files.sumOf { it.length() }
        if (total <= MAX_TOTAL_BYTES) return
        files.sortedBy { it.lastModified() }.forEach { file ->
            if (total <= MAX_TOTAL_BYTES * 3 / 4) return
            val size = file.length()
            if (file.delete()) total -= size
        }
    }

    private fun sha256(value: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(value.toByteArray())
        return digest.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    }
}

private fun decodeLocal(context: Context, url: String): Bitmap? {
    val uri = Uri.parse(url)
    val embedded = runCatching {
        val retriever = MediaMetadataRetriever()
        try {
            if (uri.scheme == "file") retriever.setDataSource(uri.path)
            else retriever.setDataSource(context, uri)
            retriever.embeddedPicture?.let { BitmapFactory.decodeByteArray(it, 0, it.size) }
        } finally {
            runCatching { retriever.release() }
        }
    }.getOrNull()
    if (embedded != null) return embedded
    val tagged = runCatching {
        EmbeddedTags.read(context, url).picture?.let { BitmapFactory.decodeByteArray(it, 0, it.size) }
    }.getOrNull()
    if (tagged != null) return tagged
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        return runCatching {
            context.contentResolver.loadThumbnail(uri, Size(512, 512), null)
        }.getOrNull()
    }
    return null
}

private fun buildCoverArt(): CoverArt {
    val size = 512
    val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bitmap)
    val paint = Paint(Paint.ANTI_ALIAS_FLAG)

    paint.shader = LinearGradient(
        0f, 0f, size.toFloat(), size.toFloat(),
        intArrayOf(0xFFF1E4D6.toInt(), 0xFFD8E2F3.toInt(), 0xFFCDE9DC.toInt()),
        null,
        Shader.TileMode.CLAMP,
    )
    canvas.drawRect(0f, 0f, size.toFloat(), size.toFloat(), paint)

    paint.shader = null
    paint.color = 0x40FFFFFF
    canvas.drawCircle(size * 0.23f, size * 0.22f, size * 0.30f, paint)
    paint.color = 0x30F0B98A
    canvas.drawCircle(size * 0.80f, size * 0.78f, size * 0.28f, paint)

    val cx = size * 0.62f
    val cy = size * 0.58f
    paint.style = Paint.Style.FILL
    paint.color = 0xFF39414F.toInt()
    canvas.drawCircle(cx, cy, size * 0.31f, paint)
    paint.style = Paint.Style.STROKE
    paint.strokeWidth = 2.5f
    for (i in 0..5) {
        paint.color = ColorUtils.setAlphaComponent(0xFFFFFFFF.toInt(), 110 - i * 15)
        canvas.drawCircle(cx, cy, size * (0.285f - i * 0.045f), paint)
    }
    paint.style = Paint.Style.FILL
    paint.color = 0xFFBFE3D6.toInt()
    canvas.drawCircle(cx, cy, size * 0.055f, paint)
    paint.color = 0xFF39414F.toInt()
    canvas.drawCircle(cx, cy, size * 0.016f, paint)

    val scaled = Bitmap.createScaledBitmap(bitmap, 96, 96, true)
    val palette = Palette.from(scaled).maximumColorCount(12).generate()
    val swatch = palette.lightVibrantSwatch
        ?: palette.vibrantSwatch
        ?: palette.mutedSwatch
        ?: palette.dominantSwatch
    val accent = normalizeAccent(Color(swatch?.rgb ?: 0xFF9ED8CC.toInt()))

    return CoverArt(bitmap.asImageBitmap(), accent)
}

private fun normalizeAccent(color: Color): Color {
    val hsl = FloatArray(3)
    ColorUtils.colorToHSL(color.toArgb(), hsl)
    hsl[1] = hsl[1].coerceIn(0.30f, 0.55f)
    hsl[2] = hsl[2].coerceIn(0.66f, 0.78f)
    return Color(ColorUtils.HSLToColor(hsl))
}
