# Midnight Queue · Android

A dark, native music player serving as an ad-free YouTube music client.

## Build and run
1. Use JDK 17, Android SDK Platform 35, and Gradle 8.11.1. From this directory, run `gradle wrapper --gradle-version 8.11.1` once with Gradle 8.11.1 installed. Then open this folder in Android Studio, sync, and click Run. Alternatively, run `./gradlew assembleDebug` (`gradlew.bat assembleDebug` on Windows) and install `build/outputs/apk/debug/Midnight Queue-debug.apk` (use the APK shown in that directory if Gradle names it differently).
2. Paste a public YouTube or YouTube Music playlist link containing `list=` and tap **Shuffle & play**. No account, API key, or backend is required. The queue is displayed in playback order. Tapping a row starts that track. **Reshuffle** randomizes only what comes after the current track.

## Device smoke test
Import one ordinary public playlist and one YouTube Music playlist. Confirm the **Playback host** line for both. Import the same link again and look for **cached**, then tap **Refresh** to refetch it. Try Play/Pause, seeking, Next/Previous, tapping a queue row, and letting a track end. Try a playlist long enough to require pagination and check whether the queue is complete or marked **partial**. The generator supplies source code; it does not build or test an APK itself. If you generated an earlier version, run this script with a fresh directory name, such as `python3 midnight_queue_android.py midnight-queue-keyless`.
