package com.example.data.remote.innertube

import android.util.Log
import com.example.data.artwork.ArtworkThumbnail
import com.example.data.artwork.ArtworkUrlResolver
import com.example.domain.model.Track
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * YouTube Music search / suggestion client.
 *
 * IMPORTANT: this client only performs *search*. Stream extraction lives in
 * `com.example.data.remote.innertube.YouTubeAudioResolver`: the anonymous web player no
 * longer exposes direct URLs (SABR-only), but the ANDROID/IOS player endpoints called with
 * the `params=2AMB` testsuite flag still return ordinary signed `googlevideo.com` URLs.
 */
class InnerTubeApiClient {

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    suspend fun search(query: String): Result<List<Track>> = withContext(Dispatchers.IO) {
        if (query.isBlank()) return@withContext Result.success(emptyList())

        try {
            val url = "https://music.youtube.com/youtubei/v1/search?prettyPrint=false"
            val requestBodyJson = JSONObject().apply {
                put("context", JSONObject().apply {
                    put("client", JSONObject().apply {
                        put("clientName", "WEB_REMIX")
                        put("clientVersion", "1.20241113.01.00")
                        put("hl", "en")
                        put("gl", "US")
                    })
                })
                put("query", query)
                // Filter for songs/videos
                put("params", "Eg-KAQwIARAAGAAgACgAMABqChAEEAMQCRAFEAo=")
            }

            val request = Request.Builder()
                .url(url)
                .post(requestBodyJson.toString().toRequestBody(jsonMediaType))
                .addHeader("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36")
                .addHeader("Referer", "https://music.youtube.com/")
                .build()

            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    return@withContext searchFallbackYouTube(query)
                }

                val bodyString = response.body?.string() ?: return@withContext Result.success(emptyList())
                // Rank so the requested original recording is offered first, not a
                // remix/slowed+reverb upload that merely scored well in relevance order.
                val tracks = SearchRanking.rank(query, parseSearchResponse(bodyString))
                if (tracks.isNotEmpty()) {
                    Result.success(tracks)
                } else {
                    searchFallbackYouTube(query)
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Primary InnerTube search failed, trying fallback: ${e.message}")
            searchFallbackYouTube(query)
        }
    }

