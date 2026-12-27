from __future__ import annotations

import re

from homeassistant.const import Platform

DOMAIN = "fire2mqtt"
SCHEMA_VERSION = 3

DEFAULT_TOPIC_PREFIX = "fire2mqtt"
DEFAULT_IDLE_TIMEOUT = 10  # minutes on launcher before reporting "off"

CONF_DEVICE_ID = "device_id"
CONF_TOPIC_PREFIX = "topic_prefix"
CONF_ENABLED_APPS = "enabled_apps"
CONF_IDLE_TIMEOUT = "idle_timeout"
CONF_STATE_DETECTION_RULES_OVERRIDE = "state_detection_rules_override"
CONF_RELEASE_REPO = "release_repo"
CONF_FIRE_TV_IP = "fire_tv_ip"
# Broker settings collected during ADB provisioning, pushed to the app so the user
# never types credentials on the Fire TV remote.
CONF_BROKER_HOST = "broker_host"
CONF_BROKER_PORT = "broker_port"
CONF_BROKER_USERNAME = "broker_username"
CONF_BROKER_PASSWORD = "broker_password"
CONF_USE_TLS = "use_tls"
# Reconfigure's collapsible section for an optional dedicated broker user. When one is set, its
# username/password are kept in the entry data (under the two keys above) and re-sent on every
# re-provision instead of Home Assistant's own MQTT login.
CONF_CUSTOM_MQTT_USER = "custom_mqtt_user"
# Pairing key for the Fire TV network remote, kept in the entry data once the user has paired.
CONF_REMOTE_TOKEN = "remote_token"

DEFAULT_BROKER_PORT = 1883
DEFAULT_BROKER_PORT_TLS = 8883

# ADB provisioning (optional, one-time): the integration installs the APK, grants
# WRITE_SECURE_SETTINGS, and launches the app so it self-enables its other permissions.
ADB_PORT = 5555
FIRE2MQTT_PACKAGE = "dev.harrypulvirenti.fire2mqtt"
FIRE2MQTT_LAUNCH_COMPONENT = f"{FIRE2MQTT_PACKAGE}/.ui.MainActivity"
# Entry the app accepts broker settings on: only the adb shell may start it. APKs up to 0.9.0
# don't have it and take the settings on FIRE2MQTT_LAUNCH_COMPONENT.
FIRE2MQTT_PROVISION_COMPONENT = f"{FIRE2MQTT_PACKAGE}/.ui.ProvisionActivity"
ADB_KEY_FILENAME = "fire2mqtt_adbkey"

# Launch-intent extra keys — the wire contract for pushing broker config to the app
# (see the APK's data/ProvisioningExtras.kt). All values are sent as strings via
# `am start --es`; the app parses them. Keep both sides in sync.
EXTRA_BROKER_HOST = "broker_host"
EXTRA_BROKER_PORT = "broker_port"
EXTRA_BROKER_USERNAME = "broker_username"
EXTRA_BROKER_PASSWORD = "broker_password"
EXTRA_TOPIC_PREFIX = "topic_prefix"
EXTRA_DEVICE_ID = "device_id"
EXTRA_USE_TLS = "use_tls"
# GitHub releases used by the ADB provisioning path: the .apk asset of the release
# matching the integration version (APK and integration ship in lockstep). The repo
# defaults to upstream; a fork points CONF_RELEASE_REPO at its own repo (integration
# options) to install and update from its releases instead. The API (download) and the
# page URL (update entity) derive from the same repo so the two never disagree.
DEFAULT_RELEASE_REPO = "Harrypulvirenti/Fire2MQTT"
RELEASE_REPO_RE = re.compile(r"^[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+$")


def github_release_api_urls(repo: str = DEFAULT_RELEASE_REPO) -> tuple[str, str]:
    """(latest, by-tag) GitHub API release URLs for *repo*."""
    return (
        f"https://api.github.com/repos/{repo}/releases/latest",
        f"https://api.github.com/repos/{repo}/releases/tags/v{{version}}",
    )


