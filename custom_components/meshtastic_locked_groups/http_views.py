"""HTTP views: setup page + public forms + authenticated actions.

Public endpoints (apply / recover / reset) are rate-limited, carry the
offline bot check, and answer generically so they never confirm
whether an account exists.  The action endpoint requires the Home
Assistant login and re-checks roles server-side on every call.  When
the tunnel exposes this integration, only these paths should pass;
Home Assistant's own screens stay unreachable from outside.
"""

from __future__ import annotations

import json
import logging

from aiohttp import web
from homeassistant.components.http import HomeAssistantView
from homeassistant.core import HomeAssistant
from homeassistant.exceptions import HomeAssistantError, Unauthorized

from . import access as access_mod
from .const import DOMAIN
from .dispatch import async_dispatch
from .setup_page import SETUP_HTML

_LOGGER = logging.getLogger(__name__)
_REGISTERED = f"{DOMAIN}_http_registered"


def _manager(hass: HomeAssistant):
    managers = hass.data.get(DOMAIN, {})
    return next(iter(managers.values()), None)


def _source(request: web.Request, trust_proxy: bool = False) -> str:
    # X-Forwarded-For is spoofable by anyone who can reach HA
    # directly; trust it only when the admin configured a trusted
    # proxy/tunnel as the sole path in (trust_proxy option).
    if trust_proxy:
        forwarded = request.headers.get("X-Forwarded-For", "")
        if forwarded:
            return forwarded.split(",")[0].strip()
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


class FormTokenView(HomeAssistantView):
    url = f"/api/{DOMAIN}/form_token"
    name = f"api:{DOMAIN}:form_token"
    requires_auth = False

    async def get(self, request: web.Request) -> web.Response:
        manager = _manager(request.app["hass"])
        if manager is None:
            return _reply({"error": "not loaded"}, 503)
        return _reply({"token": manager.access.issue_form_token()})


class PublicFormView(HomeAssistantView):
    """apply / recover / reset_password, distinguished by path."""

    url = f"/api/{DOMAIN}/apply"
    extra_urls = [f"/api/{DOMAIN}/recover", f"/api/{DOMAIN}/reset_password"]
    name = f"api:{DOMAIN}:public_form"
    requires_auth = False

    async def post(self, request: web.Request) -> web.Response:
        manager = _manager(request.app["hass"])
        if manager is None:
            return _reply({"error": "not loaded"}, 503)
        source = _source(request, bool(getattr(manager, "trust_proxy", False)))
        data = await _json_body(request)
        path = request.path.rsplit("/", 1)[-1]
        if not manager.limiter.allow(f"public:{path}:{source}", 5, 3600):
            return _reply({"message": access_mod.GENERIC_RECOVERY}, 429)
        if path in ("apply", "recover") and not manager.access.check_form_token(
                str(data.get("form_token", "")), str(data.get("website", ""))):
            generic = (access_mod.GENERIC_APPLICATION if path == "apply"
                       else access_mod.GENERIC_RECOVERY)
            return _reply({"message": generic})
        try:
            if path == "apply":
                message = await manager.async_submit_application(data, source)
                return _reply({"message": message})
            if path == "recover":
                identifier = str(data.get("identifier", ""))
                if not manager.limiter.allow(
                        f"recover:{access_mod.normalize_lookup(identifier)}",
                        3, 3600):
                    return _reply({"message": access_mod.GENERIC_RECOVERY})
                if data.get("kind") == "username":
                    message = await manager.async_request_username(
                        identifier, source)
                else:
                    message = await manager.async_request_password_reset(
                        identifier, source)
                return _reply({"message": message})
            result = await manager.async_reset_password(
                str(data.get("token", "")), str(data.get("new_password", "")),
                source)
            return _reply(result)
        except HomeAssistantError as err:
            return _reply({"error": str(err)}, 400)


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
                _source(request, bool(getattr(manager, "trust_proxy", False))))
        except Unauthorized:
            return _reply({"error": "unauthorized"}, 403)
        except HomeAssistantError as err:
            return _reply({"error": str(err)}, 400)
        return _reply(result)


def async_register_http_views(hass: HomeAssistant, manager) -> None:
    if hass.data.get(_REGISTERED):
        return  # views survive reload; they look the manager up per call
    hass.data[_REGISTERED] = True
    for view in (SetupPageView(), FormTokenView(), PublicFormView(),
                 ActionView()):
        hass.http.register_view(view)