    private suspend fun searchFallbackYouTube(query: String): Result<List<Track>> = withContext(Dispatchers.IO) {
        try {
            val url = "https://www.youtube.com/youtubei/v1/search?prettyPrint=false"
            val requestBodyJson = JSONObject().apply {
                put("context", JSONObject().apply {
                    put("client", JSONObject().apply {
                        put("clientName", "WEB")
                        put("clientVersion", "2.20241113.00.00")
                        put("hl", "en")
                        put("gl", "US")
                    })
                })
                put("query", "$query music audio")
            }

            val request = Request.Builder()
                .url(url)
                .post(requestBodyJson.toString().toRequestBody(jsonMediaType))
                .addHeader("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36")
                .build()

            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    return@withContext Result.failure(Exception("Search failed with HTTP ${response.code}"))
                }
                val bodyString = response.body?.string() ?: return@withContext Result.success(emptyList())
                // Rank with the user's original query text (this endpoint searched
                // "$query music audio"), so covers/remixes don't outrank the original.
                val tracks = SearchRanking.rank(query, parseGeneralYouTubeSearch(bodyString))
                Result.success(tracks)
            }
        } catch (e: Exception) {
            Log.e(TAG, "All search attempts failed: ${e.message}", e)
            Result.failure(e)
        }
    }

    suspend fun getSuggestions(query: String): List<String> = withContext(Dispatchers.IO) {
        if (query.isBlank()) return@withContext emptyList()
        try {
            val encoded = java.net.URLEncoder.encode(query, "UTF-8")
            val url = "https://suggestqueries-clients6.youtube.com/complete/search?client=youtube&ds=yt&q=$encoded"
            val request = Request.Builder().url(url).build()
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@withContext emptyList()
                val body = response.body?.string() ?: return@withContext emptyList()
                // Format: window.google.ac.h(["query",[["sug1",...],["sug2",...]]])
                val startIndex = body.indexOf("[[")
                val endIndex = body.lastIndexOf("]]")
                if (startIndex != -1 && endIndex != -1) {
                    val arrayJson = JSONArray(body.substring(startIndex, endIndex + 2))
                    val list = mutableListOf<String>()
                    for (i in 0 until minOf(arrayJson.length(), 8)) {
                        val item = arrayJson.optJSONArray(i)
                        val suggestion = item?.optString(0)
                        if (!suggestion.isNullOrBlank()) {
                            list.add(suggestion)
                        }
                    }
                    return@withContext list
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Suggestions error: ${e.message}")
        }
        emptyList()
    }

    private fun parseSearchResponse(jsonString: String): List<Track> {
        val tracks = mutableListOf<Track>()
        try {
            val root = JSONObject(jsonString)
            val contents = root.optJSONObject("contents")
                ?.optJSONObject("tabbedSearchResultsRenderer")
                ?.optJSONArray("tabs")
                ?.optJSONObject(0)
                ?.optJSONObject("tabRenderer")
                ?.optJSONObject("content")
                ?.optJSONObject("sectionListRenderer")
                ?.optJSONArray("contents") ?: return emptyList()

            for (i in 0 until contents.length()) {
                val section = contents.optJSONObject(i) ?: continue
                val shelf = section.optJSONObject("musicShelfRenderer")
                    ?: section.optJSONObject("musicCardShelfRenderer") ?: continue

                val items = shelf.optJSONArray("contents") ?: continue
                for (j in 0 until items.length()) {
                    val item = items.optJSONObject(j) ?: continue
                    val listItem = item.optJSONObject("musicResponsiveListItemRenderer") ?: continue

                    val track = parseMusicResponsiveListItem(listItem)
                    if (track != null && tracks.none { it.id == track.id }) {
                        tracks.add(track)
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error parsing search response: ${e.message}")
        }
        return tracks
    }

    private fun parseMusicResponsiveListItem(item: JSONObject): Track? {
        try {
            val flexColumns = item.optJSONArray("flexColumns") ?: return null
            if (flexColumns.length() == 0) return null

            // Title
            val titleCol = flexColumns.optJSONObject(0)
                ?.optJSONObject("musicResponsiveListItemFlexColumnRenderer")
                ?.optJSONObject("text")
                ?.optJSONArray("runs") ?: return null

            val title = titleCol.optJSONObject(0)?.optString("text") ?: return null

            // Video ID
            val navEndpoint = titleCol.optJSONObject(0)?.optJSONObject("navigationEndpoint")
            var videoId = navEndpoint?.optJSONObject("watchEndpoint")?.optString("videoId")
            if (videoId.isNullOrBlank()) {
                videoId = item.optJSONObject("playlistItemData")?.optString("videoId")
            }
            if (videoId.isNullOrBlank()) return null

            // Artist and Duration
            var artist = "Unknown Artist"
            var durationSeconds = 0L

            if (flexColumns.length() > 1) {
                val subCol = flexColumns.optJSONObject(1)
                    ?.optJSONObject("musicResponsiveListItemFlexColumnRenderer")
                    ?.optJSONObject("text")
                    ?.optJSONArray("runs")

                if (subCol != null && subCol.length() > 0) {
                    val artistCandidate = subCol.optJSONObject(0)?.optString("text")
                    if (!artistCandidate.isNullOrBlank()) {
                        artist = artistCandidate
                    }

                    // Check last run for duration (e.g., "3:45")
                    val lastRun = subCol.optJSONObject(subCol.length() - 1)?.optString("text") ?: ""
                    durationSeconds = parseDurationToSeconds(lastRun)
                }
            }

            // Thumbnail: choose the largest advertised image, then normalise it. The old
            // parser used the last array entry, which is not guaranteed to be the biggest.
            val thumbnails = item.optJSONObject("thumbnail")
                ?.optJSONObject("musicThumbnailRenderer")
                ?.optJSONObject("thumbnail")
                ?.optJSONArray("thumbnails")
            val chosen = ArtworkUrlResolver.chooseLargest(parseThumbnails(thumbnails))
            val artworkUrl = ArtworkUrlResolver.bestUrl(videoId, chosen)

            return Track(
                id = videoId,
                title = title,
                artist = artist,
                durationSeconds = durationSeconds,
                artworkUrl = artworkUrl
            )
        } catch (e: Exception) {
            return null
        }
    }

    private fun parseGeneralYouTubeSearch(jsonString: String): List<Track> {
        val tracks = mutableListOf<Track>()
        try {
            val root = JSONObject(jsonString)
            val primaryContents = root.optJSONObject("contents")
                ?.optJSONObject("twoColumnSearchResultsRenderer")
                ?.optJSONObject("primaryContents")
                ?.optJSONObject("sectionListRenderer")
                ?.optJSONArray("contents") ?: return emptyList()

            for (i in 0 until primaryContents.length()) {
                val section = primaryContents.optJSONObject(i) ?: continue
                val itemSection = section.optJSONObject("itemSectionRenderer") ?: continue
                val contents = itemSection.optJSONArray("contents") ?: continue

                for (j in 0 until contents.length()) {
                    val item = contents.optJSONObject(j) ?: continue
                    val videoRenderer = item.optJSONObject("videoRenderer") ?: continue

                    val videoId = videoRenderer.optString("videoId")
                    if (videoId.isBlank()) continue

                    val titleObj = videoRenderer.optJSONObject("title")
                    val title = titleObj?.optJSONArray("runs")?.optJSONObject(0)?.optString("text")
                        ?: titleObj?.optString("simpleText") ?: continue

                    val ownerObj = videoRenderer.optJSONObject("ownerText")
                        ?: videoRenderer.optJSONObject("shortBylineText")
                    val artist = ownerObj?.optJSONArray("runs")?.optJSONObject(0)?.optString("text")
                        ?: "YouTube Music"

                    val lengthText = videoRenderer.optJSONObject("lengthText")?.optString("simpleText") ?: ""
                    val durationSeconds = parseDurationToSeconds(lengthText)

                    val thumbnailArray = videoRenderer.optJSONObject("thumbnail")
                        ?.optJSONArray("thumbnails")
                    val chosen = ArtworkUrlResolver.chooseLargest(parseThumbnails(thumbnailArray))
                    val artworkUrl = ArtworkUrlResolver.bestUrl(videoId, chosen)

                    val track = Track(
                        id = videoId,
                        title = title,
                        artist = artist,
                        durationSeconds = durationSeconds,
                        artworkUrl = artworkUrl
                    )

                    if (tracks.none { it.id == track.id }) {
                        tracks.add(track)
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error in general YouTube search parse: ${e.message}")
        }
        return tracks
    }

    /**
     * Fetches a YouTube Music playlist by browseId (VL<playlistId>).
     * Returns video IDs in order, with title, artist, duration, and best artwork.
     *
     * Uses the same key-less WEB_REMIX browse endpoint as [search]. Continuation pages
     * are followed until the response stops returning a token, with a hard cap so a
     * malformed server response cannot loop forever.
     */
    suspend fun browsePlaylist(playlistId: String): Result<List<Track>> = withContext(Dispatchers.IO) {
        val cleanId = playlistId.trim()
        if (cleanId.isBlank()) return@withContext Result.failure(Exception("Empty playlist id"))
        val browseId = if (cleanId.startsWith("VL")) cleanId else "VL$cleanId"

        try {
            val allTracks = mutableListOf<Track>()
            var cursor: String? = null
            var page = 0

            while (page < MAX_PLAYLIST_PAGES) {
                val requestBodyJson = JSONObject().apply {
                    put("context", JSONObject().apply {
                        put("client", JSONObject().apply {
                            put("clientName", "WEB_REMIX")
                            put("clientVersion", "1.20241113.01.00")
                            put("hl", "en")
                            put("gl", "US")
                        })
                    })
                    put("browseId", browseId)
                    cursor?.let { put("continuation", it) }
                }

                val request = Request.Builder()
                    .url("https://music.youtube.com/youtubei/v1/browse?prettyPrint=false")
                    .post(requestBodyJson.toString().toRequestBody(jsonMediaType))
                    .addHeader("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36")
                    .addHeader("Referer", "https://music.youtube.com/")
                    .build()

                val next = client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        return@withContext Result.failure(
                            Exception("Playlist browse failed: HTTP ${response.code}")
                        )
                    }
                    val json = response.body?.string()
                        ?: return@withContext Result.failure(Exception("Empty playlist response"))
                    val parsed = parsePlaylistBrowseResponse(JSONObject(json))
                    allTracks.addAll(parsed.first)
                    parsed.second
                }

                page++
                if (next.isNullOrBlank()) break
                cursor = next
            }

            if (allTracks.isEmpty()) {
                Result.failure(Exception("This playlist has no playable songs"))
            } else {
                Result.success(allTracks)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Playlist browse failed: ${e.message}", e)
            Result.failure(e)
        }
    }

    /**
     * Parses both the first browse response and continuation responses.
     *
     * Initial:     contents.*BrowseResultsRenderer.tabs[].tabRenderer.content
     *              .sectionListRenderer.contents[].musicPlaylistShelfRenderer
     * Continuation: continuationContents.musicPlaylistShelfContinuation
     *
     * The shelf may also be `musicShelfRenderer` on older responses, and the browse
     * results renderer may be `twoColumnBrowseResultsRenderer` or
     * `singleColumnBrowseResultsRenderer`.
     */
    private fun parsePlaylistBrowseResponse(root: JSONObject): Pair<List<Track>, String?> {
        val tracks = mutableListOf<Track>()
        var nextCursor: String? = null

        try {
            // ---- Continuation response ----
            val continuation = root.optJSONObject("continuationContents")
                ?.optJSONObject("musicPlaylistShelfContinuation")
                ?: root.optJSONObject("continuationContents")
                    ?.optJSONObject("musicShelfContinuation")

            if (continuation != null) {
                collectShelfTracks(continuation, tracks)
                nextCursor = findContinuationToken(continuation)
                return tracks to nextCursor
            }

            // ---- Initial browse response ----
            val contents = root.optJSONObject("contents") ?: return tracks to null
            val browseResults = contents.optJSONObject("twoColumnBrowseResultsRenderer")
                ?: contents.optJSONObject("singleColumnBrowseResultsRenderer")
                ?: return tracks to null
            val tabs = browseResults.optJSONArray("tabs") ?: return tracks to null

            for (i in 0 until tabs.length()) {
                val tabRenderer = tabs.optJSONObject(i)?.optJSONObject("tabRenderer") ?: continue
                val sectionList = tabRenderer.optJSONObject("content")
                    ?.optJSONObject("sectionListRenderer") ?: continue
                val sections = sectionList.optJSONArray("contents") ?: continue

                for (j in 0 until sections.length()) {
                    val section = sections.optJSONObject(j) ?: continue
                    val shelf = section.optJSONObject("musicPlaylistShelfRenderer")
                        ?: section.optJSONObject("musicShelfRenderer") ?: continue
                    collectShelfTracks(shelf, tracks)
                    if (nextCursor == null) {
                        nextCursor = findContinuationToken(shelf)
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error parsing playlist browse: ${e.message}")
        }
        return tracks to nextCursor
    }

    private fun collectShelfTracks(shelf: JSONObject, out: MutableList<Track>) {
        val contents = shelf.optJSONArray("contents") ?: return
        for (k in 0 until contents.length()) {
            val listItem = contents.optJSONObject(k)
                ?.optJSONObject("musicResponsiveListItemRenderer") ?: continue
            parseMusicResponsiveListItem(listItem)?.let { track ->
                // Playlist responses can repeat a video when it appears in multiple
                // shelves; keep the first occurrence to preserve order.
                if (out.none { it.id == track.id }) out.add(track)
            }
        }
    }

    private fun findContinuationToken(shelf: JSONObject): String? {
        val continuations = shelf.optJSONArray("continuations") ?: return null
        for (i in 0 until continuations.length()) {
            val data = continuations.optJSONObject(i)
                ?.optJSONObject("nextContinuationData") ?: continue
            val token = data.optString("continuation")
            if (token.isNotBlank()) return token
        }
        return null
    }

    private fun parseThumbnails(array: JSONArray?): List<ArtworkThumbnail> {
        if (array == null || array.length() == 0) return emptyList()
        val thumbnails = mutableListOf<ArtworkThumbnail>()
        for (i in 0 until array.length()) {
            val item = array.optJSONObject(i) ?: continue
            val url = item.optString("url")
            if (url.isBlank()) continue
            thumbnails.add(
                ArtworkThumbnail(
                    url = url,
                    width = item.optInt("width", 0),
                    height = item.optInt("height", 0)
                )
            )
        }
        return thumbnails
    }

    private fun parseDurationToSeconds(text: String): Long {
        if (text.isBlank() || !text.contains(":")) return 0L
        val parts = text.trim().split(":")
        return try {
            if (parts.size == 2) {
                parts[0].toLong() * 60 + parts[1].toLong()
            } else if (parts.size == 3) {
                parts[0].toLong() * 3600 + parts[1].toLong() * 60 + parts[2].toLong()
            } else {
                0L
            }
        } catch (e: Exception) {
            0L
        }
    }

    companion object {
        private const val TAG = "InnerTubeApiClient"

        /** Hard cap on playlist pages: 20 pages is roughly 2,000 videos. */
        private const val MAX_PLAYLIST_PAGES = 20

        /** Shared browser-like UA used for direct media (googlevideo) requests. */
        const val MEDIA_USER_AGENT =
            "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"
    }
}
