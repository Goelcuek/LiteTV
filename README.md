# LiteTV

A fast, lightweight YouTube client for **Android TV / Google TV / Fire TV**.
No Google account, no ads, no Play Services. The release APK is a few MB.

## Features
- **Home:** a **"For you"** hero and rows based on what you watched, continue watching, subscriptions, watch later and trending. The left menu collapses to icons when you move off it
- **Search** with live suggestions, recent searches and **voice search**
- **Video details** page (description, stats, resume / start over, related videos)
- **Channels** with Videos / Shorts / Live / Playlists tabs; **playlists** with "Play all"
- Local **subscriptions**, **watch later**, history with resume; **import subscriptions** from Google Takeout or NewPipe (Settings → Import, then open `http://<tv-ip>:8090` on a phone or PC on the same Wi-Fi)
- **Player:** adaptive quality, manual quality, **subtitles**, **audio language**, **playback speed**, **SponsorBlock** skipping, up-next overlay with countdown, playlist queue, fallback to a simpler stream if one fails
- **Made-for-kids videos** (YouTube blocks these for third-party clients) play through an experimental fallback at 360p
- Option to **hide Shorts**; **in-app updates** from GitHub Releases
- Android TV **home-screen channel** and **Play Next** row
- D-pad-first UI. Long-press a video (or press Menu) for more options; while playing, left/right skip back/forward (10 s by default, change it in Settings) and **Menu / Info** opens the player options

## Why it's light
| Choice | Effect |
|---|---|
| Plain Android Views + RecyclerView (no Compose, no Leanback, no AppCompat) | Small APK, quick cold start, low heap |
| One shared `RecycledViewPool` for all home rows | Few card views exist at once |
| Coil with `RGB_565`, a 12% memory cache, and thumbnails picked at the smallest size that's still sharp | About half the bitmap memory |
| ExoPlayer buffer of 15–40 s, capped at 28 MB, and playback starts after 1 s of data | Fast start, bounded RAM |
| H.264 preferred by default | Hardware decoding on every TV box, low CPU and heat |
| Player released in `onStop` | Decoders and buffers are freed as soon as you leave |
| One OkHttp client for the whole app | One connection pool and one thread pool |
| R8 minify + resource shrinking | Small, fast dex |

## How playback works
Streams are resolved on the device with [NewPipeExtractor](https://github.com/TeamNewPipe/NewPipeExtractor), so no API key is needed.
All video qualities of one codec go into a single DASH manifest, and ExoPlayer switches between them adaptively.
A small custom data source (`YtDataSource`) makes requests the way YouTube's own clients do (POST requests, `rn` and `range` parameters, client headers), which avoids throttling and 403 errors.

## Build
Every push to `main` builds the APK with GitHub Actions and publishes it on the
[**Releases**](../../releases/latest) page. Pushes to other branches build it too, as a run artifact.

Locally (needs the Android SDK and JDK 17):
```
./gradlew assembleRelease
```

### Signing
By default, CI signs with `app/debug.keystore`. That keeps the signature the same on every build, so updates install over the previous version.
This keystore is public, so for anything you share, add your own key as repository secrets:
`KEYSTORE_BASE64` (`base64 -w0 my.keystore`), `KEYSTORE_PASSWORD`, `KEY_ALIAS`, `KEY_PASSWORD`.

## Install on the TV
- **adb:** `adb connect <tv-ip>` then `adb install LiteTV-*.apk`
- Or use the *Downloader* / *Send Files to TV* apps

## When YouTube breaks playback
YouTube changes things often. The fix is usually to update the extractor version in `app/build.gradle.kts` to the latest
[NewPipeExtractor release](https://github.com/TeamNewPipe/NewPipeExtractor/releases) and push.

## License
GPL-3.0 (same as NewPipeExtractor). Not affiliated with YouTube or Google.
