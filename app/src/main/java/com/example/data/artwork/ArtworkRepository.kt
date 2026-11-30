package com.example.data.artwork

import android.content.Context
import android.graphics.BitmapFactory
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.util.Log
import android.util.LruCache
import androidx.core.content.FileProvider
import com.example.data.local.dao.TrackDao
import com.example.domain.model.Track
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

/** A validated, app-private original artwork file. */
data class Artwork(
    val file: File,
    val contentUri: Uri?,
    val width: Int,
    val height: Int,
    val byteCount: Long,
    val sourceUrl: String
) {
    val isHighRes: Boolean
        get() = ArtworkPolicy.isHighRes(ArtworkInfo(width, height))
}

/** The bounded payload handed to MediaSession/Android Auto. */
data class MediaArtwork(
    val uri: Uri?,
    val data: ByteArray?,
    val width: Int,
    val height: Int
)

/**
 * Single owner of durable artwork.
 *
 * Display images still go through Coil. This repository exists for the jobs Coil must not
 * own: resolving the highest genuine source, validating bytes, writing an original file
 * into app-private storage, associating it with a Room track, and handing MediaSession a
 * stable `content://` URI plus a small JPEG.
 *
 * Only downloaded tracks are persisted. Streamed tracks use Coil's bounded disk cache; this
 * keeps `filesDir/artwork` from growing with every search result.
 */
