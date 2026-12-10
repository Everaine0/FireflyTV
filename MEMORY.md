# MEMORY

## State

- Completed full architecture overhaul & code-review fixes (SMB dual connection, `IjkPlaybackEngine` single-thread Actor + `PlaybackErrorPolicy`, `MainActivity` split into `MediaRepository` + `ScreenHost` + `PlaybackController` + thin `MainActivity`, TTS & subtitles removed, monotonic clocks, `LibraryCache` FF2 in `filesDir/library_cache.txt`, UI zero-alloc drawing & layout fixes, docs consolidated/sanitized).
- Unverified on real Changhong 43Q3T TV / real NAS: runtime playback, Surface re-attach after Diag→Config maintenance re-entry, LIVE boot mute/unmute, volume passthrough, `CATEGORY_HOME` launcher behavior, multi-season playback, and instrumentation tests (compiled only).
- Release/version bump (`1.2.1` / `versionCode 10`) not yet cut — wait for user confirmation before tagging or publishing APK.

## Notes & gotchas

- **Hardware invariants (never regress)**:
  - Keep `SurfaceView` defaults (no `TextureView`, no `setFormat`, no `setFixedSize`).
  - Keep `SmbConfig` **without** `withSoTimeout` (smbj treats read timeout as fatal transport error and closes the whole connection).
  - Keep `IjkPlaybackEngine` options: `mediacodec-all-videos/avc/hevc/mpeg2`, `opensles=0`, `max-fps=61/31`, `overlay-format=_ES2`, `dns_cache_timeout=0`, `dns_cache_clear=1`, `subtitle=0`, RTSP `rtsp_transport=tcp` + `stimeout` (never `timeout`), VOD `probesize >= 16MB`.
  - Keep `SmbMediaDataSource.readAt(len == 0) -> 0` (ijkplayer implements `avio_seek` as zero-length read).
- **SMB connections**: max 2 (`SmbStore` for metadata/scan/config-test; `SmbRandomAccessSource` owns its own `SmbClient` sharing the single `SMBClient` instance). `SmbStore` only drops connection on `isSessionGone`.
- **Clock discipline**: all runtime durations/timeouts/debounces use `SystemClock.elapsedRealtime()` (Android 5.1 TVs jump wall clock via NTP after boot); `System.currentTimeMillis()` is only for persisted timestamps (`WatchHistory`, weather cache) and displayed clock.
- **Storage split**: `LibraryCache` (`FF2`, episodes keyed by `lib + show`) lives in `filesDir/library_cache.txt` so 5s `WatchHistory` writes in `firefly.xml` do not rewrite the full NAS catalog.
- **Testing**: `scripts/win-build.sh` prints `robocopy-src rc=1` on normal copy (exit code still 0 if Gradle succeeds).

## Run & config

- Build & verify from WSL (requires `app/libs/ijkplayer-full-0.8.8.aar`):
  `ANDROID_HOME='D:\AndroidSDK' WIN_ROOT='E:\firefly-build' scripts/win-build.sh testDebugUnitTest assembleDebug assembleDebugAndroidTest assembleRelease`
- Hidden TV entry: double-click Settings/Info (`INFO`/`MENU`/`176`) → Diagnostics; double-click again while Diag is open → maintenance ConfigServer (preserves `WatchHistory`; double-click again cancels).
