# Suziee artwork architecture map

> Written before implementation. It records the existing data flow, the measured root
> causes of soft/padded artwork, and the files the artwork work touches. It is deliberately
> concrete so the change can be reviewed against the real app rather than a generic design.

## 1. Runtime shape

```
MainActivity / Compose screens
        │
        ├── MusicPlayerManager (single ExoPlayer, Dispatchers.Main)
        │      ├── OnlineStreamResolver ── InnerTube player API
        │      ├── PlaybackCoordinator (one-shot failover)
        │      └── SuzieeMediaService (MediaSessionService, channel "suziee_playback", id 1001)
        │
        ├── MusicRepository (Room + InnerTube search + Lrclib lyrics)
        │      └── SuzieeDatabase "suziee_music.db" v2
        │
        ├── DownloadManager (app-private filesDir/downloads, HLS stitch + progressive)
        │
        └── CoupleSpaceController (WebRTC data channel, shared playlist + playhead)
```

Coil is the only image loader. `SuzieeApplication` implements `ImageLoaderFactory` and
returns `ImageLoaderConfig.create()`: 15% heap memory cache, 150 MB disk cache in
`cacheDir/image_cache`, global crossfade. Room is the only local database. There is no
second image pipeline, no Firebase/Supabase, and no bundled album-art collection.

## 2. Artwork data flow today

1. `InnerTubeApiClient.search()` parses YouTube Music search results.
2. `parseMusicResponsiveListItem()` takes `thumbnails[last]` without sorting by area and
   falls back to `https://i.ytimg.com/vi/<id>/hqdefault.jpg`.
3. `parseGeneralYouTubeSearch()` ignores the response's thumbnail array entirely and always
   uses `hqdefault.jpg`.
4. `Track.artworkUrl` is persisted in `tracks.artworkUrl`; it is a remote URL only.
5. `TrackRowItem`, `MiniPlayerBar`, `HomeScreen` discovery cards and `PlayerScreen` pass
   that URL straight to Coil.
6. `PlayerScreen` uses the same URL twice: once as a full-screen `AsyncImage` with
   `Modifier.blur(64.dp)` and once as the sharp cover.
7. `MusicPlayerManager.startPlayback()` builds `MediaMetadata` with
   `setArtworkUri(Uri.parse(track.artworkUrl))`.
8. `DownloadManager` saves the audio file but never downloads, validates or stores artwork.

## 3. Measured root causes

| Symptom | Cause | Evidence |
|---|---|---|
| Soft cover on most songs | `hqdefault.jpg` is 480×360 (4:3 with black bars); a square crop leaves only 360×360 of real content. | `InnerTubeApiClient.kt` lines 238 and 287. |
| Sometimes 120×90 artwork | Parser uses the last thumbnail in the array, not the largest. | `parseMusicResponsiveListItem()`. |
| YouTube Music square art not used at full size | `lh3.googleusercontent.com/...=w###-h###` URLs are used exactly as returned, often `w120-h120`. | Same parser; no size normalisation. |
| Background is sharp/pixelated below Android 12 | `Modifier.blur()` is a no-op before API 31. | `PlayerScreen.kt` `.blur(64.dp)`. |
| Background blur costs GPU every frame on Android 12+ | Full-screen RenderEffect on the decoded image, re-applied each frame; no cached blurred variant. | `PlayerScreen.kt` lines 192–202. |
| Downloaded songs lose art offline | Only the remote URL is stored; Coil disk cache lives in `cacheDir` and can be evicted or cleared. | `DownloadManager`, `TrackEntity`. |
| Android Auto / notification may miss art | MediaSession receives a remote HTTP URI only; no local content URI and no `artworkData`. | `MusicPlayerManager.kt` line 690. |
| Corrupt/HTML/placeholder images can be cached | No magic-byte, dimension or pixel-count validation anywhere. | Coil defaults only. |
| Wrong art after a fast track change | Background and foreground are independent requests; no single validated artwork state keyed by track. | `PlayerScreen.kt`. |
| Imported playlists can be out of order | `PlaylistTrackCrossRef.position` defaults to 0 for every insert; the query falls back to `addedAt DESC`. | `MusicRepository.addTrackToPlaylist()`, `Daos.kt`. |

## 4. What the change introduces

- `data/artwork/ArtworkUrlResolver` — pure, testable URL normalisation:
  - YouTube thumbnails: `maxresdefault` → `sddefault` → `hqdefault` → `mqdefault`.
  - Google user content: try `=s0` (original) first, then the returned URL; never invent a
    larger `w####` size that may upscale.
  - `chooseLargest()` picks the biggest thumbnail by area, not array position.
  - A separate `mediaUrl()` gives MediaSession a reliable URL (known-good square/`sddefault`)
    while the UI tries the highest genuine resolution.
- `data/artwork/ArtworkPolicy` + `ArtworkMime` — pure policy and magic-byte detection:
  usable bounds, max pixels/bytes, high-res threshold, placeholder rejection.
- `data/artwork/ArtworkInspector` — `BitmapFactory` bounds decode for real dimensions.
- `data/artwork/ArtworkRepository` — one owner for resolution, validation, dedup, download,
  persistent storage, DB association, prefetch, cancellation, offline lookup and cleanup.
  - App-private `filesDir/artwork/<sanitized-track-id>.<ext>`.
  - Original bytes are stored without JPEG recompression.
  - `tracks.artworkLocalPath/artworkWidth/artworkHeight/artworkSourceUrl/artworkUpdatedAt`
    are written in the same operation.
  - FileProvider exposes only `files/artwork/` for a stable `content://` MediaSession URI.
  - Cleanup deletes only files no track row references (and stale temp files).
