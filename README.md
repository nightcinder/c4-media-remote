# c4-media-remote

C4 Media Remote is an Android app. It puts a Control4 room's media controls on the
phone's normal media player. The controls show on the lock screen, in the notification
shade, and on a paired watch.

The app does not talk to Control4 directly. It sends HTTP or HTTPS commands to the **Media Remote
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
- Hides the media card after 3 idle polls when nothing plays. A failed status poll is
  not an idle poll: the idle streak is unchanged, and an active card stays up and
  shows the connection or certificate error until a poll succeeds, for up to about a
  minute of consecutive failures. After that minute it hides so it stops taking the
  phone's volume keys, even with **Always show controls** on, and stays hidden through
  further failed polls until a poll succeeds or **Stop** / **Start media session**
  resets it. Before that minute, **Always show controls** still shows the card on a
  failed poll unless **Stop** is holding it hidden. The error is also shown in the idle
  notification and in the session metadata (artist), which Android 11+ media controls
  read. The small silent notification stays (you can turn off its "Media remote idle"
  category).
- The phone marks a paused media control inactive after 10 minutes (Android SystemUI
  `PAUSED_MEDIA_TIMEOUT`), which hides it from the lock screen and collapsed quick
  settings. With Media resumption on, the expanded quick settings carousel can still
  list the inactive card. The watch card drops at about the same time (observed; the
  watch media UI is not public). This app has no Media resumption card: Android can
  show a play-only resume card for up to 2 days, but only when the active notification
  is removed or its session is destroyed, not while paused controls are shown. While the
  source stays paused, the app keeps the session paused and keeps polling every 3
  seconds. Playback starting again brings the active card back. **Always show
  controls** does not override this timeout.
- Queues volume changes and sends at most one every 200 ms. A status poll does not
  overwrite a volume change that is still queued, so the slider does not jump back.
- Runs the network custom actions (mute and cycle room) one at a time in tap order, so
  two quick cycle taps alternate rooms and two quick mute taps send mute then unmute.
  Lock room is a local, atomic settings edit, so it runs outside that queue and never
  waits behind a network command. While a room or mute command is in flight, status
  polls do not overwrite its local state, and a poll that started before the command
  cannot revert it. A failed mute or cycle command rolls back its local change and
  shows the error; it is not retried automatically, so tap again.
- Copies the bridge's active room on each poll. A room change from another remote
  shows up in the app.
