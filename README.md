# LG TV Remote

A remote control for LG webOS TVs over your home network. Use it as an Android app that talks directly to the TV, or as a small web server that any phone, tablet or PC can open in a browser.

<img src="docs/screenshot.png" alt="The remote on an Android tablet: navigation pad, volume and channel rockers, media keys and app tiles" width="360">

## Features

- Navigation pad, Back, Home, Menu, Exit and number keys
- Volume and channel buttons that repeat while held
- Play, pause, stop, rewind and fast forward
- Tiles for the apps on your TV, and a list of its inputs
- Power off, and power on through Wake-on-LAN

Developed with an LG UM7340 (2019).

## Set up the TV

1. Connect the TV to the same network as the device you'll control it from.
2. If your model has a setting such as **LG Connect Apps** or **Mobile TV On**, turn it on. Power on needs **Mobile TV On**, **Turn on via Wi-Fi** or similar.
3. Reserve the TV's IP address in your router so it doesn't change.

The first time you connect, the TV shows a pairing prompt. Accept it with the TV's own remote within 60 seconds.

## Android app

Needs Android 7 or newer. The app doesn't need the web server.

To build it you need JDK 17 or newer and the Android SDK, with `ANDROID_HOME` set to the SDK folder:

```powershell
cd android
.\gradlew.bat assembleRelease
```

Copy `android/app/build/outputs/apk/release/app-release.apk` to the device and open it, or install it over USB with `adb install -r`.

- **TV address:** tap **TV address** in the app to enter your TV's IP address.
- **Power on:** set `MAC` in [TvClient.java](android/app/src/main/java/com/eyal77/lgremote/TvClient.java) to your TV's MAC address before building.
- **Updates:** the APK is signed with the debug key of the computer that built it. Build updates on the same computer, or uninstall the app first.

## Web server

Needs Node.js 22 or newer. There is nothing to install.

```powershell
$env:TV_IP = "192.168.1.50"
$env:TV_MAC = "AA:BB:CC:DD:EE:FF"
node server.mjs
```

Open `http://localhost:8090`, or `http://<computer's IP address>:8090` from another device. Computer names are refused, to protect against DNS rebinding.

On Windows, `start.cmd` runs the server in the background and `stop.cmd` stops it.

| Variable | Purpose | Default |
|---|---|---|
| `TV_IP` | TV's IP address | `192.168.1.215` |
| `TV_MAC` | TV's MAC address, used to turn it on | `60:AB:14:08:FA:48` |
| `PORT` | Port the web server listens on | `8090` |

The pairing key is saved in `.tv-key`. Delete that file to pair again.

## Security

- The web server has no login, so anyone on your network can use it. Don't expose it to the internet.
- The Android app trusts only the certificate the TV presented when pairing. The web server accepts any certificate, so someone intercepting traffic on your network could pose as the TV.

## Tests

Both run against a simulated TV:

```powershell
node test.mjs
cd android
.\gradlew.bat testDebugUnitTest
```

## Code

- [index.html](index.html): the remote's page, shared by both versions
- [server.mjs](server.mjs): the web server and its TV connection
- [android/](android/): the Android app and its TV connection
