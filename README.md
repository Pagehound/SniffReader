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

For a hosted library, sign in to [Pagehound Server](https://github.com/Pagehound/PagehoundServer) with its HTTPS address and your account. EPUBs download automatically by default. Audiobooks stream unless you choose **Get audiobook** or change the download settings.

Open a paired book and choose **Read** (open book), **Listen** (headphones) or **Read Along** (headphones over a book). When timing data is available, you can switch formats at the same passage. To use Read Along offline, download both editions and let the app save the timing data.

The player, the mini-player and in-progress books show how loud the whole recording is, as measured by Pagehound Server 0.1.3 or later. Dots above the player’s waveform mark the chapters. Waveforms stay on the device for downloaded audiobooks, those in progress and any you’ve looked at, so they show offline. A folder audiobook, or one that hasn’t been measured yet, shows an even line. With a Pagehound Server that reports its progress, the player says why the line is even, and **Activity** shows how many waveforms are ready.

Use **Mark finished** or **Mark unfinished** to change a book’s status and keep your place. To start over, open **Manage editions** and choose which progress to reset. Bookmarks stay.

On older Pagehound servers, Sniff Reader hides status changes that would move your place. If the server can only reset both editions together, you’ll see **Reset both editions**.

## Private and shared books

On compatible Pagehound servers, open **Filters** and choose **All books**, **Shared** or **Private**. This filters each hosted format separately. Your folder and SD card books stay local. Open **Editions** to see where the ebook and audiobook come from. When Pagehound Server 0.1.7 or later finds two ebook files with the same text, the library shows one book and lists the other file there. If you have another private edition, choose **Use my edition** to review and replace a match for your account. Each edition keeps its saved place.

If you have upload permission, tap **+** on the library screen. Check the destination, then choose one EPUB or audiobook. For several MP3 tracks, select them in playback order. Pagehound receives the files for review. Check the title, author, track order and destination before adding the book. If Pagehound suggests a shared match, choose **Keep private** or the named shared option.

To share later, open the book and choose **More** → **Manage editions** while online. Review the selected formats and destination before confirming. Anyone with access to that library can download shared files if permitted. Withdrawing a book cannot recall copies already saved. If a connection drops during confirmation, use **Check last library change** to check the same decision.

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
