"""Constants for Meshtastic Locked Groups."""

from __future__ import annotations

DOMAIN = "meshtastic_locked_groups"

CONF_GATEWAY_NODE_ID = "gateway_node_id"
CONF_TRANSPORT_CHANNEL = "transport_channel"
CONF_PUBLIC_CHANNEL = "public_channel"
CONF_EMERGENCY_CHANNEL = "emergency_channel"
CONF_AUTHORIZED_EMERGENCY_NODES = "authorized_emergency_nodes"
CONF_HISTORY_SIZE = "history_size"
CONF_FALLBACK_CHANNELS = "fallback_channels"
CONF_NOTIFY_SERVICE = "notify_service"
CONF_PUBLIC_BASE_URL = "public_base_url"
# Only trust X-Forwarded-For when a trusted proxy/tunnel is
# the sole path in and sets it; default ignore (spoofable).
CONF_TRUST_PROXY = "trust_proxy"
# Force every locked chat message back out over the mesh, ignoring
# presence check-ins.  Default off: relay only when a member other
# than the sender has not checked in fresh (they may be field-only).
CONF_ALWAYS_RELAY = "always_relay"

# Presence: app checks in every 2 min while logged in; a check-in
# counts fresh for 5 min (two missed check-ins of slack for a slow
# connection).  Server clock only; presence is memory-only, so an
# HA restart means unknown = relay, the safe side.
PRESENCE_CHECK_IN_SECONDS = 120
PRESENCE_FRESH_SECONDS = 300

DEFAULT_TRANSPORT_CHANNEL = 1
DEFAULT_PUBLIC_CHANNEL = 0
DEFAULT_EMERGENCY_CHANNEL = 0  # shares the public slot by default
DEFAULT_HISTORY_SIZE = 500
# Every spare gateway slot is a public fallback, set to a common public
# channel name on the default key, so a member of the public with a
# stock device/app on the wrong channel by mistake is still picked up
# into public chat.  Slot 0 is the standard public channel itself.
DEFAULT_FALLBACK_CHANNELS = [2, 3, 4, 5, 6, 7]

# Upstream meshtastic/home-assistant hooks this integration sits on.
UPSTREAM_TEXT_EVENT = "meshtastic_api_text_message"
UPSTREAM_SEND_SERVICE = ("meshtastic", "send_text")

# Fired for accepted messages.  Carries ids only, never message text or
# group names, so an event listener learns nothing about locked content.
EVENT_MESSAGE = f"{DOMAIN}_message"

STORAGE_VERSION = 1
