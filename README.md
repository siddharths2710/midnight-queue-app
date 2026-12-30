# Midnight Queue · Android

A dark, native playlist player with a Now Playing cover, a video panel, transport controls, and a tap-to-play shuffled queue. Runs on Android 8.0+ with an up-to-date Android System WebView.

## Build and run
1. Use JDK 17, Android SDK Platform 35, and Gradle 8.11.1. From this directory, run `gradle wrapper --gradle-version 8.11.1` once with Gradle 8.11.1 installed. Then open this folder in Android Studio, sync, and click Run. Alternatively, run `./gradlew assembleDebug` (`gradlew.bat assembleDebug` on Windows) and install `build/outputs/apk/debug/Midnight Queue-debug.apk` (use the APK shown in that directory if Gradle names it differently).
2. Paste a public YouTube or YouTube Music playlist link containing `list=` and tap **Shuffle & play**. No account, API key, or backend is required. The queue is displayed in playback order. Tapping a row starts that track. **Reshuffle** randomizes only what comes after the current track.

## Playlist import and playback traffic
The importer sends one request to `www.youtube.com/playlist` and parses the tracks, titles and thumbnail URLs already in the page. It sends one additional keyless request per continuation page when needed. It never looks up individual watch pages for metadata. Up to six successful imports are cached in memory during the app session; **Refresh** fetches the pasted playlist again. If a continuation fails, the app labels the queue **partial** and does not cache it. Playlist import uses the public page's unofficial format and pagination, so layout changes, consent prompts, or traffic limits can interrupt it.

Every track starts by loading the rewritten HTTPS watch URL in an Android WebView: `youtube.com` → `yout-ube.com`, `www.youtube.com` → `www.yout-ube.com`, `m.youtube.com` → `m.yout-ube.com`, or `music.youtube.com` → `music.yout-ube.com`. A `youtu.be` playlist share link is treated as `www.youtube.com`. There is no automatic switch to the ordinary YouTube watch site. Thumbnail images are loaded separately from YouTube's image CDN as needed; the third-party player can still contact YouTube-owned hosts for embeds and streaming. The cover can differ from YouTube Music album artwork.

The hyphenated host is a third-party service. Do not sign in through this player. The app does not download or extract streams, and it does not claim ad-free playback or accessibility of restricted tracks. Playback depends on the third-party host, the embedded player's permissions and availability, and Android WebView. If autoplay is blocked, tap the video or **Play**. If the page does not expose compatible playback events, use its own controls and tap **Next** manually. Playback stops when the app leaves the foreground.

## Device smoke test
Import one ordinary public playlist and one YouTube Music playlist. Confirm the **Playback host** line for both. Import the same link again and look for **cached**, then tap **Refresh** to refetch it. Try Play/Pause, seeking, Next/Previous, tapping a queue row, and letting a track end. Try a playlist long enough to require pagination and check whether the queue is complete or marked **partial**. The generator supplies source code; it does not build or test an APK itself. If you generated an earlier version, run this script with a fresh directory name, such as `python3 midnight_queue_android.py midnight-queue-keyless`.
