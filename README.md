# DoomScape · Android live wallpaper

Watch **Rook** explore a level, fight monsters and find secrets behind your home-screen icons. Choose a campaign, adjust the view or put the action inside one of six illustrated rooms. The game runs silently, pauses when hidden and saves progress on your device.

**[Download the latest Android APK](https://github.com/dcatlin7921/doomscape/releases/latest)** · [All releases and checksums](https://github.com/dcatlin7921/doomscape/releases) · [Build from source](#build-from-source)

DoomScape includes the engine and Rook, a bot based on [Ioan Chera’s AutoDoom](https://github.com/ioan-chera/AutoDoom). **You supply one game file.** DoomScape works offline and requests no Android permissions. The optional Freedoom link opens in your browser.

**Build 63 · 1.12.1** adds setup instructions and clearer import errors. It gives Rook time to prepare the first level and uses a hardware canvas on Android 16 and later to prevent graphics handles from accumulating during play. Rook’s gameplay is unchanged.

<img src="docs/late-night-attic.png" width="250" alt="Rook playing Freedoom on a television in the Late-Night Attic scene"> <img src="docs/full-screen.png" width="250" alt="Freedoom running full-screen behind the Android home-screen icons">

Both screenshots show [Freedoom Phase 1](https://github.com/freedoom/freedoom/releases/tag/v0.13.0) on an Android 16 emulator. Use **Edit wallpaper** to switch between Late-Night Attic and Full screen. [Freedoom credits and license](android/app/src/main/assets/legal/COPYING-freedoom.txt)

## Install and set up

Use a 64-bit Android device with live wallpaper support (`arm64-v8a` or `x86_64`). The APK declares Android 5.0 as its minimum. The public build was tested on an Android 16 x86_64 emulator.

Open the latest release and select the `.apk` file under **Assets**. Open it on your device. If you have public Build 62, install the update over it to keep your games, settings and saves. Development builds use a different signing key and cannot be updated with the public APK. Uninstalling erases app data.

An IWAD is a standalone game data file. Choose one of these options.

- **Free option** — Download **`freedoom-0.13.0.zip`** from the [Freedoom release](https://github.com/freedoom/freedoom/releases/tag/v0.13.0), extract the archive, and copy **`freedoom1.wad`** (Phase 1) to the phone’s Downloads folder.
- **Classic Doom** — Copy **`DOOM.WAD`** from your own Doom or Ultimate Doom installation to Downloads. Keep your original file.

After installing the app, open **DoomScape** and follow these steps.

1. Tap **Import IWAD**. In Android’s file picker, open Downloads and choose the extracted `.wad` file. DoomScape selects your first game automatically.
2. Tap **Set as wallpaper** and wait for the live preview. The Android picker describes Rook as AutoDoom. The first time Rook plays a level, building its navigation map can take a few moments.
3. Choose **Set wallpaper → Home screen**.

To add another game, use **Game data → Import IWAD**. Your current game stays selected until you tap **Choose game** and switch. DoomScape copies each file into private app storage and keeps a separate save for each game. Switching can require a checkpoint and restart.

The importer accepts classic episode layouts with all nine maps in each episode (E1, E1–E3 or E1–E4), up to 128 MiB. Use a trusted game file. Freedoom Phase 2, Doom II, MAP01 games, PWAD add-ons and ZIP archives are unsupported.

If you want to share a bug report, use **Preview diagnostics** first. Reports can contain your device model, game file paths and hashes, logs and crash details. **Share diagnostics** opens Android’s share sheet so you can choose the recipient.

## Build from source

Use Linux with Git, tar, Make, a host C compiler, Python 3.11+, CMake 3.22+, JDK 17, Android SDK platform 36, Build Tools 36.0.0, Platform Tools and Android NDK r27b. The build needs neither a game IWAD nor access to a private repository.

- **Offline build** — Extract the matching `DoomScape-1.12.1-source.tar.gz` from the [release assets](https://github.com/dcatlin7921/doomscape/releases) and open the extracted folder. Keep the prepared dependency sources in `build/engine/`.
- **Git checkout** — Run `git clone --branch v1.12.1 https://github.com/dcatlin7921/doomscape.git` and then `cd doomscape`. The first build fetches [pinned upstream sources](runtime/sources.json). GitHub’s automatic source ZIP and tar.gz work the same way.

Run these commands from the source folder. Adjust the SDK paths if needed.

```sh
export ANDROID_HOME="$HOME/Android/Sdk"
export ANDROID_NDK_HOME="$ANDROID_HOME/ndk/27.1.12297006"
./scripts/native.sh
./scripts/package.sh
```

The scripts compile x86_64 and arm64-v8a, check the frame layout, verify the test signature and alignment, and print the APK path. For a faster emulator build, pass `x86_64` to both scripts. Install on a clean test device with `adb install /path/to/the-local.apk`.

The generated test key is local to `build/`. This test package uses the original application ID and a separate signing key. Keep it on a clean device or emulator.

For a signed update, run `./scripts/package.sh --unsigned` instead. Sign the printed aligned APK externally with the existing installation’s key. Use `apksigner verify --print-certs` to compare the old and new certificates and `zipalign -c -P 16 4` to verify the signed file. Keep signing material outside the repository. Reserve development keys for testing.

## How it works

The [Android app](android/app/src/main) handles the wallpaper service, file picker, settings and scene editor. The [native bridge](native/source) passes game frames to the wallpaper. The Android build omits the optional music decoders and their instrument banks.

DoomScape includes the approved [Rook runtime](runtime), pinned by [BOT_REVISION](BOT_REVISION). Rook uses **HI-NP12** on the original Ultimate Doom E1M3 with Nightmare, Soldier, Explore & Clear and adaptive difficulty off. Other settings use the regular bot. Experiments and training data stay separate from the wallpaper.

Maintainers with a separate DoomBot Evolution checkout can compare every staged runtime file with the pinned revision using `./scripts/check-runtime.sh /path/to/doombot-evolution`. This check is optional for building the app.

## License and credits

[Ioan Chera](https://github.com/ioan-chera/AutoDoom) created AutoDoom on top of the [Eternity Engine](https://github.com/team-eternity/eternity) by James Haley, Stephen McGranahan and other contributors. The bridge and modified SDL_mixer build on [Live Doom by slogonomo and contributors](https://github.com/slogonomo/live-doom). DoomScape adds the Android port, wallpaper controls and modified bot behavior.

DoomScape is distributed under the [GNU GPL version 3 or later](LICENSE), with the [additional Eternity terms](licenses/COPYING-EE). Individual components retain their [licenses and credits](licenses). See the [in-app notices](android/app/src/main/assets/legal/NOTICE.txt) for details. This independent project is unaffiliated with id Software or ZeniMax.
