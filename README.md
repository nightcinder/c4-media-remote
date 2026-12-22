# c4-media-remote

C4 Media Remote is an Android app. It puts a Control4 room's media controls on the
phone's normal media player. The controls show on the lock screen, in the notification
shade, and on a paired watch.

The app does not talk to Control4 directly. It sends HTTP commands to the **Media Remote
Bridge**, a custom Control4 driver. The driver runs on the Control4 controller and
controls the Upstairs or Downstairs room.

The app can also send the phone's next alarm to a wake light server. See
[Wake light](#wake-light).

## What it does

- Runs a foreground service with a media session. The media session makes the phone
  show a media card.
- Sets a remote volume provider. While the media card is active, the phone's volume
  keys and the watch crown change the room volume, not the phone volume.
- Turns play, pause, next and previous into HTTP commands.
- Adds three custom actions: mute toggle, cycle room and lock room.
- Polls `GET /v1/status` every 3 seconds while the media card is active, and every
  10 seconds otherwise. Without a bridge address and token, or away from the
  [home network](#home-network), it does not poll, and only the small silent
  notification stays.
- Copies volume, mute, power, source and now-playing data (title, artist, app, play
  state) into the media card.
- Hides the media card after 3 idle polls when nothing plays. A small silent
  notification stays (you can turn off its "Media remote idle" category). Turn on **Always show controls** to keep the card visible.
- Queues volume changes and sends at most one every 200 ms. A status poll does not
  overwrite a volume change that is still queued, so the slider does not jump back.
- Copies the bridge's active room on each poll. A room change from another remote
  shows up in the app.
- **Stop** on the media card stops the service. With [Wake light](#wake-light) on, it
  only hides the card.
- Restarts the service after a reboot or app update, but only when a bridge token is
  set, or Wake light is on with an address and token.

## Rooms and lock

The bridge controls two rooms: **Upstairs** and **Downstairs**.

**Cycle room** switches the active room. **Lock room** stops the app from cycling. The
notification then shows `(locked)`. The lock is a setting in the app.

## Requirements

- Android 11 (API 30) or newer.
- A Control4 controller with the Media Remote Bridge driver.
- The bridge `Server Port` (default 8765) and `Server Token`.

## Set up the bridge

The driver lives in [nightcinder/Control4-Drivers](https://github.com/nightcinder/Control4-Drivers),
folder `drivers/media-remote-bridge-untested`. In Composer, set `Server Port`,
`Server Token`, `Upstairs Device ID` and `Downstairs Device ID`.

The app works with driver 0.4.4. Volume fields need driver 0.3.0 or newer. Now-playing
fields need driver 0.4.0 or newer. Older drivers still work; the app skips fields that
are missing.

## Set up the phone app

1. Install the app (see Build and install).
2. Open the app. Enter the controller address, port and bearer token.
3. Pick the active room. Turn on **Lock room** or **Always show controls** if you want
   them.
4. Tap **Save**.
5. Tap **Test connection**. The app shows the bridge version and the active room.
6. On the home Wi-Fi, tap **This Wi-Fi is home**. See [Home network](#home-network).
7. Tap **Start media session**.

The app stores the addresses, ports, room and switches in DataStore. It stores the
tokens in EncryptedSharedPreferences.

## Home network

Both servers use plain HTTP, so anyone who receives a request can read the token in
it. Connect the phone to the home Wi-Fi and tap **This Wi-Fi is home** once. From then
on the app sends the two tokens and the next alarm only on that Wi-Fi. Anywhere else,
also on mobile data, it sends nothing and does not poll. **Test connection** follows
the same rule.

**Until you tap it, there is no check, and the app sends on any network.**

The app saves what the router tells the phone: domain name (DHCP), IPv4 subnet,
gateway and DNS servers. All four must match. This needs no location permission. If you
change one of the four on the router, tap the button again. **Forget home network**
removes the check.

A router that gives no domain name, or one that many routers share, cannot be saved.
Then there is no check. To use it, set a domain name of your own on the router, if the
router allows that. These names are refused:

- General: `localdomain`, `local`, `lan`, `home`, `home.arpa`, `internal`
- AT&T: `attlocal.net`
- 2Wire: `gateway.2wire.net`
- AVM FRITZ!Box: `fritz.box`
- Telekom Speedport: `speedport.ip`
- Vodafone: `easy.box`, `station`, `vodafone.station`
- O2: `o2.box`
- Verizon: `myfiosgateway.com`, `mynetworksettings.com`, `fios-router.home`
- Virgin Media: `cable.virginm.net`
- D-Link: `dlinkrouter`
- Belkin: `belkin`
- Other DSL routers: `domain.actdsltmp`

Limits:

- This tells home apart from a network that uses the same private addresses. It does
  not stop someone who copies all four values on purpose.
- The list of refused names is not complete. If your router or internet provider gives
  every customer the same domain name and it is not listed, another such router can
  match your home.
- It does not stop someone on the home network from reading the traffic.
- The full fix for both is TLS on the two servers. The app does not do that yet.
- A VPN does not count as home. With the phone on the home Wi-Fi, the app talks to the
  servers over that Wi-Fi, not through the VPN. A VPN that blocks this stops the app
  from reaching them.

## Wake light

The app tells a server on the home network when the phone's next alarm is, so the
server can start a wake-up light before it. The bridge is not needed for this.

Setup:

1. In the app, under **Wake light**, turn on **Send next alarm**.
2. Enter the server address, port (default 8733) and token.
3. Tap **Save**. The line below the fields shows the next alarm, the app that set it,
   and the result of the last send with its time.

What is sent: `POST http://<address>:<port>/alarm` with the headers
`X-Arrival-Token: <token>` and `Content-Type: application/json`, and this body:

```
{"next_alarm_ms": <long or null>, "package": <string or null>, "sent_at_ms": <long>}
```

`next_alarm_ms` and `package` are both null when no alarm is set. Android reports only
one next alarm, from any app. The app sends it as it is, and the server decides which
alarms count.

It sends when the service starts, when the next alarm, the time or the time zone
changes, when the default network changes, when a Wi-Fi network connects, when you tap
**Save**, and every 6 hours.
The server's answer decides what happens next:

| Answer | The app |
|---|---|
| 200 | Is done. |
| 403 | Sends nothing more until you tap **Save**, the phone's default network changes, or the service restarts. |
| 400 | Waits for the next of the events above. |
| Anything else, or none | Retries after 30 seconds, doubling up to 15 minutes, and also when the screen turns on. |

Away from the [home network](#home-network) nothing is sent, and there are no timed
retries. The app tries again when a Wi-Fi network connects or the screen turns on.
There is no extra notification.

While Wake light is on and set up, **Stop** on the media card only hides the card and
its controls. The service, the small silent notification and Wake light keep running.
The card returns when you tap **Start media session**, or when something plays after
the bridge has reported nothing playing for 3 polls in a row. This also applies with
**Always show controls** on.

Turning the switch off sends nothing, so the server still has the last alarm it got.

## How it talks to the bridge

Every call uses the header `Authorization: Bearer <token>`. Traffic is plain HTTP on
the local network. See [Home network](#home-network).

| Call | What it does |
|---|---|
| `GET /v1/status` | Returns the active room, power, volume, mute, source, lock and now-playing fields. |
| `POST /v1/command/<name>` | Runs one command. |

Command names: `play`, `pause`, `toggle`, `next`, `prev`, `mute`, `unmute`,
`volume_up`, `volume_down`, `volume_set?level=N` (0-100) and
`set_active_room?room=Upstairs|Downstairs`.

The app reads these status fields: `version`, `active_room`, `power`, `volume`,
`muted`, `source`, `lock_room`, `now_playing`, `np_title`, `np_artist`, `np_app` and
`np_playing`.

## Screens

The settings screen has the controller address, port, token, active room, room lock,
**Always show controls**, the **Wake light** section, **Save**, the **Home network**
section, **Test connection** and **Start media session**.

The diagnostics screen lists nearby Wi-Fi access points. It shows whether the phone
has WifiRttManager, and whether each access point is an 802.11mc or 802.11az responder.
This screen is groundwork for room detection by location. The app does not use it yet.

## Build and install

Open the project in Android Studio, or use Gradle from a terminal. You need JDK 17 or
newer and the Android SDK with API 35.

```
./gradlew assembleDebug
```

The APK is at `app/build/outputs/apk/debug/app-debug.apk`.

Install it on a connected phone:

```
./gradlew installDebug
```

Or install the APK directly:

```
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

The app id is `com.nightcinder.c4mediaremote`. The version is 0.2.0.

For debugging, `MediaRemoteService` has a `USE_STUB_CONTROLLER` switch. When it is
true, the app sends every bridge call to `StubControllerClient` instead of the network.
Wake light is not affected. Keep it false for real use.

## Current state

- Working: HTTP client, now-playing, volume, mute, room cycle and lock, polling and
  auto-hide.
- JVM unit tests cover the Wake light payload, send and retry logic, and the home
  network check (`./gradlew testDebugUnitTest`). There are no device tests and no CI workflow.
- Cleartext HTTP is allowed for all hosts in `network_security_config.xml`. The
  controller address is a user-entered local IP, and the network security config
  cannot match IP ranges. Narrow this or move the bridge to HTTPS before a release.
- Wake light also uses plain HTTP, so its token can be read on the home network, and
  on other networks until the [home network](#home-network) is saved.
- A Wear OS app is not built yet. Watch controls work through the phone's media
  session.
- Automatic room following by location is not built.
- More on-device testing of the media session, volume provider and Wi-Fi RTT flags is
  still open.

See [PLAN.md](PLAN.md).
