# DoomScape

An offline Android live wallpaper. **Rook**, our version of AutoDoom, explores a level in real time behind your home-screen icons. You can choose the campaign, adjust the view, and put the action inside one of six illustrated rooms. The engine pauses when the wallpaper is hidden.

**Build 62 (1.12.0)** includes the engine and Rook. You only import a game file. The app has no network permission, bot downloader or bundled game IWAD.

## Add a game

An IWAD is a standalone game data file. Choose one of these options.

- **Free option** — Download [Freedoom 0.13.0](https://github.com/freedoom/freedoom/releases/tag/v0.13.0), extract the archive, and copy **`freedoom1.wad`** (Phase 1) to the phone’s Downloads folder.
- **Classic Doom** — Copy **`DOOM.WAD`** from your own Doom or Ultimate Doom installation to Downloads. Keep your original file.

After installing the app, open **DoomScape** and follow these steps.

1. Tap **Import IWAD**. In Android’s file picker, open Downloads and choose the extracted `.wad` file. DoomScape selects your first game automatically.
2. Tap **Set as wallpaper**, wait for the live preview, and choose **Set wallpaper → Home screen**.
3. To add another game, use **Game data → Import IWAD**. Your current game stays selected until you tap **Choose game** and switch.

DoomScape copies each file into private app storage. Each game has its own saved progress. Changing games during play can require a checkpoint and restart.

**Upgrading from Build 61** — Install the matching signed update over the existing app. Keep your app data. Games already saved on the device appear under **Choose game**, including the earlier Freedoom profile. You only need to import a missing game. Reimporting the same file keeps its saved progress.

This build accepts classic episode maps such as E1M1, with complete episodes and a 128 MiB import limit. Freedoom Phase 2, Doom II, MAP01 games, PWAD add-ons and ZIP archives are unsupported.

## Build a local test APK

Use Linux with Git, tar, Make, a host C compiler, Python 3.11+, CMake 3.22+, JDK 17, Android SDK platform 36, Build Tools 36.0.0, Platform Tools and Android NDK r27b. No IWAD or private repository access is needed after cloning this project.

```sh
export ANDROID_HOME="$HOME/Android/Sdk"
export ANDROID_NDK_HOME="$ANDROID_HOME/ndk/27.1.12297006"
./scripts/native.sh
./scripts/package.sh
```

The first command fetches the [pinned engine dependencies](runtime/sources.json) and compiles x86_64 and arm64-v8a. For a faster emulator build pass `x86_64` to both scripts. The packaging script verifies the frame layout, compiles the app, checks the APK signature and alignment, and prints the path to the local APK. Install it on a clean test device with `adb install /path/to/the-local.apk`.

The generated test key is local to `build/`. This test package uses the original application ID and a separate signing key. Keep it on a clean device or emulator.

For a signed update, run `./scripts/package.sh --unsigned` instead. Sign the printed aligned APK externally with the existing installation’s key. Use `apksigner verify --print-certs` to compare the old and new certificates and `zipalign -c -P 16 4` to verify the signed file. Keep signing material outside the repository. Reserve development keys for testing.

## How the projects fit together

[Android integration](android/app/src/main) owns the wallpaper service, file picker, settings and scene editor. The [native bridge](native/source) passes frames to the wallpaper. [DoomBot Evolution](https://github.com/dcatlin7921/doombot-evolution) owns the bot experiments and shared engine changes.

DoomScape carries a copy of the approved [runtime](runtime) pinned by [BOT_REVISION](BOT_REVISION). Rook retains **HI-NP12** on the original Ultimate Doom E1M3 with Nightmare, Soldier, Explore & Clear and adaptive difficulty off. Other settings use the regular bot. Experiments and training data stay in the bot repository. A new controller reaches the app only through a reviewed update.

To check the pin with the two repositories side by side, run `./scripts/check-runtime.sh`. To adopt a reviewed runtime, start on a clean branch and replace `REVIEWED_COMMIT` below with the approved bot revision.

```sh
bot=../doombot-evolution
rev=$(git -C "$bot" rev-parse --verify 'REVIEWED_COMMIT^{commit}')
git -C "$bot" archive "$rev" runtime | tar -x
printf '%s\n' "$rev" > BOT_REVISION
git add -- runtime BOT_REVISION
./scripts/check-runtime.sh "$bot"
git diff --cached --stat
```

The check compares every staged runtime file with the bot commit. If paths were retired, review them before proceeding. Build and test the wallpaper before committing an update.

## Credits

[Ioan Chera](https://github.com/ioan-chera/AutoDoom) created AutoDoom on top of the [Eternity Engine](https://github.com/team-eternity/eternity) by James Haley, Stephen McGranahan and other contributors. The bridge and modified SDL_mixer build on [Live Doom by slogonomo and contributors](https://github.com/slogonomo/live-doom). DoomScape adds the Android port, wallpaper controls and modified bot behavior.

The engine carries the [GNU GPL](licenses/COPYING) and [Eternity terms](licenses/COPYING-EE). See the [author lists and third-party notices](licenses) and [in-app credits](android/app/src/main/assets/legal/NOTICE.txt). This independent project is unaffiliated with id Software or ZeniMax.
