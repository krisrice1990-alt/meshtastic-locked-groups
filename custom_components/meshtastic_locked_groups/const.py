"""Constants for Meshtastic Locked Groups."""

from __future__ import annotations

DOMAIN = "meshtastic_locked_groups"

CONF_GATEWAY_NODE_ID = "gateway_node_id"
CONF_TRANSPORT_CHANNEL = "transport_channel"
CONF_TRANSPORT_CHANNELS = "transport_channels"
CONF_PUBLIC_CHANNEL = "public_channel"
CONF_EMERGENCY_CHANNEL = "emergency_channel"
CONF_AUTHORIZED_EMERGENCY_NODES = "authorized_emergency_nodes"
CONF_HISTORY_SIZE = "history_size"
CONF_FALLBACK_CHANNELS = "fallback_channels"
CONF_PLAIN_CHANNEL_RELAY = "plain_channel_relay"
DEFAULT_PLAIN_CHANNEL_RELAY = True
DEFAULT_TRANSPORT_CHANNEL = 1
# Locked groups may be assigned to any of these private transport
# slots (several groups share one slot; another set uses another).
# Default is the single slot 1 until the admin adds more slots here
# AND sets those channels up on the gateway/member radios by hand.
DEFAULT_TRANSPORT_CHANNELS = [1]
DEFAULT_PUBLIC_CHANNEL = 0
DEFAULT_EMERGENCY_CHANNEL = 0  # shares the public slot by default
DEFAULT_HISTORY_SIZE = 500
# Spare gateway slots.  Plain (non-locked) text heard on any slot is
# filed to that channel and relayed back on the SAME slot (slot 7 =
# the eighth channel), so regular Meshtastic app users and our app
# see it in that channel chat.  Public slot plain is filed public/
# emergency and not relayed back (mesh already broadcast it).
DEFAULT_FALLBACK_CHANNELS = [2, 3, 4, 5, 6, 7]

# Upstream meshtastic/home-assistant hooks this integration sits on.
UPSTREAM_TEXT_EVENT = "meshtastic_api_text_message"
UPSTREAM_SEND_SERVICE = ("meshtastic", "send_text")

# Fired for accepted messages.  Carries ids only, never message text or
# group names, so an event listener learns nothing about locked content.
EVENT_MESSAGE = f"{DOMAIN}_message"

STORAGE_VERSION = 1