class ArtworkRepository(
    private val context: Context,
    private val trackDao: TrackDao,
    private val client: OkHttpClient = defaultClient()
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val artworkDir = File(context.filesDir, "artwork").apply { mkdirs() }
    private val inFlight = ConcurrentHashMap<String, Deferred<Artwork?>>()

    /**
     * 512 px JPEGs already encoded for MediaSession. Keyed by path + mtime + size, so a
     * replaced cover can never reuse stale bytes. This keeps `startPlayback` off the JPEG
     * encoder on every song after the first.
     */
    private val mediaDataCache = object : LruCache<String, ByteArray>(16) {}

    /**
     * A synchronous lookup for the playback path. It only stats the recorded file (or a
     * deterministic filename from an older build) and never decodes pixels.
     */
    fun localArtworkOrNull(track: Track): Artwork? {
        val path = track.artworkLocalPath?.takeIf { it.isNotBlank() }
            ?: findFile(track.id)?.absolutePath
            ?: return null
        val file = File(path)
        if (!file.exists() || file.length() <= 0L) return null
        return Artwork(
            file = file,
            contentUri = contentUriFor(file),
            width = track.artworkWidth,
            height = track.artworkHeight,
            byteCount = file.length(),
            sourceUrl = track.artworkSourceUrl.orEmpty()
        )
    }

    /**
     * Resolves, validates and persists artwork for a downloaded track. Concurrent callers
     * share one request; cancellation of one caller does not cancel the shared work.
     */
    suspend fun ensureDownloadArtwork(track: Track, force: Boolean = false): Artwork? {
        if (!force) {
            localArtworkOrNull(track)?.let { return it }
        }
        if (track.id.isBlank() && track.artworkUrl.isBlank()) return null
        if (!isOnline()) return null

        val key = "${track.id}|${track.artworkUrl}"
        val deferred = inFlight.computeIfAbsent(key) { k ->
            scope.async { fetchAndStore(track) }.also { job ->
                job.invokeOnCompletion { inFlight.remove(k, job) }
            }
        }

        return try {
            deferred.await()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Artwork fetch failed for ${track.id}: ${e.message}")
            null
        }
    }

    /** Fire-and-forget prefetch for a downloaded track. */
    fun prefetch(track: Track) {
        if (!track.isDownloaded || track.id.isBlank()) return
        scope.launch { ensureDownloadArtwork(track) }
    }

    /**
     * Builds MediaSession artwork off the main thread. Downloaded tracks get a local
     * content URI and a 512 px JPEG; streamed tracks get a reliable remote URI (no bitmap
     * in the binder transaction, no large browse payload).
     */
    suspend fun prepareMediaArtwork(track: Track): MediaArtwork? = withContext(Dispatchers.IO) {
        val local = localArtworkOrNull(track)
        if (local != null) {
            val cacheKey = "${local.file.absolutePath}|${local.file.lastModified()}|${local.file.length()}"
            val data = mediaDataCache.get(cacheKey)
                ?: ArtworkDownscaler.toJpegBytes(local.file)?.also {
                    mediaDataCache.put(cacheKey, it)
                }
            return@withContext MediaArtwork(
                uri = local.contentUri,
                data = data,
                width = local.width,
                height = local.height
            )
        }

        val remote = ArtworkUrlResolver.mediaUrl(track.id, track.artworkUrl)
        if (remote.isBlank()) return@withContext null
        MediaArtwork(
            uri = Uri.parse(remote),
            data = null,
            width = 0,
            height = 0
        )
    }

    /**
     * Restores associations for downloads created before this build, or whose artwork was
     * written but whose DB update was interrupted. A local file is preferred even offline;
     * at most [limit] network fetches are attempted per startup.
     */
    suspend fun restoreDownloadedArtwork(limit: Int = 12) {
        val missing = runCatching { trackDao.getDownloadedTracksMissingArtwork() }
            .getOrDefault(emptyList())
        if (missing.isEmpty()) return
        val online = isOnline()
        var restored = 0

        for (entity in missing) {
            if (restored >= limit) break
            val track = entity.toDomain()

            val local = findFile(track.id)
            if (local != null) {
                val info = inspectFile(local)
                if (info != null && ArtworkPolicy.isUsable(info)) {
                    trackDao.updateArtwork(
                        trackId = track.id,
                        path = local.absolutePath,
                        width = info.width,
                        height = info.height,
                        sourceUrl = track.artworkUrl.takeIf { it.isNotBlank() },
                        updatedAt = System.currentTimeMillis()
                    )
                    restored++
                    continue
                }
            }

            if (online && ensureDownloadArtwork(track) != null) {
                restored++
            }
        }
    }

    /**
     * Deletes only files no `tracks.artworkLocalPath` references. A deleted download whose
     * track row still exists (playlist/favourite/history) keeps its artwork, as required.
     */
    suspend fun cleanupOrphaned() = withContext(Dispatchers.IO) {
        val referenced = runCatching { trackDao.getAllArtworkPaths() }
            .getOrDefault(emptyList())
            .mapNotNull { runCatching { File(it).canonicalPath }.getOrNull() }
            .toSet()
        val now = System.currentTimeMillis()

        artworkDir.listFiles()?.forEach { file ->
            if (!file.isFile) return@forEach
            val canonical = runCatching { file.canonicalPath }.getOrNull() ?: return@forEach
            val isTemp = file.name.endsWith(".tmp")
            val age = now - file.lastModified()
            if (isTemp && age > TEMP_MAX_AGE_MS) {
                file.delete()
            } else if (!isTemp && canonical !in referenced && age > ORPHAN_MAX_AGE_MS) {
                file.delete()
            }
        }
    }

    private suspend fun fetchAndStore(track: Track): Artwork? = withContext(Dispatchers.IO) {
        val candidates = ArtworkUrlResolver.candidates(track.id, track.artworkUrl)
        if (candidates.isEmpty()) return@withContext null

        val existing = localArtworkOrNull(track)
        var best = existing
        var bestInfo = existing?.let { artwork ->
            if (artwork.width > 0 && artwork.height > 0) {
                ArtworkInfo(artwork.width, artwork.height)
            } else {
                inspectFile(artwork.file)
            }
        }

        for ((index, url) in candidates.withIndex()) {
            val result = fetch(url) ?: continue
            val info = ArtworkInspector.inspect(result.bytes) ?: continue
            if (!ArtworkPolicy.isUsable(info)) continue

            val isLast = index == candidates.lastIndex
            if (!isLast && !ArtworkPolicy.isAcceptableAsUpgrade(info)) {
                Log.d(TAG, "Skipping low-res artwork candidate $url (${info.width}x${info.height})")
                continue
            }
            if (best != null && !ArtworkPolicy.shouldReplace(bestInfo, info)) continue

            val file = writeAtomically(result.bytes, result.mimeType) ?: continue
            val artwork = Artwork(
                file = file,
                contentUri = contentUriFor(file),
                width = info.width,
                height = info.height,
                byteCount = file.length(),
                sourceUrl = url
            )
            trackDao.updateArtwork(
                trackId = track.id,
                path = file.absolutePath,
                width = info.width,
                height = info.height,
                sourceUrl = url,
                updatedAt = System.currentTimeMillis()
            )
            best = artwork
            bestInfo = info
            break
        }

        // A file found by convention may not be recorded yet. Backfill the association so
        // future reads are a single DB lookup rather than a directory scan.
        val resolved = best
        if (resolved != null && track.artworkLocalPath.isNullOrBlank()) {
            trackDao.updateArtwork(
                trackId = track.id,
                path = resolved.file.absolutePath,
                width = resolved.width,
                height = resolved.height,
                sourceUrl = resolved.sourceUrl.takeIf { it.isNotBlank() },
                updatedAt = System.currentTimeMillis()
            )
        }
        resolved
    }

    private suspend fun fetch(url: String): FetchResult? = suspendCancellableCoroutine { cont ->
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .header("Referer", "https://music.youtube.com/")
            .header(
                "Accept",
                "image/avif,image/webp,image/apng,image/png,image/jpeg,image/*;q=0.8,*/*;q=0.5"
            )
            .build()
        val call = client.newCall(request)
        cont.invokeOnCancellation { call.cancel() }

        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (cont.isActive) cont.resume(null)
            }

            override fun onResponse(call: Call, response: Response) {
                val result = response.use { res ->
                    if (!res.isSuccessful) return@use null
                    val body = res.body ?: return@use null
                    if (body.contentLength() > ArtworkPolicy.MAX_BYTES) return@use null
                    val bytes = body.byteStream().use {
                        it.readAtMost(ArtworkPolicy.MAX_BYTES.toInt())
                    } ?: return@use null
                    if (bytes.isEmpty()) return@use null
                    FetchResult(
                        bytes = bytes,
                        mimeType = res.header("Content-Type")
                            ?.substringBefore(';')
                            ?.trim()
                    )
                }
                if (cont.isActive) cont.resume(result)
            }
        })
    }

    /**
     * Content-addressed storage: the file name is the SHA-256 of the bytes, so two tracks
     * whose covers are byte-identical share one file instead of writing two copies. The
     * Room row still points at this path, so per-track association stays exact; cleanup
     * keeps the file while any row references it.
     */
    private fun writeAtomically(
        bytes: ByteArray,
        mimeType: String?
    ): File? {
        val hash = sha256Hex(bytes)
        val extension = ArtworkMime.extensionFor(ArtworkMime.sniff(bytes) ?: mimeType)
        val finalFile = File(artworkDir, "$hash.$extension")
        if (finalFile.exists() && finalFile.length() == bytes.size.toLong()) {
            return finalFile
        }
        return try {
            val temp = File.createTempFile("art_", ".tmp", artworkDir)
            temp.outputStream().use { it.write(bytes) }
            if (!temp.renameTo(finalFile)) {
                temp.copyTo(finalFile, overwrite = true)
                temp.delete()
            }
            finalFile
        } catch (e: Exception) {
            Log.w(TAG, "Could not persist artwork: ${e.message}")
            null
        }
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256")
            .digest(bytes)
            .joinToString("") { "%02x".format(it.toInt() and 0xFF) }

    private fun findFile(trackId: String): File? {
        if (trackId.isBlank()) return null
        val base = safeBaseName(trackId)
        return artworkDir.listFiles()?.firstOrNull {
            it.isFile && !it.name.endsWith(".tmp") && it.name.startsWith("$base.")
        }
    }

    private fun safeBaseName(trackId: String): String {
        val clean = trackId
            .replace(Regex("[^A-Za-z0-9._-]"), "_")
            .take(64)
            .ifBlank { "art" }
        val hash = MessageDigest.getInstance("SHA-256")
            .digest(trackId.toByteArray())
            .joinToString("") { "%02x".format(it.toInt() and 0xFF) }
            .take(8)
        return "${clean}_$hash"
    }

    private fun inspectFile(file: File): ArtworkInfo? {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, options)
        if (options.outWidth <= 0 || options.outHeight <= 0) return null
        return ArtworkInfo(options.outWidth, options.outHeight)
    }

    private fun contentUriFor(file: File): Uri? = runCatching {
        FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            file
        )
    }.getOrNull()

    fun isOnline(): Boolean = try {
        val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return false
        val network = manager.activeNetwork ?: return false
        val capabilities = manager.getNetworkCapabilities(network) ?: return false
        capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    } catch (e: Exception) {
        false
    }

    private fun InputStream.readAtMost(maxBytes: Int): ByteArray? {
        val out = ByteArrayOutputStream(minOf(maxBytes, 64 * 1024))
        val buffer = ByteArray(16 * 1024)
        var total = 0
        while (true) {
            val read = read(buffer)
            if (read == -1) break
            total += read
            if (total > maxBytes) return null
            out.write(buffer, 0, read)
        }
        return out.toByteArray()
    }

    private data class FetchResult(val bytes: ByteArray, val mimeType: String?)

    private companion object {
        const val TAG = "ArtworkRepository"
        const val USER_AGENT =
            "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"
        const val TEMP_MAX_AGE_MS = 60L * 60L * 1000L
        const val ORPHAN_MAX_AGE_MS = 7L * 24L * 60L * 60L * 1000L

        fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .callTimeout(30, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }
}
