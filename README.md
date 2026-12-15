# DoomScape

An offline Android live wallpaper that lets you watch AutoDoom explore a level behind your home-screen icons. The bot plays in real time. You can choose the campaign, adjust the view, and put the action inside one of six illustrated rooms. The engine pauses when the wallpaper is hidden.

**Bring your own game.** This source edition of Build 61 (1.11.26) contains no game IWAD, installer or signing key. The app reads a file you select on your device. It has no network permission.

## Add a game

An IWAD is a standalone game data file. Choose one of these options.

- **Free option** — Download [Freedoom 0.13.0](https://github.com/freedoom/freedoom/releases/tag/v0.13.0), extract the archive, and copy **`freedoom1.wad`** (Phase 1) to the phone’s Downloads folder.
- **Classic Doom** — Copy **`DOOM.WAD`** from your own Doom or Ultimate Doom installation to Downloads. Keep your original file.

After installing the app, open **DoomScape** and follow these steps.

1. Tap **Import IWAD**. In Android’s file picker, open Downloads and choose the extracted `.wad` file.
2. Tap **Select imported IWAD** and pick the game. If several games are installed, use **Game data → Select imported** to switch.
3. Tap **Set as wallpaper**, wait for the live preview, and choose **Set wallpaper → Home screen**.

DoomScape copies the selected file into private app storage. Each imported game has its own saved progress. Changing games during play can require a checkpoint and restart.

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

The generated test key is local to `build/`. This edition uses the original application ID and a separate signing key. Keep an existing privately signed installation and its saves on a different device or emulator.

## How the projects fit together

[Android integration](android/app/src/main) owns the wallpaper service, file picker, settings and scene editor. The [native bridge](native/source) passes frames to the wallpaper. [DoomBot Evolution](https://github.com/dcatlin7921/doombot-evolution) owns the bot experiments and shared engine changes.

DoomScape carries a copy of the approved [runtime](runtime) pinned by [BOT_REVISION](BOT_REVISION). The baseline is **HI-NP12**. The experimental controller, training data and research tools stay in the bot repository. A new experiment cannot change this build automatically.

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
