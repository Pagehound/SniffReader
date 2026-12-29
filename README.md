<img src="app/src/main/res/drawable-nodpi/portrait.webp" width="88" height="88" alt="A hound resting on an open book">

# Sniff Reader

Sniff Reader is an ebook reader and audiobook player for Android e-ink devices. Turn pages with the screen or hardware buttons. The library, reader and player use black text, large controls and paged lists to keep screen refreshes to a minimum.

<p>
  <a href="app/src/test/screenshots/home-books.png"><img src="app/src/test/screenshots/home-books.png" width="32%" alt="The library in Books view"></a>
  <a href="app/src/test/screenshots/pagehound-book.png"><img src="app/src/test/screenshots/pagehound-book.png" width="32%" alt="An ebook paired with its audiobook"></a>
  <a href="app/src/test/screenshots/pagehound-player.png"><img src="app/src/test/screenshots/pagehound-player.png" width="32%" alt="The audiobook player"></a>
</p>

## Open your library

Choose a folder of EPUBs on your device or SD card. Add an audiobook folder in Settings. Sniff Reader can match the narration to the text on the device.

For a shared library, sign in to [Pagehound Server](https://github.com/Pagehound/PagehoundServer) with its HTTPS address and your account. EPUBs download automatically by default. Audiobooks stream unless you choose **Get audiobook** or change the download settings.

Open a paired book and choose **Read** (open book), **Listen** (headphones) or **Read Along** (headphones over a book). When timing data is available, you can switch formats at the same passage. To use Read Along offline, download both editions and let the app save the timing data.

[Privacy policy](PRIVACY.md)

## Build and test

Use JDK 21 and the Android SDK with platform 37 and build tools 37.0.0. Sniff Reader runs on Android 11 and later.

```sh
export ANDROID_HOME="$HOME/Android/Sdk"
./gradlew :app:assembleDebug
./gradlew :app:testDebugUnitTest :app:verifyRoborazziDebug
```

The first build downloads Gradle, dependencies, sherpa-onnx and an English speech model. The build verifies the speech files against the checksums in [app/build.gradle.kts](app/build.gradle.kts).

The debug APK is in `app/build/outputs/apk/debug/`. It uses a separate app ID, so it can run alongside a release build. Release builds are unsigned.

## License

Sniff Reader’s original source code is licensed under the [GNU Affero General Public License, version 3 only](LICENSE) (`AGPL-3.0-only`). See [NOTICE](NOTICE) for artwork, fonts and third-party software.
