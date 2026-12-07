# LiteTV

A fast, lightweight YouTube client for **Android TV / Google TV / Fire TV**.
No Google account, no ads, no Play Services. The release APK is a few MB.

## Features
- **Home:** Continue watching, your subscriptions, and trending music, gaming, live, movies and podcasts
- **Search** for videos and channels, with endless scrolling
- **Channels** with local **subscriptions** (stored on the TV, no login)
- **Watch history** with resume position
- **Player:** adaptive quality (starts fast, then goes up to your max), manual quality picker, autoplays the next related video, and handles YouTube links from other apps
- D-pad-first UI. While playing, left/right seek ±10 s, and **Menu / Info** opens the quality picker. Long-press a video to open its channel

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
Every push builds an APK with GitHub Actions. Download it from the run's **Artifacts** (`LiteTV-apk`).
To publish a release, push a tag such as `v1.0.0`. The APK is then attached to a GitHub Release.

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
