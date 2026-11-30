package com.example.ui

import android.content.Context
import coil.ImageLoader
import coil.disk.DiskCache
import coil.memory.MemoryCache
import okhttp3.OkHttpClient
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Tuned Coil loader for Suziee artwork.
 *
 * - Memory cache: 15% of the process heap (artwork is what fills it).
 * - Disk cache: 32 MB. This is a *temporary* streaming/discovery cache, not a library.
 *   It holds the thumbnails that make scrolling feel instant, then LRU-evicts them. The
 *   durable original for a downloaded track lives in `filesDir/artwork` (see
 *   `ArtworkRepository`) and is never stored here, so clearing this cache can never
 *   remove a download's cover.
 * - Crossfade: short, so track changes feel instant without flashing.
 * - One shared client with the headers YouTube's image CDN expects.
 */
object ImageLoaderConfig {

    private const val DISK_CACHE_BYTES = 32L * 1024 * 1024

    private val imageClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .followRedirects(true)
            .addInterceptor { chain ->
                val request = chain.request().newBuilder()
                    .header(
                        "User-Agent",
                        "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 " +
                            "(KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"
                    )
                    .header("Referer", "https://music.youtube.com/")
                    .header(
                        "Accept",
                        "image/avif,image/webp,image/apng,image/png,image/jpeg," +
                            "image/*;q=0.8,*/*;q=0.5"
                    )
                    .build()
                chain.proceed(request)
            }
            .build()
    }

    fun create(context: Context): ImageLoader {
        val memoryBytes = (Runtime.getRuntime().maxMemory() * 0.15).toInt()
        return ImageLoader.Builder(context)
            .okHttpClient(imageClient)
            .memoryCache {
                MemoryCache.Builder(context)
                    .maxSizeBytes(memoryBytes)
                    .build()
            }
            .diskCache {
                DiskCache.Builder()
                    .directory(File(context.cacheDir, "image_cache"))
                    .maxSizeBytes(DISK_CACHE_BYTES)
                    .build()
            }
            .crossfade(220)
            .build()
    }
}
