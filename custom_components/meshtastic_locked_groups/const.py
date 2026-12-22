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
CONF_WEB_SETUP_ENABLED = "web_setup_enabled"
CONF_WEB_REMOTE_ACCESS = "web_remote_access"
DEFAULT_PLAIN_CHANNEL_RELAY = True
# Web setup page: on by default, local network only by
# default.  Turning it off never affects app setup over mesh.
DEFAULT_WEB_SETUP_ENABLED = True
DEFAULT_WEB_REMOTE_ACCESS = False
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

# Fired when a head/user asks to delete a body/chat and when the
# admin decides.  Ids and kind only: no names, no message content.
EVENT_DELETE_REQUEST = f"{DOMAIN}_delete_request"

STORAGE_VERSION = 1

# Catch-up paging caps.  A public catch_up reply is signed, sealed,
# then split into MPA1 control frames of CONTROL_FRAME_PAYLOAD_BYTES
# sealed bytes each, so both caps bind: the frame cap is the tighter
# one (24 * 72 = 1728 sealed bytes) and paging accounts for the
# signature + seal overhead inside that budget.
CONTROL_FRAME_PAYLOAD_BYTES = 72
CATCHUP_MAX_SEALED_REPLY_BYTES = 4096
CATCHUP_MAX_CONTROL_FRAMES = 24
CATCHUP_MAX_MESSAGES_PER_PAGE = 20
CATCHUP_RATE_LIMIT = 6          # pages per window, per account+group
CATCHUP_RATE_WINDOW_SECONDS = 60
# Restricted catch-up reply rides one signed group downlink message:
# the whole MLGCATCHR1:<json> text fits the 608-byte locked cap, so
# at most 16 downlink frames.
CATCHUP_RESTRICTED_MAX_TEXT_BYTES = 608

# Periodic timers registered in async_setup_entry (not only on mesh
# events / state saves), cancelled on unload.
SAFETY_TIMER_INTERVAL_SECONDS = 60
OUTBOX_RETRY_INTERVAL_SECONDS = 30

# Plain SOS repeats from one sender coalesce inside this window:
# first files/notifies/relays, repeats drop.
SOS_COALESCE_SECONDS = 60
