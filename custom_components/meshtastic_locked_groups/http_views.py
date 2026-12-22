"""HTTP views: local setup page + authenticated actions only.

Offline scope: no public endpoints, no apply/recover/reset forms,
nothing for the phone app to connect to.  The setup page shell
holds no data or secrets; the action endpoint requires the Home
Assistant login and re-checks roles server-side on every call.
This is a local management surface for admin/head, not an internet
service: do not expose it through a tunnel.
"""

from __future__ import annotations

import json
import logging

from aiohttp import web
from homeassistant.components.http import HomeAssistantView
from homeassistant.core import HomeAssistant
from homeassistant.exceptions import HomeAssistantError, Unauthorized

from .const import DOMAIN
from .dispatch import async_dispatch
from .setup_page import SETUP_HTML

_LOGGER = logging.getLogger(__name__)
_REGISTERED = f"{DOMAIN}_http_registered"
MAX_BODY_BYTES = 65536


def _manager(hass: HomeAssistant):
    managers = hass.data.get(DOMAIN, {})
    return next(iter(managers.values()), None)


def _source(request: web.Request) -> str:
    return request.remote or ""


async def _json_body(request: web.Request) -> dict | None:
    """Read at most MAX_BODY_BYTES actually off the wire.

    Content-Length alone is not a cap: chunked bodies carry none,
    so stream and stop at the limit instead of request.json()
    buffering whatever arrives.  None = too large."""
    body = bytearray()
    async for chunk in request.content.iter_chunked(8192):
        body.extend(chunk)
        if len(body) > MAX_BODY_BYTES:
            return None
    try:
        data = json.loads(bytes(body) or b"{}")
    except (ValueError, json.JSONDecodeError):
        return {}
    return data if isinstance(data, dict) else {}


def _reply(data: dict, status: int = 200) -> web.Response:
    return web.json_response(data, status=status, headers={
        "Cache-Control": "no-store",
        "X-Content-Type-Options": "nosniff",
        "Referrer-Policy": "no-referrer",
        "X-Frame-Options": "DENY",
        "Content-Security-Policy": "default-src 'none'; "
                                   "frame-ancestors 'none'",
    })


class SetupPageView(HomeAssistantView):
    url = f"/api/{DOMAIN}/setup"
    name = f"api:{DOMAIN}:setup"
    requires_auth = False  # page shell only; data endpoints check auth

    async def get(self, request: web.Request) -> web.Response:
        return web.Response(text=SETUP_HTML, content_type="text/html",
                            headers={"Cache-Control": "no-store",
                                     "X-Content-Type-Options": "nosniff",
                                     "Referrer-Policy": "no-referrer",
                                     "X-Frame-Options": "DENY",
                                     "Content-Security-Policy":
                                         "default-src 'self'; "
                                         "script-src 'unsafe-inline'; "
                                         "style-src 'unsafe-inline'; "
                                         "img-src 'self' data:; "
                                         "object-src 'none'; "
                                         "base-uri 'none'; "
                                         "form-action 'self'; "
                                         "frame-ancestors 'none'"})


class ActionView(HomeAssistantView):
    url = f"/api/{DOMAIN}/action"
    name = f"api:{DOMAIN}:action"
    requires_auth = True

    async def post(self, request: web.Request) -> web.Response:
        manager = _manager(request.app["hass"])
        if manager is None:
            return _reply({"error": "not loaded"}, 503)
        user = request.get("hass_user")
        if user is None:
            return _reply({"error": "unauthorized"}, 401)
        if (request.content_length or 0) > MAX_BODY_BYTES:
            return _reply({"error": "request too large"}, 413)
        data = await _json_body(request)
        if data is None:
            return _reply({"error": "request too large"}, 413)
        try:
            result = await async_dispatch(
                manager, user.id, bool(user.is_admin),
                str(data.get("action", "")), data,
                _source(request))
        except Unauthorized:
            return _reply({"error": "unauthorized"}, 403)
        except HomeAssistantError as err:
            return _reply({"error": str(err)}, 400)
        return _reply(result)


def async_register_http_views(hass: HomeAssistant, manager) -> None:
    if hass.data.get(_REGISTERED):
        return  # views survive reload; they look the manager up per call
    hass.data[_REGISTERED] = True
    for view in (SetupPageView(), ActionView()):
        hass.http.register_view(view)
