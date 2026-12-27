# Fire2MQTT — MQTT Schema v2

This document is the canonical contract between the Fire TV APK and the Home Assistant integration.
**Breaking changes bump `schema_version` in the `state/device` payload and require a coordinated APK + integration release.**

`schema_version` 2 added the retained `state/apps` topic (installed-app inventory). It is
additive — an older integration ignores it — but the version bump nudges users to update both halves.
`schema_version` 3 adds the retained `state/artwork` topic (downscaled track artwork), also additive.

## Topic structure

```
fire2mqtt/<device_id>/<direction>/<subject>
```

- `<device_id>` — slug set in the APK settings and the HA config entry (e.g. `living_room_fire_tv`)
- Topic prefix defaults to `fire2mqtt` but is configurable in both APK and HA

---

## State topics (APK → HA, all retained)

### `fire2mqtt/<device_id>/status`
LWT (Last Will and Testament) — published by broker when APK disconnects ungracefully.

| Payload | Meaning |
|---------|---------|
| `online` | APK connected, publishing |
| `offline` | APK disconnected or broker LWT fired |

---

### `fire2mqtt/<device_id>/state/device`
Published once on connect. Contains static device metadata.

```json
{
  "model": "Fire TV Stick 4K Max",
  "fire_os": "8.2.2.1",
  "ip": "192.168.1.50",
  "mac": "a4:c3:f0:xx:xx:xx",
  "schema_version": 3,
  "app_version": "0.2.0-beta5",
  "app_version_code": 2
}
```

`app_version` / `app_version_code` are the APK's own `versionName` / `versionCode`; HA's update
entity compares them against the integration's release version to offer an ADB-pushed update.

---

### `fire2mqtt/<device_id>/state/playback`
Published on every MediaSession callback. `media_session_state` intentionally mirrors
`python-androidtv`'s convention for upstream compatibility.

```json
{
  "media_session_state": 3,
  "app": "com.crunchyroll.crunchyroid",
  "title": "Demon Slayer S04E01",
  "artist": null,
  "album": null,
  "duration_ms": 1380000,
  "position_ms": 240000,
  "audio_state": "playing",
  "actions": 823,
  "ts": 1747000000000
}
```

| Field | Type | Description |
|-------|------|-------------|
| `media_session_state` | int | Android PlaybackState (see table below) |
| `app` | string | Package name of the active media session owner |
| `title` | string\|null | Track / episode title, or null when nothing is playing |
| `artist` | string\|null | Artist name, or null |
| `album` | string\|null | Album name, or null |
| `duration_ms` | int\|null | Total duration in milliseconds, or null |
| `position_ms` | int\|null | Playback position in milliseconds at the moment of `ts` (HA extrapolates from there while playing), or null |
| `audio_state` | string\|null | `"playing"`/`"idle"` from active audio playback, independent of MediaSession (catches apps that publish no session, e.g. F1 TV). null when unknown |
| `actions` | int\|null | The session's Android `PlaybackState.getActions()` bitmask (e.g. `16` = skip to previous, `32` = skip to next). HA hides next/previous when the bits are absent. Omitted when there's no session or by APKs older than 0.7 |
| `ts` | int | Unix epoch milliseconds when the APK emitted this payload |

| `media_session_state` | Meaning |
|-----------------------|---------|
| `0` | None / unknown |
| `1` | Stopped |
| `2` | Paused |
| `3` | Playing (also buffering, seeking) |

---

### `fire2mqtt/<device_id>/state/app`
Published when the foreground app changes (polled at 1s via UsageStatsManager).

```json
{
  "package": "com.crunchyroll.crunchyroid",
  "name": "Crunchyroll",
  "ts": 1747000000000
}
```

---

### `fire2mqtt/<device_id>/state/apps`
Published once on connect (since `schema_version` 2). The launchable packages installed on
the device, so the integration can offer only the apps that are actually present. A service
restart re-publishes after an install/uninstall.

```json
{
  "packages": [
    "com.netflix.ninja",
    "com.amazon.avod.thirdpartyclient",
    "org.jellyfin.androidtv"
  ],
  "ts": 1747000000000
}
```

| Field | Type | Description |
|-------|------|-------------|
| `packages` | string[] | Package names of every launchable (`LAUNCHER` or `LEANBACK_LAUNCHER`) app, excluding Fire2MQTT itself |
| `ts` | int | Unix epoch milliseconds when the APK emitted this payload |

---

