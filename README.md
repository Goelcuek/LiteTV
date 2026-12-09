# LiteTV

A fast, lightweight YouTube client for **Android TV / Google TV / Fire TV**, that also runs on
**phones and tablets** (same APK: upright screens, touch menu, full-screen player).
No Google account, no ads, no Play Services. The release APK is a few MB.

## Features
- **Home:** rows based on what you watched, continue watching, subscriptions, watch later and trending. The left menu collapses to icons when you move off it
- **Music** and **Kids** sections in the left menu: rows of trending music, genres, cartoons, nursery rhymes, learning videos and more (hidden on kids profiles, which stay limited to chosen channels)
- **Phones:** a phone layout of its own: top bar with search and settings, a vertical feed of full-width video cards (avatar, title, ⋮ menu, "See all" per section) and tabs along the bottom (Home, Music, Kids, Subscriptions, Library). The player works **upright** like a phone video app: video on top; title, channel with Subscribe, likes/dislikes, Save, Playlist, Share, Audio only, quality, expandable description, comments and up-next videos underneath. Turn the phone or tap fullscreen for landscape; Back returns to upright
- **Appearance** settings: **Liquid glass** theme — true-black pages, grouped rounded cards with iOS-style switches, and *real* glass on Android 12+: the floating tab bar and top bar (phone) and the side menu (TV) show the content behind them colour-boosted, blurred and (Android 13+) refracted at the edges, recorded at a third of the resolution so it stays light; plain frosted fallback on older devices. Also **video size** and **player button size**
- **Search** with live suggestions, recent searches, **voice search** and **filters** (type, upload date, length, sort)
- Selecting a video plays it right away; long-press → **Details** for the page with description, stats with **dislike counts** (Return YouTube Dislike), **comments**, related videos
- **Channels** with Videos / Shorts / Live / Playlists tabs; YouTube **playlists**, and **your own playlists** stored on the TV
- Local **subscriptions**, **watch later**, history with resume, **hide watched videos**, **"Don't recommend this channel"**
- **Profiles** with separate history and recommendations, and **kids profiles** (only subscribed channels, PIN-protected)
- **Player:** adaptive quality, subtitles, audio language, speed (**remembered per channel**), **chapters** (markers, list, jump keys), **preview thumbnails while skipping**, **sleep timer**, **audio-only mode**, SponsorBlock, up-next with countdown (finds similar videos if YouTube sends none)
- **Clearer titles and thumbnails** with DeArrow (optional)
- **Phone page:** open `http://<tv-ip>:8090` on a phone on the same Wi-Fi while LiteTV is open to **play a link on the TV**, **import subscriptions** (Google Takeout / NewPipe), and **back up / restore** everything
- **Made-for-kids videos** (YouTube blocks these for third-party clients) play through an experimental fallback at 360p
- Option to **hide Shorts**; **in-app updates** from GitHub Releases; Android TV **home-screen channel** and **Play Next** row
- D-pad-first UI. Long-press a video (or press Menu) for more options. While playing: **left/right** skip (10 s by default, set in Settings), **OK** plays/pauses, **Up** opens the buttons along the top (Chapters, Channel, CC, Speed, Quality…; Back leaves them), **Down** shows recommendations over the video (plus Watch later, Add to playlist, Subscribe, Description) while it keeps playing, channel up/down jump chapters, **Menu / Info** opens player options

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
Releases are signed with `app/release.keystore`. The file is encrypted (PKCS12, AES-256) with a long random
password that exists only in the `KEYSTORE_PASSWORD` repository secret, so the key can't be used without it.
Builds without the secret (forks, pull requests) are debug-signed and are never published as releases.
The workflow's third-party actions are pinned to exact commits.

### Phone page security
The phone page only works while LiteTV is open, and every action (play, import, backup, restore) needs the
6-digit code shown in Settings → Phone; five wrong codes lock it for a minute. A restore must also be confirmed
on the TV. The kids PIN is stored only as a salted hash and is never included in backups.

## Install on the TV
- **adb:** `adb connect <tv-ip>` then `adb install LiteTV-*.apk`
- Or use the *Downloader* / *Send Files to TV* apps
- After that, updates install from inside the app (Settings → Check for updates)

**Upgrading from 0.1.9 or older:** those versions were signed with a different (public) key, so Android won't
update them in place. Back up first (Settings → Phone, open the page on your phone, *Download backup*), uninstall
LiteTV, install the new version, then restore the backup from the phone page. This is needed only once.

## When YouTube breaks playback
YouTube changes things often. The fix is usually to update the extractor version in `app/build.gradle.kts` to the latest
[NewPipeExtractor release](https://github.com/TeamNewPipe/NewPipeExtractor/releases) and push.

## License
GPL-3.0 (same as NewPipeExtractor). Not affiliated with YouTube or Google.
