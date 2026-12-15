<p align="center">
  <img src="docs/images/banner.png" alt="fit3-toolkit: an Android app that puts native apps and an app hub on the Samsung Galaxy Fit3" width="900">
</p>

<p align="center">
  <img alt="license" src="https://img.shields.io/badge/license-Apache--2.0-blue">
  <img alt="watch" src="https://img.shields.io/badge/watch-SM--R390-5b4bdb">
  <img alt="firmware" src="https://img.shields.io/badge/firmware-R390XXU0AZA3-orange">
  <img alt="status" src="https://img.shields.io/badge/status-experimental-red">
</p>

> [!WARNING]
> **Unofficial and experimental. Not affiliated with Samsung.** Flashing firmware can leave a watch unusable. Read [docs/legal.md](docs/legal.md) first and keep the stock firmware at hand.

The Galaxy Fit3 has no SDK and no way to install apps. **fit3-toolkit puts your own native apps on it, and patches what the stock firmware does.** **The Android app is the way in:** it walks you through building a firmware package on the phone from *your own* stock firmware, flashes it over Bluetooth and then installs your apps. A command line does the same from a PC, for advanced users and for development ([below](#command-line-for-advanced-users-and-development)). Nothing of Samsung's is in this repository or in the app. The apps look and behave like stock ones: the firmware's own LVGL widgets and fonts, the stock slide animations, the side key, the back gesture.

<table width="100%">
  <tr>
    <td width="25%" align="center"><img src="docs/images/hub-system.jpg" width="100%"><br><sub>Hub in the app list</sub></td>
    <td width="25%" align="center"><img src="docs/images/hub-apps.jpg" width="100%"><br><sub>The Application Hub</sub></td>
    <td width="25%" align="center"><img src="docs/images/app-tennis.jpg" width="100%"><br><sub>Tennis Score</sub></td>
    <td width="25%" align="center"><img src="docs/images/app-mars.jpg" width="100%"><br><sub>Mars Production</sub></td>
  </tr>
  <tr>
    <td width="25%" align="center"><img src="docs/images/app-dice.jpg" width="100%"><br><sub>Dice</sub></td>
    <td width="25%" align="center"><img src="docs/images/reply-page.jpg" width="100%"><br><sub><i>Write reply</i> above the quick replies</sub></td>
    <td width="25%" align="center"><img src="docs/images/reply-t9.jpg" width="100%"><br><sub>Reply keyboard: T9</sub></td>
    <td width="25%" align="center"><img src="docs/images/reply-qwerty.jpg" width="100%"><br><sub>Reply keyboard: QWERTY</sub></td>
  </tr>
</table>

## Features

- **The Android app**: a setup wizard, an app manager and a debug tab, in English and Polish (it follows the phone's language). It builds the package on the phone, uploads it, and then installs and removes apps. [Quick start](#quick-start-the-android-app)
- **Application Hub**: one entry of the stock app list becomes a native-style list of your apps. Open one and it slides in like a stock app; swipe back to leave.
- **Install apps without flashing**: from the app's Apps tab (one tap for the examples, or any `.f3x` file); the files go to the watch over Bluetooth in about a second. A long press on an app's row opens a sheet: move it up or down in the list, or remove it.
- **Reply keyboard** (a firmware patch, not an app): a *Write reply* row on the page of quick replies of a notification opens a keyboard, QWERTY or T9 multi-tap, with the letters of your language; the text goes to the phone as the reply. Layouts for 24 Latin-script languages, chosen at build time and followed from the watch's system language. [docs/replies.md](docs/replies.md)
- **Demo apps** you can use or copy: *Tennis Score*, *Counter*, *Dice*, *Mars Production*. Each can be built into the firmware or installed later.
- **Media Remote + Earbud Battery** (fork addition): control phone playback, scrub the timeline, adjust volume, and view connected Bluetooth earbud battery % from the watch without modifying firmware. [Media Remote](#media-remote--earbud-battery)
- **Two-Way Notes & On-Watch Keyboard** (fork addition): create, edit, reorder, and delete notes in Fit3 Toolkit, browse paginated notes on the watch, and type new notes directly from the Galaxy Fit 3. [Two-Way Notes & On-Watch Keyboard](#two-way-notes--on-watch-keyboard)
- **Developer tools** (command line): build and validate firmware packages, flash them, install apps from a PC, an emulator that runs the real firmware's functions on your PC, decoders for the watch's fonts and images.

Tested on one SM-R390 with firmware **R390XXU0AZA3** only; the build refuses anything else. **Your watch must be on exactly this version** (check: band Settings > About band > Software information, or Galaxy Wearable > Band settings > About band > Software information; details in [docs/howto.md](docs/howto.md#check-your-firmware-version)). What was actually seen on a watch: [docs/status.md](docs/status.md).

## Quick start: the Android app

The Android app is the main way to use this. It makes the package on the phone from *your* stock package and our loader, uploads it over Bluetooth and then installs apps.

<p align="center">
  <img src="docs/images/app-collage.png" alt="The app: the setup wizard (Prepare, Connect, Options, Build) and the Apps tab (what is on the watch, example apps)" width="640">
</p>

1. **Install the app.** Download the signed APK from the [Releases](https://github.com/yksen/fit3-toolkit/releases) page (check its SHA-256 in the notes), or build it with `cd android && ./gradlew assembleDebug` (JDK 21, the Android SDK, `arm-none-eabi-gcc`, numpy, Pillow; [docs/howto.md](docs/howto.md#on-android)) and install `android/app/build/outputs/apk/debug/app-debug.apk`.
2. **Setup tab (the wizard):** *Prepare* (check that the watch is on exactly **R390XXU0AZA3**, give the app your copy of `stock-aza3.bin`) → *Factory reset* the watch (it erases it; the upload needs the setup screen) → *Connect* (pair the watch, test) → *Options* (reply keyboard languages, Bluetooth patches) → *Build* → *Install*.
3. **Apps tab:** install the example apps with one tap, or any `.f3x` file; remove them again.
4. **Debug tab:** the address by hand, a ready package from the PC, pulling files, the log. The button at the top right shows the watch you chose and opens the list of paired devices from any tab.

The app carries only our code: the loader, the icon and the example apps. **The stock package is Samsung's and is never in the app**: you choose your own copy, or tap *Download* for a copy from a third party's repository after a warning ([docs/legal.md](docs/legal.md)).

> [!IMPORTANT]
> On a watch that has only ever run Samsung's firmware, the first flash needs a **factory reset**. The default package also carries two Bluetooth patches that let *anyone in range* connect to the watch
> without pairing; the wizard can build the final package without them (installed apps keep working, but you cannot add more without a reset). Both are explained in [docs/howto.md](docs/howto.md).

## Media Remote + Earbud Battery

This fork adds a standalone `.f3x` watch app ([`src/watch/apps/music_remote.c`](src/watch/apps/music_remote.c)) and an Android companion bridge ([`MediaBridgeService.kt`](android/app/src/main/java/dev/fit3/toolkit/MediaBridgeService.kt)) that work together without flashing or modifying watch firmware:

- **Two-way notification bridge (`F3M|` + `RemoteInput`):** The Android companion posts a single in-place notification (`setOnlyAlertOnce(true)`) with the clean song title/artist as the notification title and a compact `F3M|<play>|<pos_s>|<dur_s>|<bat>` payload in the subtext. The watch app scans active notice groups via `0x2c0eb840` / `0x2c0ed1f8` and sends control commands (`T`, `N`, `P`, `V+`, `V-`, `S:<sec>`, `R`) back to `MediaReplyReceiver` via `0x2c112f58`.
- **Watch UI & scrubbing:** 256x402 LVGL interface with circular-scrolling song title and artist labels, local `MM:SS / MM:SS` time interpolation, a touch-draggable progress/seek bar with an expanded invisible hitbox (`FL_GESTURE_BUBBLE` cleared so horizontal dragging scrubs instead of triggering swipe-back), `|<` / `Play`/`Pause` / `>|` / `Vol -` / `Vol +` / `Sync` controls, and a top Bluetooth audio battery % badge (`ACTION_BATTERY_LEVEL_CHANGED` / `getBatteryLevel()`).
- **Vivo OriginOS / Funtouch OS compatibility:** Handles OriginOS's 150-step `STREAM_MUSIC` volume scale (`step = maxOf(1, max / 15)` via `setStreamVolume`), declares `ACCESS_NOTIFICATION_POLICY` so Fit3 Toolkit appears in Android's Do Not Disturb access list, and falls back to a 1x1 translucent foreground [`VolumeProxyActivity`](android/app/src/main/java/dev/fit3/toolkit/VolumeProxyActivity.kt) when OriginOS blocks background service volume changes on the phone's internal speaker.

### Media Remote Setup

1. **Install the APK:** Install [`releases/fit3-toolkit-media-remote-debug.apk`](releases/fit3-toolkit-media-remote-debug.apk) on your Android phone.
2. **Install the watch app:** Temporarily close Samsung Galaxy Wearable, open Fit3 Toolkit → **Apps** → **Choose a .f3x file**, and install [`releases/music_remote.f3x`](releases/music_remote.f3x) (or push from PC via `src/device/f3x_install.py`).
3. **Enable the bridge in Galaxy Wearable:** Reconnect Galaxy Wearable and enable notifications for **Fit3 Toolkit** under Watch settings → Notifications → App notifications.
4. **Grant phone permissions (Vivo OriginOS / Funtouch OS):**
   - In Fit3 Toolkit → **Apps** → **Media Remote Bridge**, grant **Notification Access** so `MediaSessionManager` can read active media sessions.
   - In Android Settings, grant **Do Not Disturb access** to Fit3 Toolkit (`ACCESS_NOTIFICATION_POLICY`).
   - In App Info → Battery / Permissions (Vivo settings), allow **Background power consumption / Autostart** and **Display pop-up windows while running in background** (for `VolumeProxyActivity` speaker volume fallback), and **lock Fit3 Toolkit in Recent Apps**.
5. **Start the bridge:** Toggle **Run Media Bridge** on in Fit3 Toolkit's **Apps** tab, then open **Media Remote** in the watch's Application Hub.

## Two-Way Notes & On-Watch Keyboard

This fork also adds two-way Notes synced between Fit3 Toolkit and a standalone watch app ([`src/watch/apps/notes.c`](src/watch/apps/notes.c), prebuilt at [`releases/notes.f3x`](releases/notes.f3x)):

- **Notes tab in Fit3 Toolkit:** Create, edit, reorder, select, and delete notes in the Android app ([`Notes.kt`](android/app/src/main/java/dev/fit3/toolkit/Notes.kt)), persisted locally in `SharedPreferences` JSON.
- **`F3N|` silent notification bridge & pagination:** [`MediaBridgeService.kt`](android/app/src/main/java/dev/fit3/toolkit/MediaBridgeService.kt) posts/updates a silent bridge notification (`NOTIF_ID = 1003`, `setOnlyAlertOnce(true)`) with title `F3N|<index>|<total>|<page>/<pages>|<note_title>` and automatically splits note bodies into ~240-character pages so Samsung's Fit3 Plugin never truncates them.
- **On-watch reading, navigation & keyboard:** `notes.f3x` scans active notices via `0x2c0eb840` / `0x2c0ed1f8`, displays the current note and page, and sends `N-`/`N+` (note), `P-`/`P+` (page), and `DEL` (delete) commands via `0x2c112f58`. Tapping **+ New** opens an on-watch QWERTY / T9 multi-tap keyboard (reusing the layout and multi-tap logic from [`kbd.c`](src/watch/kbd.c)) to type a note on the Galaxy Fit 3 and dispatch `NEW|<typed_text>` back to the phone.

## Command line: for advanced users and development

You do not need this if you use the app; it runs the same Python. The command line is for working from a PC, for scripts and agents, and for writing your own apps. Everything the app does is also a command. You need the stock package for R390XXU0AZA3 (keep a copy), `arm-none-eabi-gcc`, Python 3 with numpy and Pillow, and a watch charged to 50 % or more. Flashing and installing apps from a PC also need a Bluetooth
adapter: the link uses Python's RFCOMM sockets and was **tried on Linux only** (building, the emulator and the tests need no Bluetooth and no watch). Full steps: [docs/howto.md](docs/howto.md).

**1. Build and flash the hub**

```sh
python3 -I src/build_firmware.py stock-aza3.bin hub.bin                # the Application Hub, no apps built in
export F3_ADDR=AA:BB:CC:DD:EE:FF                      # your watch's Bluetooth address
python3 -I src/device/f3_flash.py hub.bin --upload --verify --start-update    # asks you to type FLASH
```

**2. Install apps (no flashing)**

```sh
python3 -I src/f3x/build_f3x.py src/watch/apps/mars.c mars.f3x --icon-kind mars
python3 -I src/device/f3x_install.py install mars.f3x
python3 -I src/device/f3x_install.py list
```

**3. Reply keyboard** (optional; a firmware patch, rebuild the package with it)

```sh
python3 -I src/build_firmware.py stock-aza3.bin hub.bin --reply-keyboard --kb-lang pl,en    # the layouts you want, or all; needs Roboto (fc-match) for the font
```

**4. Write your own app** &nbsp;(start from the smallest complete app, [`counter.c`](src/watch/apps/counter.c); the guide is in [src/watch/apps](src/watch/apps/README.md), the file format in [docs/f3x.md](docs/f3x.md))

```sh
cp src/watch/apps/counter.c src/watch/apps/myapp.c       # edit, then build it as in step 2
```

## Repository layout

```text
android/                  the Android app (Kotlin + the same Python through Chaquopy): wizard, apps, debug; the icon generator
src/
├── build_firmware.py     one command: your stock package -> a package with the hub or an app
├── watch/                the code that runs on the watch
│   ├── hub.c             the Application Hub: window, list, loader of installed apps
│   ├── kbd.c, kblang.py  the reply keyboard and its layouts per language
│   ├── ui.h              shared header: firmware functions, colours, fonts, widgets
│   └── apps/             demo apps (Tennis Score, Counter, Dice, Mars Production) and the guide to writing your own
├── f3x/                  the .f3x app format and its builder
├── device/               talk to the watch: flash a package, install apps, copy fonts and images off it, look for the stock package on it
├── firmware/             read, patch, validate and rebuild firmware packages
├── emu/                  run functions of the real firmware on the PC; screenshots; most of the tests
├── assets/               decoders for fonts, images and language packs; icon generator
└── re/                   the Ghidra pipeline used to study the firmware
docs/
├── howto.md              the full procedure, step by step
├── status.md             what was tried on a watch, and what was not
├── f3x.md                the .f3x file format
├── replies.md            writing your own reply to a notification (keyboard, QWERTY and T9)
├── details.md            how the firmware works: addresses, windows, fonts
├── firmware.md           the package format
├── protocol.md           the Bluetooth file-transfer protocol
├── assets.md             the watch's fonts and image packs
├── legal.md              disclaimer, credits, what is not in the repository
└── symbols.csv           named firmware addresses
```

Every directory under `src/` has its own README.

Want to help? See [CONTRIBUTING.md](CONTRIBUTING.md).

## How it works

The firmware calls two functions of each window of its app list through a table. The build puts a branch at the start of those two functions of the chosen entry, into our code in an empty area of the
firmware image (62 KB of zeros). The reply keyboard is the same idea at two other places: the two calls that build the page of quick replies go through our code, which adds a row. Our code calls the firmware's own LVGL functions and answers the window manager's questions. Each app opens as a window of its own, so the manager animates it. Nothing
runs at boot: a mistake shows only when the entry is opened, and the watch still boots and can be flashed again. Addresses and details: [docs/details.md](docs/details.md).

## Credits

Repositories we learned from and used while developing this project. Nothing of their code is in this repository.

| Project | What we took from it |
|---|---|
| [Musicalista/fit3-store-apps-games](https://github.com/Musicalista/fit3-store-apps-games), [Musicalista/freemyfit3](https://github.com/Musicalista/freemyfit3) | a reference for the two Bluetooth patches that make the watch reachable from a PC (we compared their patched package with the stock one and reproduce the two changes ourselves), Neither repository has a license, so we used facts only, wrote our own code and made our own app format (`.f3x`, unrelated to their `.f3a`) |
| [yuriyurin/fit3-flasher](https://github.com/yuriyurin/fit3-flasher) | the Bluetooth transfer protocol and the rules for validating a firmware package ([`src/firmware/validate_fwd.py`](src/firmware/validate_fwd.py) re-implements its checks) |
| [LVGL](https://lvgl.io) | the library the watch's UI is built on; its public sources were our reference for the structures and functions we call |
| [Ghidra](https://ghidra-sre.org) | the analysis of the firmware ([`src/re/`](src/re/README.md)) |
| [Unicorn](https://www.unicorn-engine.org) | the CPU emulator under [`src/emu/`](src/emu/README.md) |

Terms of each, as far as we know, and what is not in this repository: [docs/legal.md](docs/legal.md).

## AI Disclaimer

This project was developed with [Claude Code](https://claude.com/claude-code) (Anthropic): writing code, debugging, reverse-engineering the firmware, tests and documentation. The AI can make mistakes, so read the code before you run it, and trust [docs/status.md](docs/status.md) (what was seen on a watch) more than a
comment. More in [docs/legal.md](docs/legal.md).

## License

[Apache License 2.0](LICENSE) for everything in this repository (code, notes, our icons, the banner and the photos of the screen). It covers only what we wrote: the stock icons and fonts that are visible in a photo of the watch stay Samsung's. It gives you no rights to Samsung's firmware,
fonts or images, which you must bring from your own watch, and it does not change the terms of the projects credited above.
