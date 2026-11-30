package com.example

import android.app.Application
import android.content.Context
import android.util.Log
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.imageLoader
import com.example.couple.CoupleSpaceController
import com.example.data.artwork.ArtworkRepository
import com.example.data.local.SuzieeDatabase
import com.example.data.preferences.SuzieePreferences
import com.example.downloads.DownloadManager
import com.example.playback.MusicPlayerManager
import com.example.ui.ImageLoaderConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class SuzieeApplication : Application(), ImageLoaderFactory {

    lateinit var database: SuzieeDatabase
        private set

    lateinit var preferences: SuzieePreferences
        private set

    lateinit var playerManager: MusicPlayerManager
        private set

    /**
     * Durable artwork owner. Display loading still uses Coil; this repository validates
     * originals, stores covers for downloaded tracks, and feeds MediaSession/Android Auto.
     */
    lateinit var artworkRepository: ArtworkRepository
        private set

    /**
     * Shared download manager. One instance for the whole app so the downloads table and
     * the in-flight job map stay consistent no matter which screen starts a download -
     * and so every track row can observe live progress from the same source.
     */
    val downloadManager: DownloadManager by lazy {
        DownloadManager(
            context = this,
            database = database,
            repository = playerManager.repository,
            streamResolver = playerManager.streamResolver,
            preferences = preferences,
            artworkRepository = artworkRepository
        )
    }

    /**
     * The Couple Space orchestrator. It is process-scoped, owns no Activity, and only opens
     * a peer connection while the Couple UI asks it to. Creating it is cheap: it observes a
     * few Room flows and a DataStore preference, so people who never pair pay no network cost.
     */
    val coupleSpace: CoupleSpaceController by lazy {
        CoupleSpaceController(
            context = this,
            database = database,
            playerManager = playerManager,
            preferences = preferences
        )
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        database = SuzieeDatabase.getInstance(this)
        preferences = SuzieePreferences(this)
        artworkRepository = ArtworkRepository(this, database.trackDao())
        playerManager = MusicPlayerManager(
            context = this,
            database = database,
            preferences = preferences,
            artworkRepository = artworkRepository
        )
        // Fetch the YouTube visitor session in the background now, so the first song is
        // one player-API POST away instead of two network round trips. Safe if it fails:
        // the resolver fetches a session lazily on the first play.
        playerManager.streamResolver.warmUp()
        // Restore the persisted pairing and start observing chat/queue/playback. This does
        // not connect to anything; it only makes the Couple tab immediately consistent after
        // process death or a reboot.
        coupleSpace.start()

        // Repair artwork associations for downloads created by older builds, then remove
        // only files no track row references. Both steps are IO-backed and never block the
        // first frame.
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            migrateImageCacheOnce()
            artworkRepository.restoreDownloadedArtwork()
            artworkRepository.cleanupOrphaned()
        }
    }

    /**
     * One-time cleanup after the temporary image cache was reduced from 150 MB to 32 MB.
     * Older installs can already hold a much larger Coil cache; LRU would only shrink it
     * as new images arrive. Clearing it once is safe because it is purely temporary
     * streaming/discovery artwork - downloaded covers live in `filesDir/artwork`.
     */
    private fun migrateImageCacheOnce() {
        val prefs = getSharedPreferences(IMAGE_CACHE_PREFS, Context.MODE_PRIVATE)
        if (prefs.getInt(IMAGE_CACHE_VERSION_KEY, 0) >= IMAGE_CACHE_POLICY_VERSION) return
        runCatching {
            imageLoader.diskCache?.clear()
            imageLoader.memoryCache?.clear()
        }.onSuccess {
            prefs.edit().putInt(IMAGE_CACHE_VERSION_KEY, IMAGE_CACHE_POLICY_VERSION).apply()
            Log.i(TAG, "Temporary image cache cleared for storage policy v$IMAGE_CACHE_POLICY_VERSION")
        }.onFailure {
            Log.w(TAG, "Could not clear legacy image cache: ${it.message}")
        }
    }

    /** Coil uses this loader for every AsyncImage in the app. */
    override fun newImageLoader(): ImageLoader = ImageLoaderConfig.create(this)

    companion object {
        private const val TAG = "SuzieeApplication"
        private const val IMAGE_CACHE_PREFS = "image_cache_policy"
        private const val IMAGE_CACHE_VERSION_KEY = "version"
        private const val IMAGE_CACHE_POLICY_VERSION = 2

        lateinit var instance: SuzieeApplication
            private set
    }
}
