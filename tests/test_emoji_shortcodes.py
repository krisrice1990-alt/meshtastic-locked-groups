"""Emoji shortcodes: same map as the app, round-trip + escape."""
import importlib.util
from pathlib import Path

_path = (Path(__file__).parents[1] / "custom_components"
         / "meshtastic_locked_groups" / "emoji_shortcodes.py")
_spec = importlib.util.spec_from_file_location("emoji_shortcodes", _path)
emoji = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(emoji)


def test_expand_known_alias_unknown_escape():
    assert emoji.expand("hi :smile: :laugh: :heart: :thumbsup: "
                        ":fire: :snow:") == "hi 😀 😂 ❤️ 👍 🔥 ❄️"
    assert emoji.expand(":joy: :+1: :tada:") == "😂 👍 🎉"
    assert emoji.expand(":SMILE:") == "😀"
    assert emoji.expand(":unknown: stays") == ":unknown: stays"
    assert emoji.expand(r"literal \:smile: here") == \
        "literal :smile: here"
    assert emoji.expand("no codes") == "no codes"
    assert emoji.expand("") == ""


def test_encode_round_trip():
    assert emoji.encode("hi 😀 😂 ❤️ 👍 🔥 ❄️") == \
        "hi :smile: :laugh: :heart: :thumbsup: :fire: :snow:"
    assert emoji.encode("🌧️ ⚠️ 🛷") == ":rain: :warning: :sled:"
    # Already-shortcode, escaped, and unknown text pass through.
    assert emoji.encode(r":smile: \:heart: :unknown:") == \
        r":smile: \:heart: :unknown:"
    text = "meet 🏠 :car: \\:fire: :nope:"
    assert emoji.expand(text) == "meet 🏠 🚗 :fire: :nope:"
    assert emoji.encode(emoji.expand(text)) == \
        "meet :home: :car: :fire: :nope:"
