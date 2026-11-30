# HandyVRC-OSC

The Handy and VRChat integration via OSC. Connects via Bluetooth, Wi-Fi or [Intiface Central](https://intiface.com/central/).

[Download latest version](https://github.com/MocchiKon/HandyVRC-OSC/releases/latest)

See it in action: [https://x.com/MocchiKon/status/2116869874005717483](https://x.com/MocchiKon/status/2116869874005717483)

<img src="docs/app.png" alt="The HandyVRC-OSC window" width="420"/>

## What you need

* A **Handy** updated to [Firmware 4](https://intercom.help/ohdoki/en/articles/9457625-how-to-update-from-firmware-3-to-firmware-4)
* One of these connections:
  * **Bluetooth** on your PC (recommended)
  * **Wi-Fi**: The Handy connected to Wi-Fi
  * [Intiface Central](https://intiface.com/central/) (see [Connecting through Intiface](#connecting-through-intiface))
* An avatar with **SPS**. Tested using [VRCFury](https://vrcfury.com/sps/) 1.1522 (⚠️App might not work with newer versions). Avatars built with SPS 1, SPS 2 and SPS 3 all work, the version is detected automatically.
* **OSC enabled** in VRChat (Action menu → Options → OSC → Enabled)

## Getting started

1. Download the newest version from the [Releases page](https://github.com/MocchiKon/HandyVRC-OSC/releases):
   * **Windows:** `HandyVRC-OSC-…-windows.zip`. Everything is included, nothing else to install.
   * **Other systems:** `HandyVRC-OSC-…-all-platforms.zip`. Needs [Java 21](https://adoptium.net/) or newer.
2. Unzip it anywhere and open **HandyVRC-OSC.exe** (all-platforms: run **start.bat** on Windows or **start.sh**
   elsewhere, or open **HandyVRC-OSC.jar**).
3. Under **Connection**, pick **Bluetooth**, **Wi-Fi** or **Intiface**.
4. Under **SPS type**, pick whether your avatar has a **Penetrator** or an **Orifice**.
5. Under **Interact with**, pick who moves the Handy: **Others** (other players), **Self** (your own body) or
   **Both**.
6. Press **Start**. That's it, go into VRChat.

## Connecting through Intiface

:warning:**Important:** Other strokers that Intiface supports (or any device that can be moved to a position) **might work**,
but they are **not tested**. When connecting via Intiface the **stroke range setting is ignored** (the device keeps its full
stroke), **stop-on-target does not work**, and the **slider movement will not be as good** as with a Bluetooth
connection. **Reverse movement** works in all connection modes.

By default the app connects to the Handy over Bluetooth by itself. If you'd rather
let [Intiface Central](https://intiface.com/central/) handle the device:

1. Start Intiface Central, start its server and connect your device there.
2. In the app, switch **Connection** to **Intiface**. The **Intiface address** is `ws://127.0.0.1:12345` unless you
   changed the server port in Intiface Central.
3. Press **Refresh** next to **Device** and pick the stroker you want to use.
4. Press **Start**.

## Tips

* Never set your Handy to Bluetooth+Wi-Fi mode (alternating blue and pink led light). Always pick either Bluetooth or Wi-Fi (this helps lower latency).
* Use **Bluetooth** connection mode instead of Intiface if you can. Use **Wi-Fi** only when Bluetooth is
  not available on your PC or The Handy is out of Bluetooth range.
* Use the **full stroke range** if you can. A very short range makes slow movements hard for the Handy.
* Perform movements towards the base, positioning during act is very important due to how SPS works.
* If **Smoothed** movement mode does not work well for you then try **Direct**.
* You can turn your Handy into thrusting machine, in this case you will want to  enable "Reverse movement" and use SPS type Orifice.

## Something doesn't work?

* **The number doesn't move:** make sure OSC is enabled in VRChat. VRChat shows a short notification when it starts
  sending data to this app (it names **HandyVRC-OSC**); if that notification never shows up, turn off **Use
  OSCQuery** on the Advanced tab, then VRChat sends to the fixed port 9001 instead.
* **It stopped working after updating VRCFury:** VRCFury updates may introduce breaking changes to SPS parameters, which can break this app's integration. Rollback to the last working version and open an issue in this repository.
* **An SPS 3 avatar doesn't move the Handy:** SPS 3 needs values that VRChat only tells through OSCQuery, so OSC has
  to be enabled in VRChat before the app is started. Loading your avatar again (or resetting it) also helps.
* **The Handy jumps around with an SPS 1 or SPS 2 avatar that has several sockets:** normally only one socket is on at
  a time, but with **Dual Mode** or **Stealth Mode** on, or with **Legacy Compatibility** turned off (SPS 2), several
  sockets can be on at once. Their values then get mixed (the **Logs** tab warns about it). Turn on only one socket,
  or check **Use a custom avatar parameter** and replace `*` with the name of one socket, for example
  `/avatar/parameters/OGB/Orf/<socket name>/PenOthersNewRoot`. The **Logs** tab lists the names of your sockets.
* **Still nothing:** open the **Logs** tab and look for what went wrong.
* **The Handy doesn't connect over Bluetooth:** check that Bluetooth is on and the Handy is on Firmware 4.
* **The Handy doesn't connect over Wi-Fi:** make sure the Handy is online in the Handy app, that the **connection
  key** is copied completely, and that the PC has internet access. The default **Application ID** normally does not
  need to be changed.
* **Intiface doesn't connect:** check that the Intiface Central server is running, that it shows your device, and
  that the **Intiface address** matches the one in Intiface Central.

If you're stuck or have feedback, please [open an issue](https://github.com/MocchiKon/HandyVRC-OSC/issues).

## Building from source

For developers. You only need **JDK 21** or newer. The Maven wrapper (`mvnw`) downloads the right Maven version
on its own. On Windows, use `mvnw.cmd` instead of `./mvnw`.

```
./mvnw package
```

Builds `target/HandyVRC-OSC-<version>.jar` and `target/HandyVRC-OSC.exe`. The `.exe` on its own needs a `jre`
folder next to it, so use the release build below to get one you can run.

### Release build

```
./mvnw package -PpackageForRelease
```

Creates the two zips for a GitHub release in `target/`, each with a `HandyVRC-OSC` folder and the default
`app.properties`:

* `HandyVRC-OSC-<version>-windows.zip`: `HandyVRC-OSC.exe` with a bundled Java runtime
  ([Temurin](https://adoptium.net/) 21). It's downloaded on the first build and cached in your Maven repository.
* `HandyVRC-OSC-<version>-all-platforms.zip`: `HandyVRC-OSC.jar` with `start.bat`/`start.sh`, needs Java 21 or
  newer installed.

Pass `-DskipPackageProperties=false` to include the default `app.properties` in the release zips.

Add `-DskipTests` to either command to skip the tests. The version comes from `pom.xml`. To ship a newer Java
runtime, change the `windowsJre.*` properties there.
