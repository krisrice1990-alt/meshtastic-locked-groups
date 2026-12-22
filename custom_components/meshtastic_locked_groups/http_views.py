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


def _manager(hass: HomeAssistant):
    managers = hass.data.get(DOMAIN, {})
    return next(iter(managers.values()), None)


def _source(request: web.Request) -> str:
    return request.remote or ""


async def _json_body(request: web.Request) -> dict:
    try:
        data = await request.json()
    except (ValueError, json.JSONDecodeError):
        return {}
    return data if isinstance(data, dict) else {}


def _reply(data: dict, status: int = 200) -> web.Response:
    return web.json_response(data, status=status, headers={
        "Cache-Control": "no-store",
        "X-Content-Type-Options": "nosniff",
        "Referrer-Policy": "no-referrer",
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
                                     "Content-Security-Policy":
                                         "default-src 'self'; "
                                         "script-src 'unsafe-inline'; "
                                         "style-src 'unsafe-inline'"})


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
        data = await _json_body(request)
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
