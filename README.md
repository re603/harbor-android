# Harbor - Local Share - Android

Send files and folders between your Android phones and tablets and a Windows PC over your
own Wi-Fi. Pair a device once; after that, files simply arrive. No account, no cloud, no
questions.

<p align="center">
  <img src="docs/home.png" width="30%" alt="The Harbor home screen: paired computers, the send buttons, and recent transfers">
  <img src="docs/share.gif" width="26%" alt="Sharing a photo: pick a device, it is sent">
  <img src="docs/dark.png" width="30%" alt="The same screen in dark mode">
</p>

This is the Android app. It works together with
[Harbor for Windows](https://github.com/re603/harbor-windows), and between two Android
devices.

## Install

1. Open the [latest release](https://github.com/re603/harbor-android/releases/latest) on
   your phone or tablet and download the `Harbor` APK file.
2. Open the file and allow the install when Android asks.
3. If Play Protect says it does not know the developer, choose "Install anyway". This
   appears for any app that does not come from the Play Store.
4. Install [Harbor for Windows](https://github.com/re603/harbor-windows) on your PC, or
   Harbor on a second Android device.

Needs Android 10 or newer.

## Pair once

<p align="center">
  <img src="docs/pair.png" width="30%" alt="A computer asking to pair, with Decline and Accept">
</p>

Put both devices on the same network and open Harbor on both. Pick the other device under
"Add device" on either one, then tap **Accept** on the other. A request also reaches a
device whose app is closed, as a notification.

That is the only time anything asks. From then on, files from a paired device arrive
without a question, and a device that is not paired cannot send anything.

## Send

<p align="center">
  <img src="docs/share.png" width="30%" alt="The share card listing the paired devices">
</p>

- **Share from any app.** Choose Harbor in the share sheet and pick a device, or all of
  them. Paired devices also appear directly in the share sheet.
- **From Harbor itself.** Open the app and tap Photos, Files or Folder.

If the other device is not connected right now, the send waits and goes as soon as it is
back.

## Receive

Files from a paired device arrive in the `Download` folder without a question, also when
the app is closed. A notification tells you what arrived.

## Good to know

- **Local network only.** Nothing leaves your Wi-Fi; everything after pairing is encrypted.
- **No storage permission.** Received files are saved through the system's Downloads
  collection, and sent files are the ones you pick or share.

## Permissions

- Network and Wi-Fi state, multicast: finding and talking to the other device on the
  local network.
- Foreground service, run at startup: staying ready to receive in the background.
- Notifications: "Received" and progress. Optional.

## Build

You need JDK 17 or newer and the Android SDK (platform 36). Point Gradle at the SDK with
the `ANDROID_HOME` environment variable or a `local.properties` file (`sdk.dir=...`).

    ./gradlew :app:assembleDebug        # app/build/outputs/apk/debug/app-debug.apk
    ./gradlew :app:assembleRelease      # minified; signed when keystore.properties exists
    ./gradlew :app:testDebugUnitTest    # protocol and engine tests (plain JVM)

To sign release builds, put a `keystore.properties` file next to `settings.gradle.kts`
(it is ignored by git) with `storeFile`, `storePassword`, `keyAlias` and `keyPassword`.

Install on a connected device:

    adb install -r app/build/outputs/apk/debug/app-debug.apk

## How it is put together

    app/src/main/java/io/github/re603/harbor/
      core/      Crypto.kt, Wire.kt       key agreement, framing, encrypted records
      engine/    Engine.kt, Models.kt,    listener, pairing, link, transfers, history
                 Files.kt                 (plain JVM, no Android classes)
      ui/        Compose screens, theme, icons
      Harbor.kt            the one engine of the process, settings file
      HarborService.kt     foreground service, start at boot, share shortcuts
      SendService.kt       keeps access to shared files until they are sent
      MediaFiles.kt        saving into Download, reading picked files and folders
      Notifier.kt          notifications
      MainActivity.kt      the app
      ShareActivity.kt     the card shown when something is shared to Harbor
    app/src/debug/         a stand-in PC for trying things without a computer (debug builds only)
    app/src/test/          unit tests that play the PC side against the engine

The phone listens on TCP and UDP port 45892; the PC always connects to the phone.

## Trying it without a PC (debug builds)

Debug builds contain a small stand-in PC that is driven with `adb`:

    adb shell am broadcast -n io.github.re603.harbor/.DebugReceiver --es cmd pairui --es name "Office PC"
    adb shell am broadcast -n io.github.re603.harbor/.DebugReceiver --es cmd link --es name "Office PC"
    adb shell am broadcast -n io.github.re603.harbor/.DebugReceiver --es cmd receive --es name "Office PC" --es file "Photo.jpg" --ei kb 2000

`pairui` asks to pair (tap Accept), `link` brings the PC "online"
and collects whatever the phone sends, `receive` sends files to the phone. See
`DebugReceiver.kt` for the rest. None of this is in release builds.

## License

Harbor is released under the [MIT license](LICENSE): you are free to use, change and
share it, also commercially, as long as you keep the copyright notice and the license text
with it. It comes without any warranty.