- `ui/artwork/TrackArtwork` — reusable Coil wrapper for every list/card/row:
  local file first, then ordered URL candidates with `onError` fallback, explicit size,
  themed placeholder.
- `ui/player/NowPlayingArtwork` — one high-resolution decode per track, a 96×96 centre-cropped
  box-blurred variant generated once off the main thread, a Palette dominant colour from the
  same bitmap, and a keyed state that clears immediately on track change.
- `MusicPlayerManager` — `artworkData` (512 px JPEG, ≤ ~80 KB) plus `content://` URI for
  downloaded tracks; reliable remote URI for streams; prefetch uses the resolver.
- `DownloadManager` — persists artwork after a successful audio download, restores it at
  startup, and never deletes art that is still referenced.
- `InnerTubeApiClient` — largest-thumbnail selection, real fallback URLs, plus YouTube Music
  playlist browse with continuation.
- `PlaylistImporter` — preview/commit API, YouTube Music direct video IDs (no lossy search
  matching), bounded concurrency for Spotify/Apple search, order-preserving batch insert.
- `ImportPlaylistDialog` — matched/unmatched preview and confirmation before writing.

## 5. Database migration

`version = 3`, `MIGRATION_2_3` only adds nullable/defaulted columns to `tracks`:

```sql
ALTER TABLE tracks ADD COLUMN artworkLocalPath TEXT
ALTER TABLE tracks ADD COLUMN artworkWidth INTEGER NOT NULL DEFAULT 0
ALTER TABLE tracks ADD COLUMN artworkHeight INTEGER NOT NULL DEFAULT 0
ALTER TABLE tracks ADD COLUMN artworkSourceUrl TEXT
ALTER TABLE tracks ADD COLUMN artworkUpdatedAt INTEGER NOT NULL DEFAULT 0
```

No table is dropped, no row is rewritten, and there is still no destructive fallback.
`TrackMetadataMerge` preserves these fields when a search result refreshes metadata.

## 6. Android Auto / MediaSession decision

The app keeps `MediaSessionService`. It already provides the correct now-playing surface:
metadata, transport controls, Bluetooth/headset controls, lock screen, notification and
Android Auto's now-playing card. A browsable library would require `MediaLibraryService`
and a browse tree; that is not implemented today and is not added in this pass because the
app's queue is custom and a half-tested browse tree is riskier than the current correct
now-playing integration. Artwork delivery is made reliable for the surfaces that do exist:
downloaded tracks get a local `content://` URI and `artworkData`; streams get a known-good
remote URI. Full car browse remains a physical-device follow-up.

## 7. Files expected to change

New:
- `app/src/main/java/com/example/data/artwork/ArtworkUrlResolver.kt`
- `app/src/main/java/com/example/data/artwork/ArtworkPolicy.kt`
- `app/src/main/java/com/example/data/artwork/ArtworkInspector.kt`
- `app/src/main/java/com/example/data/artwork/ArtworkRepository.kt`
- `app/src/main/java/com/example/data/artwork/ArtworkDownscaler.kt`
- `app/src/main/java/com/example/ui/artwork/TrackArtwork.kt`
- `app/src/main/java/com/example/ui/artwork/NowPlayingArtwork.kt`
- `app/src/main/java/com/example/data/remote/innertube/YouTubePlaylistParser.kt`
- `app/src/main/java/com/example/data/importer/YouTubePlaylistUrl.kt`
- tests under `app/src/test/java/com/example/data/artwork/` and importer tests

Modified:
- `app/build.gradle.kts` (no new runtime dependency expected)
- `SuzieeApplication.kt`
- `data/local/entities/Entities.kt`
- `data/local/SuzieeDatabase.kt`
- `data/local/dao/Daos.kt`
- `data/local/TrackMetadataMerge.kt`
- `data/repository/MusicRepository.kt`
- `data/remote/innertube/InnerTubeApiClient.kt`
- `data/importer/PlaylistImporter.kt`
- `ui/importing/ImportPlaylistDialog.kt`
- `downloads/DownloadManager.kt`
- `playback/MusicPlayerManager.kt`
- `ui/ImageLoaderConfig.kt`
- `ui/player/PlayerScreen.kt`
- `ui/components/TrackRowItem.kt`
- `ui/components/MiniPlayerBar.kt`
- `ui/home/HomeScreen.kt`
- `ui/home/AnimeTrendingShowcase.kt`
- `ui/couple/CoupleNowPlayingScreen.kt`
- `ui/couple/CouplePlaylistScreen.kt`
- `res/xml/file_paths.xml`
- `docs/` reports

## 8. Non-goals / preserved behaviour

- No new runtime dependency, no second image loader, no bundled cover assets.
- No change to signing, CI release-key logic or `debug.keystore`.
- No destructive Room fallback.
- Couple Space's `SharedTrack` protocol is untouched; its remote artwork is only displayed
  through the same resolver/fallback helper.
- Playback, downloads, queue, lyrics, voice commands, search, themes and notifications keep
  their existing entry points.
