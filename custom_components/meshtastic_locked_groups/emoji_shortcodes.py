"""Emoji shortcodes. Pure Python: no Home Assistant imports.

Wire and history carry the short form (:smile:); screens expand
it back to the emoji. Same map as the app (Logic.java
EMOJI_SHORTCODES). Unknown codes stay text; \\:smile: is a
literal :smile: on screen.
"""

from __future__ import annotations

import re

SHORTCODES: dict[str, str] = {
    "smile": "😀", "laugh": "😂", "slight": "🙂", "cry": "😢",
    "wow": "😮", "thumbsup": "👍", "thumbsdown": "👎",
    "heart": "❤️", "fire": "🔥", "party": "🎉", "pray": "🙏",
    "wave": "👋", "check": "✅", "cross": "❌", "warning": "⚠️",
    "pin": "📍", "home": "🏠", "car": "🚗", "sled": "🛷",
    "fish": "🐟", "deer": "🦌", "rain": "🌧️", "snow": "❄️",
    "sun": "☀️",
    # Aliases people already know; encode uses canonical names.
    "joy": "😂", "+1": "👍", "-1": "👎", "tada": "🎉",
    "snowflake": "❄️",
}

_CANONICAL: dict[str, str] = {}
for _name, _emoji in SHORTCODES.items():
    _CANONICAL.setdefault(_emoji, _name)

_CODE = re.compile(r"(\\?):([A-Za-z0-9_+-]+):")


def expand(text: str) -> str:
    """Screen form: :smile: -> emoji, \\:smile: -> literal,
    :unknown: stays exactly as typed."""
    if not text or ":" not in text:
        return text or ""

    def sub(match: re.Match) -> str:
        emoji = SHORTCODES.get(match.group(2).lower())
        if emoji is None:
            return match.group(0)
        if match.group(1):
            return match.group(0)[1:]
        return emoji

    return _CODE.sub(sub, text)


def encode(text: str) -> str:
    """Wire form: known emoji -> :shortcode:. Escaped shortcodes
    and unknown codes pass through untouched."""
    if not text:
        return text or ""
    out = text
    # Longest emoji first so ❤️/🌧️/⚠️ win over their base.
    for emoji in sorted(_CANONICAL, key=len, reverse=True):
        out = out.replace(emoji, f":{_CANONICAL[emoji]}:")
    return out
