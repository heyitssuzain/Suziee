# Competitor artwork benchmark

This is a feature/behaviour comparison, not a code-copying exercise. Spotify, Poweramp and
Musicolet are closed source; VLC is open source but was not copied. The notes below are from
public documentation, public issue trackers and observable app behaviour.

| Area | Spotify | Poweramp | Musicolet | VLC | Suziee decision |
|---|---|---|---|---|---|
| Artwork source | Spotify CDN image sets (typically 640×640, 300×300, 64×64 from the Web API) | Embedded art, folder images, manual per-album overrides, optional HD art | Embedded art, folder art, manual selection | Embedded art, folder art, network/album-art cache | Genuine YouTube/YouTube Music thumbnails; embedded/folder art only where a local file already exists; no invented covers |
| Resolution policy | Requests the size the surface needs; 640 px is the documented large image | Prioritises the highest-resolution available source when HD art is on | Uses the source image; no upscaling | Uses the source image; caches it | Try 1024/1280 genuine sources; never upscale; 512 fallback; 128 is shown honestly, not labelled HD |
| Background treatment | Dynamic colour from cover, blurred/ambient hero | Blurred/ambient backgrounds, configurable | Mostly solid/list UI | Static/ambient art | One 96×96 pre-blurred variant per track, Palette colour from the same bitmap, no per-frame full-screen blur |
| Offline art | Downloaded albums keep art | Persistent art cache/embedded art | Persistent embedded/folder art | Persistent cache | App-private original file + Room association for downloads; survives restart/cache clear |
| Android Auto | MediaBrowserService browse tree + now playing | Android Auto now playing/browse | Android Auto supported | MediaBrowserService browse tree | Keep MediaSessionService now-playing; local content URI + artworkData; browse tree documented as a follow-up |
| Playlist import | Native Spotify library | Local/streaming libraries | Local library | Local/streaming | YouTube Music direct IDs, preview before commit, Spotify/Apple search with preview |

## Findings that shaped the implementation

1. **The source image is the ceiling.** Spotify's public API exposes 640×640 as the large
   image; Poweramp explicitly prioritises higher-resolution embedded/folder art when HD art
   is enabled. Neither app can make a 120×120 source look sharp. Suziee was requesting
   480×360 `hqdefault` (and sometimes the last, smallest thumbnail), so the first fix is to
   resolve the largest genuine source before touching the UI.
2. **Persistent art is a storage feature, not an image-loader cache.** Image-loader caches
   are evictable by design. Offline-first players keep a durable copy. Suziee's Coil disk
   cache lives in `cacheDir`; downloaded tracks therefore need their own file and DB path.
3. **A blurred background is a precomputed variant.** Rendering a full-screen blur every
   frame is wasteful and is a no-op before Android 12. A small, cached, pre-blurred bitmap
   scaled up is cheaper and visually consistent across API levels.
4. **Car/notification art needs a reliable URI or bytes.** A remote URL that requires network
   access is not enough for a downloaded song. Android's own media metadata guidance says
   bitmap art should be relatively small and that a URI should be used for higher-resolution
   art. Suziee sends a small JPEG `artworkData` plus a local `content://` URI for downloads,
   and a known-good remote URI for streams.
5. **Browsing is a separate contract.** Android Auto's full library browse uses
   `MediaLibraryService` and a browse tree. A `MediaSessionService` is the right contract for
   now-playing/transport, but not for a browseable library. Suziee keeps the correct
   now-playing contract and documents the browse gap rather than advertising unverified
   support.
6. **Playlist order is user-visible.** Importers must preserve the source order and dedupe
   without silently reordering. Suziee's old cross-reference position default of 0 caused
   `addedAt DESC` to become the effective order; the new batch insert assigns explicit
   sequential positions.