- **Stop** on the media card stops the service. With [Wake light](#wake-light) on, it
  only hides the card.
- Restarts the service after a reboot or app update, but only when a bridge token is
  set, or Wake light is on with an address and token.

## Rooms and lock

The bridge controls two rooms: **Upstairs** and **Downstairs**.

**Cycle room** switches the active room. **Lock room** stops the app from cycling. The
notification then shows `(locked)`. The lock is one saved setting: the switch in Settings
applies on **Save**, the media action toggles it immediately, and while Settings is open
an outside change replaces an unsaved flip so **Save** cannot write back a stale value.
The active room works the same way.

## Requirements

- Android 11 (API 30) or newer.
- A Control4 controller with the Media Remote Bridge driver.
- The bridge `Server Port` (default 8765) and `Server Token`.
- For encryption, a bridge driver with a `TLS Port` property (default 8767). See
  [Encryption](#encryption).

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
3. Pick the active room. Turn on **Always show controls** or **Lock room** if you want
   them.
4. Tap **Save**.
5. Tap **Test connection**. The app shows the bridge version and the active room.
6. On the home Wi-Fi, tap **This Wi-Fi is home**. See [Home network](#home-network).
7. If the server has a TLS port, pin its certificate. See [Encryption](#encryption).
8. Tap **Start media session**.

The app stores the addresses, ports, certificate fingerprints, room and switches in
DataStore. It stores the tokens in EncryptedSharedPreferences.

## Home network

Without a pinned certificate (see [Encryption](#encryption)) the app uses plain HTTP,
so anyone who receives a request can read the token in it. Connect the phone to the
home Wi-Fi and tap **This Wi-Fi is home** once. From then on the app sends the two
tokens and the next alarm, and fetches certificates, only on that Wi-Fi. Anywhere
else, also on mobile data, it sends nothing and does not poll. **Test connection**
follows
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
- Pinned certificates on both servers fix both. See [Encryption](#encryption).
- A VPN does not count as home. With the phone on the home Wi-Fi, the app talks to the
  servers over that Wi-Fi, not through the VPN. A VPN that blocks this stops the app
  from reaching them.

### Encryption

The app can use HTTPS for each server, with that server's own certificate pinned. The
server needs a TLS port:

| Server | Plain port (app default) | TLS port |
|---|---|---|
| Media Remote Bridge | 8765 | 8767 |
| Wake light | 8733 | 8734 |

The app never changes a port. To pin a server, on the home Wi-Fi:

1. Enter the server address and the **TLS port** in the port field.
2. Tap **Get certificate**. The app makes the TLS handshake only. It sends no request
   and no token, and shows the SHA-256 fingerprint of the server's certificate.
3. Compare it with the true one. For the bridge that is the `TLS Fingerprint` property
   in Composer. For the wake light it is on the server's status page. It is the value
   that `openssl x509 -fingerprint -sha256` shows.
4. Tap **Trust** if they match. This saves the fingerprint, the address and the port
   together. It does not save the token: **Save** does that.

Nothing is trusted before you tap **Trust**. With a pin:

- The app uses HTTPS and accepts only that certificate. It ignores the expiry date and
  the host name, because the pin replaces both.
- The app never falls back to HTTP and follows no redirect.
- Any other certificate is refused before the app sends a request. **Test connection**,
  the media card and the wake light line then say "certificate changed". The same
  happens if you change the address or port to another server. If the server really
  has a new certificate, do the four steps again.

To go back to plain HTTP, first enter the plain port and tap **Save**, then tap
**Remove certificate**. In the other order the app sends the token unencrypted to the
TLS port until you save.

## Wake light

The app tells a server on the home network when the phone's next alarm is, so the
server can start a wake-up light before it. The bridge is not needed for this.

Setup:

1. In the app, under **Wake light**, turn on **Send next alarm**.
2. Enter the server address, port (default 8733, TLS 8734) and token.
3. Tap **Save**. The line below the fields shows the next alarm, the app that set it
   (or `unknown app`), and the result of the last send with its time.
4. To encrypt it, pin the server's certificate. See [Encryption](#encryption).

What is sent: `POST http://<address>:<port>/alarm`, or `https://` with a pinned
certificate, with the headers
`X-Arrival-Token: <token>` and `Content-Type: application/json`, and this body:

```
{"next_alarm_ms": <long or null>, "package": <string or null>, "sent_at_ms": <long>}
```

`next_alarm_ms` and `package` are both null when no alarm is set. Android reports only
one next alarm, from any app. The app sends it as it is, and the server decides which
alarms count. The manifest query makes visible only apps that handle `SHOW_ALARMS`;
if another app sets the alarm, its owner stays unknown and `package` is null.

It sends when the service starts, when the next alarm, the time or the time zone
changes, when the default network changes, when a Wi-Fi network connects, when you tap
**Save**, and every 6 hours.
The server's answer decides what happens next:

| Answer | The app |
|---|---|
| 200 | Is done. |
| 403 | Sends nothing more until you tap **Save**, the phone's default network changes, or the service restarts. |
| 400 | Waits for the next of the events above. |
| A certificate other than the pinned one | Sends nothing, shows "Certificate changed", and retries like the row below. |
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

Every call uses the header `Authorization: Bearer <token>`. Traffic is HTTPS with a
pinned certificate, and plain HTTP without one. See [Encryption](#encryption).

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
section, **Test connection** and **Start media session**. Each of the two servers has
**Get certificate**, **Trust** and **Remove certificate**.

The diagnostics screen lists nearby Wi-Fi access points. It shows whether the phone
has WifiRttManager, and whether each access point is an 802.11mc or 802.11az responder.
This screen is groundwork for room detection by location. The app does not use it yet.

## Build and install

Open the project in Android Studio, or use Gradle from a terminal. You need JDK 17 or
newer and the Android SDK with API 37.1.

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

The app id is `com.nightcinder.c4mediaremote`. The version is 0.3.2.

For debugging, `MediaRemoteService` has a `USE_STUB_CONTROLLER` switch. When it is
true, the app sends every bridge call to `StubControllerClient` instead of the network.
Wake light is not affected. Keep it false for real use.

## Current state

- Working: HTTP client, now-playing, volume, mute, room cycle and lock, polling and
  auto-hide.
- JVM unit tests cover the Wake light payload, send and retry logic, the home network
  check, room-lock settings, certificate pinning against local TLS servers, custom
  action serialization and stale-poll handling (`./gradlew testDebugUnitTest`; the
  pinning tests also need `openssl`). There are no device tests. CI
  (`.github/workflows/ci.yml`) runs the unit tests, Android lint and a debug build on
  every pull request and push to main. It also scans for secrets (betterleaks) and for
  private addresses and home paths (`python3 tools/check_public.py`), and on main it
  sends the Gradle dependencies to GitHub for Dependabot alerts.
- Cleartext HTTP is still allowed for all hosts in `network_security_config.xml`,
  because a server without a pin uses it. The controller address is a user-entered
  local IP, and the network security config cannot match IP ranges. The bridge driver
  in `Control4-Drivers` (0.4.4) has only plain HTTP on `Server Port`, with no TLS port
  yet, so requiring HTTPS would break configured LAN bridges. Once the bridge and wake
  light have TLS ports, the app can require a pinned certificate for both and turn
  cleartext off.
- Without a pin, a token can be read on the home network, and on other networks until
  the [home network](#home-network) is saved.
- A Wear OS app is not built yet. Watch controls work through the phone's media
  session.
- Automatic room following by location is not built.
- More on-device testing of the media session, volume provider and Wi-Fi RTT flags is
  still open.

See [PLAN.md](PLAN.md).
