# Harbor - Local Share - Android

Harbor sends files and folders straight from one of your devices to another, over your
own Wi-Fi: phone to phone, phone to tablet, and between any of them and a Windows PC. Pair
two devices once; after that, files simply arrive. No account, no cloud, no questions.

<p align="center">
  <img src="docs/home.png" width="30%" alt="The Harbor home screen: a paired PC and tablet, the send buttons, and recent transfers">
  <img src="docs/share.gif" width="26%" alt="Sharing a photo: pick a device, it is sent">
  <img src="docs/dark.png" width="30%" alt="The same screen in dark mode">
</p>

This is the Android app. Install it on every phone and tablet you want to share between.
For a Windows PC there is [Harbor for Windows](https://github.com/re603/harbor-windows).

## Install

1. Open the [latest release](https://github.com/re603/harbor-android/releases/latest) on
   your phone or tablet and download the `Harbor` APK file.
2. Open the file and allow the install when Android asks.
3. If Play Protect says it does not know the developer, choose "Install anyway". This
   appears for any app that does not come from the Play Store.
4. Do the same on your other phone or tablet. On a PC, install
   [Harbor for Windows](https://github.com/re603/harbor-windows) instead.

Needs Android 10 or newer.

## Pair a device, once

<p align="center">
  <img src="docs/pair.png" width="30%" alt="Another phone asking to pair, with Decline and Accept">
</p>

1. Connect both devices to the same network and open Harbor on both.
2. On either one, pick the other device under **Add device**.
3. Tap **Accept** on the other one.

This is the only time anything asks. From now on files from that device arrive on their
own, and a device you have not paired cannot send you anything.

## Send files

<p align="center">
  <img src="docs/share.png" width="30%" alt="The share card listing the paired devices">
</p>

- **From any app.** Tap Share, choose Harbor, and pick a device. Your paired devices also
  appear directly in Android's share menu.
- **From Harbor.** Open the app and tap **Photos**, **Files** or **Folder**.

If you paired more than one device, you can send to one of them or to **All devices** at
once. If a device is switched off or away right now, the files wait and go as soon as it
is back.

## Receive files

There is nothing to do. Files arrive in your **Download** folder, also when Harbor is
closed, and a notification tells you what came in.

## No Wi-Fi? Use a hotspot

Harbor does not need a router or the internet. Turn on the hotspot on one device and
connect the other device to it: Harbor works exactly as it does on Wi-Fi, at full speed.
The files go directly from one device to the other, so they use none of your mobile data.

## Good to know

- **Always ready.** Harbor keeps running in the background and starts again after the
  phone restarts, so you never have to open it first.
- **Private.** Your files travel directly between your devices and are encrypted on the
  way. Nothing goes through the internet or a server.
- **Asks for very little.** Harbor does not need access to your storage: it only sees the
  files you pick or share. The one thing it asks for is permission to show notifications,
  and that is optional.

## License

Copyright (C) 2026 RE603

Harbor is free software, released under the [GNU General Public License, version 3](LICENSE).
You are free to use, change and share it, also commercially. If you pass on Harbor or
something built from it, you must make its source code available under the same license.
It comes without any warranty.
