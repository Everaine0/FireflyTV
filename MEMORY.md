# MEMORY

## State

- Released `v2.0.0` (`versionCode = 13` / `versionName = "2.0.0"`) after Changhong TV verification of `2.0.0-rc2`: `firefly-apk/firefly-tv-2.0.0.apk` (`24,778,976 B`, SHA-256 `2e9a123731bfd16a6f6a19e29f6e11fc83fbd8e4399c6a2d3a4bf50d133436ba`, 31 suites / 338 unit tests green).
- Rollback: `adb install -d firefly-apk/firefly-tv-1.2.1.apk` (or uninstall & install `FireflyTV-v1.2.1.apk`, which clears prefs/history).
- Remaining unverified: instrumentation tests on real NAS (compiled only).

## Notes & gotchas

- **Hardware invariants (never regress)**:
  - Keep `SurfaceView` defaults (no `TextureView`, no `setFormat`, no `setFixedSize`).
  - Keep `SmbConfig` **without** `withSoTimeout` (smbj treats read timeout as fatal transport error and closes the whole connection).
  - Keep `IjkPlaybackEngine` options: `mediacodec-all-videos/avc/hevc/mpeg2`, `opensles=0`, `max-fps=61/31`, `overlay-format=_ES2`, `dns_cache_timeout=0`, `dns_cache_clear=1`, `subtitle=0`, RTSP `rtsp_transport=tcp` + `stimeout` (never `timeout`), VOD `probesize >= 16MB`.
  - Keep `SmbMediaDataSource.readAt(len == 0) -> 0` (ijkplayer implements `avio_seek` as zero-length read).
- **API 22 / Android 5.1 traps**:
  - `SmbStore.byType()` must use `parameterTypes.isEmpty()`, never `parameterCount` (`Executable.getParameterCount()` is API 26+ and not desugared; silently swallowed by `runCatching` on API 22).
- **UI rebuild trap**:
  - Overlay views with field child Views inside local containers (`BootScreen`, `ConfigScreen`, `ShowEndScreen`, `HudView`, `FaultScreen`) must call `detachFromParent()` before `removeAllViews()` in `build()`, or display-mode `ui.refresh()` throws `IllegalStateException`.
- **SMB connections**: max 2 (`SmbStore` for metadata/scan/config-test; `SmbRandomAccessSource` owns its own `SmbClient` sharing the single `SMBClient` instance). `SmbStore` only drops connection on `isSessionGone`. `MediaRepository.shutdown()` must call `SmbStore.drop()`, never `SmbStore.shutdown()` (which closes the process-wide shared `SMBClient`).
- **Clock discipline**: all runtime durations/timeouts/debounces use `SystemClock.elapsedRealtime()` (Android 5.1 TVs jump wall clock via NTP after boot); `System.currentTimeMillis()` is only for persisted timestamps (`WatchHistory`, weather cache) and displayed clock.
- **Storage split**: `LibraryCache` (`FF2`, episodes keyed by `lib + show`) lives in `filesDir/library_cache.txt` so 5s `WatchHistory` writes in `firefly.xml` do not rewrite the full NAS catalog.
- **Testing**: `scripts/win-build.sh` prints `robocopy-src rc=1` on normal copy (exit code still 0 if Gradle succeeds). Pure-function seams for unit tests: `softwareFallbackAllowed(...)`, `PlaybackController.stallFaultMessage/shouldShowLiveRetry`, `Lunar.debugTermJd/debugTermResidualDeg`.

## Run & config

- Build & verify from WSL (requires `app/libs/ijkplayer-full-0.8.8.aar`):
  `ANDROID_HOME='D:\AndroidSDK' WIN_ROOT='E:\firefly-build' scripts/win-build.sh testDebugUnitTest assembleDebug assembleDebugAndroidTest assembleRelease`
- Hidden TV entry: double-click Settings/Info (`INFO`/`MENU`/`176`) → Diagnostics; double-click again while Diag is open → maintenance ConfigServer (preserves `WatchHistory`; double-click again cancels).