### `fire2mqtt/<device_id>/state/artwork`
Published whenever the artwork for what's on screen changes (since `schema_version` 3). The APK
walks the user-configurable fallback order of seven sources — by default the three bitmap metadata
keys (track art → album art → display icon), then their URI companions (http(s) downloads and
content-resolver reads, since 0.12.0), and finally the launcher icon (the session app's, or the
foreground app's when no session exists, since 0.13.0) — downscales to 512 px JPEG and
base64-encodes the result. The integration serves it as the media player's entity picture.
Retained; identical hashes are never republished, and the first empty result is skipped so a
service restart does not clobber good art. Apps with no media session at all (live TV through
audio focus only) re-resolve when the foreground app changes, so their icon still shows.

```json
{
  "mime": "image/jpeg",
  "data_b64": "/9j/4AAQSkZJRgABAQ...",
  "hash": "ab12cd34ef567890",
  "ts": 1747000000000
}
```

---

### `fire2mqtt/<device_id>/state/metadata_debug`
Diagnostic dump (since 0.11.0) of everything the primary media session's metadata carries about
artwork, published whenever that content changes. The integration does **not** subscribe to it —
it exists so a human can watch what a session exposes (Developer Tools → MQTT → Listen to topic)
when an app shows no artwork. `bitmaps` gives the dimensions of whichever of the three bitmap
keys are present (not the bytes — that would bloat the topic); `uris` gives the string value of
whichever URI keys are present; `keys` is the session's full `keySet()`, so an app that carries
neither kind of artwork is visible at a glance. Retained; identical content is never republished.
Additive — no `schema_version` bump, since no integration consumes it.

```json
{
  "session": "org.smarttube.stable",
  "keys": [
    "android.media.metadata.ARTIST",
    "android.media.metadata.DISPLAY_SUBTITLE",
    "android.media.metadata.DISPLAY_TITLE",
    "android.media.metadata.DURATION",
    "android.media.metadata.TITLE"
  ],
  "bitmaps": {
    "DISPLAY_ICON": "512x512"
  },
  "uris": {
    "ART_URI": "https://i.example.com/thumb.jpg"
  },
  "ts": 1747000000000
}
```

---

### `fire2mqtt/<device_id>/state/screen`
Published on `ACTION_SCREEN_ON` / `ACTION_SCREEN_OFF` / `ACTION_DREAMING_STARTED` / `ACTION_DREAMING_STOPPED` system broadcasts.

```json
{
  "on": true,
  "dreaming": false,
  "ts": 1747000000000
}
```

- `dreaming` (optional, default `false`): the screensaver is up. `on` stays `true` while it runs. On Fire TV the screensaver doesn't change `state/app`, so this is the only signal that it started or ended. Added in 0.8.0; older APKs omit it.

---

### `fire2mqtt/<device_id>/state/volume`
Published when stream volume or mute state changes.

```json
{
  "level": 8,
  "max": 15,
  "mute": false,
  "ts": 1747000000000
}
```

---

## Command topics (HA → APK)

### `fire2mqtt/<device_id>/cmd/launch`
Payload: Android package name (or curated app key as a convenience alias).

```
com.crunchyroll.crunchyroid
```

### `fire2mqtt/<device_id>/cmd/key`
Payload: Android KeyEvent name (uppercase string).

Common values: `HOME`, `BACK`, `MENU`, `DPAD_UP`, `DPAD_DOWN`, `DPAD_LEFT`, `DPAD_RIGHT`,
`DPAD_CENTER`, `MEDIA_PLAY_PAUSE`, `MEDIA_PLAY`, `MEDIA_PAUSE`, `MEDIA_STOP`,
`MEDIA_NEXT`, `MEDIA_PREVIOUS`, `VOLUME_UP`, `VOLUME_DOWN`, `MUTE`.

### `fire2mqtt/<device_id>/cmd/volume`
```json
{ "action": "set", "level": 10 }
{ "action": "up" }
{ "action": "down" }
{ "action": "mute" }
{ "action": "unmute" }
```

### `fire2mqtt/<device_id>/cmd/power`
```
sleep
wake
```

- `sleep` locks the screen through the accessibility service, so it needs Android 9+ (Fire OS 7+) with the service bound. It does nothing on Fire OS 6.7, which refuses the service.
- `wake` takes a screen wake lock (`ACQUIRE_CAUSES_WAKEUP`), meant to wake the stick and end the screensaver. Not yet confirmed on hardware. It can't turn the TV on unless the TV follows the stick over HDMI-CEC.
- `cmd/launch` and `cmd/key HOME` take the same wake lock first, so the app should open in front of the screensaver rather than behind it (also awaiting confirmation on hardware).

### `fire2mqtt/<device_id>/cmd/media`
```
play | pause | play_pause | next | prev | stop
```