def github_releases_page_url(repo: str = DEFAULT_RELEASE_REPO) -> str:
    """Human browsable releases page for *repo*."""
    return f"https://github.com/{repo}/releases"


GITHUB_LATEST_RELEASE_URL, GITHUB_RELEASE_BY_TAG_URL = github_release_api_urls()
GITHUB_RELEASES_URL = github_releases_page_url()


def resolve_release_repo(entry) -> str:
    """The GitHub repo (owner/name) the APK is fetched from for *entry*.

    Options win over data; anything empty falls back to upstream. Shared by the
    update entity, the re-provision button and the config flow.
    """
    for source in (getattr(entry, "options", None), getattr(entry, "data", None)):
        repo = (source or {}).get(CONF_RELEASE_REPO, "")
        if isinstance(repo, str) and repo.strip():
            return repo.strip()
    return DEFAULT_RELEASE_REPO

TOPIC_STATUS = "{prefix}/{device_id}/status"
TOPIC_STATE_DEVICE = "{prefix}/{device_id}/state/device"
TOPIC_STATE_PLAYBACK = "{prefix}/{device_id}/state/playback"
TOPIC_STATE_APP = "{prefix}/{device_id}/state/app"
TOPIC_STATE_SCREEN = "{prefix}/{device_id}/state/screen"
TOPIC_STATE_VOLUME = "{prefix}/{device_id}/state/volume"
TOPIC_STATE_APPS = "{prefix}/{device_id}/state/apps"
TOPIC_STATE_ARTWORK = "{prefix}/{device_id}/state/artwork"
TOPIC_CMD_LAUNCH = "{prefix}/{device_id}/cmd/launch"
TOPIC_CMD_KEY = "{prefix}/{device_id}/cmd/key"
TOPIC_CMD_VOLUME = "{prefix}/{device_id}/cmd/volume"
TOPIC_CMD_POWER = "{prefix}/{device_id}/cmd/power"
TOPIC_CMD_MEDIA = "{prefix}/{device_id}/cmd/media"

# Foreground packages that mean "sitting on the home screen" — used by the
# media player's idle-timeout logic to report OFF after CONF_IDLE_TIMEOUT.
# Includes the Google TV screensaver ("Ambient Mode"), which takes over the
# foreground after the device has idled on the launcher for a while.
LAUNCHER_PACKAGES = frozenset({
    "com.amazon.tv.launcher",
    "com.amazon.firetv.launcher",
    "com.google.android.apps.tv.launcherx",  # Google TV
    "com.google.android.tvlauncher",  # Android TV (pre-Google TV)
    "com.google.android.apps.tv.dreamx",  # Google TV screensaver
})

# Screensavers (a subset of LAUNCHER_PACKAGES): leaving one is user activity, unlike the
# launcher handing the foreground to it.
SCREENSAVER_PACKAGES = frozenset({
    "com.google.android.apps.tv.dreamx",
})

# HA rejects states longer than 255 chars; cap coerced strings so a buggy or
# malicious MQTT publisher can't blow up entity updates or bloat the recorder.
MAX_PAYLOAD_STR_LENGTH = 255

# Base64 artwork travels on its own topic and is downscaled by the APK
# (512px JPEG q75), so the encoded string stays in the low tens of kB.
MAX_ARTWORK_B64_LENGTH = 600_000

MEDIA_SESSION_STATE_NONE = 0
MEDIA_SESSION_STATE_STOPPED = 1
MEDIA_SESSION_STATE_PAUSED = 2
MEDIA_SESSION_STATE_PLAYING = 3

PLATFORMS = [
    Platform.BINARY_SENSOR,
    Platform.BUTTON,
    Platform.MEDIA_PLAYER,
    Platform.REMOTE,
    Platform.SELECT,
    Platform.SENSOR,
    Platform.UPDATE,
]
