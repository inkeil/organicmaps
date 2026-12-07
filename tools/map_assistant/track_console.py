"""Administrator-only browser interface for the track catalogue."""

import hmac
from pathlib import Path

from aiohttp import web

from track_catalog import AlreadyShared, ArchivedTrack, PRIMARY_OWNER
from track_library import gpx_response, storage

ASSETS = Path(__file__).with_name("console")
BASE = "/admin/tracks"
HEADERS = {"Cache-Control": "no-store", "Referrer-Policy": "no-referrer",
           "X-Content-Type-Options": "nosniff", "X-Frame-Options": "DENY",
           "Content-Security-Policy": "default-src 'none'; script-src 'self'; style-src 'self'; "
                                      "connect-src 'self'; base-uri 'none'; form-action 'none'; frame-ancestors 'none'"}


def register(app, library, token):
    if not token:
        return
    if len(token) < 32:
        raise ValueError("MAP_LIBRARY_ADMIN_TOKEN requires at least 32 characters")
    catalog = library.catalog
    expected = ("Bearer " + token).encode()

    def authenticate(req):
        if not hmac.compare_digest(req.headers.get("Authorization", "").encode(), expected):
            raise web.HTTPUnauthorized(headers=HEADERS)

    async def page(req):
        return web.FileResponse(ASSETS / "index.html", headers=HEADERS)

    async def asset(req):
        return web.FileResponse(ASSETS / req.match_info["file"], headers=HEADERS)

    async def listing(req):
        authenticate(req)
        query = req.query.get("q", "")
        view = req.query.get("view", "active")
        offset = req.query.get("offset", "0")
        if (len(query) > 160 or "\0" in query or view not in ("active", "shared", "private", "archived")
                or not offset.isascii() or not offset.isdigit() or len(offset) > 9):
            raise web.HTTPBadRequest()
        data = await storage(catalog.admin_list, query, view, int(offset))
        return web.json_response(data, headers=HEADERS)

    async def upload(req):
        authenticate(req)
        return await library.receive(req, PRIMARY_OWNER)

    async def edit(req):
        authenticate(req)
        try:
            data = await req.json()
        except (UnicodeError, ValueError):
            raise web.HTTPBadRequest() from None
        if not isinstance(data, dict) or data.get("action") not in ("rename", "share", "unshare", "archive", "restore"):
            raise web.HTTPBadRequest()
        action, name = data["action"], None
        if action == "rename":
            name = data.get("name")
            if not isinstance(name, str) or not name.strip() or len(name) > 160 or "\0" in name:
                raise web.HTTPBadRequest()
            name = " ".join(name.split())
        try:
            found = await storage(catalog.admin_edit, int(req.match_info["id"]), action, name)
        except AlreadyShared:
            raise web.HTTPConflict(text="another_copy_shared") from None
        except ArchivedTrack:
            raise web.HTTPConflict(text="archived_track") from None
        if not found:
            raise web.HTTPNotFound()
        return web.json_response({"ok": True}, headers=HEADERS)

    async def download(req):
        authenticate(req)
        return gpx_response(await storage(catalog.admin_download, int(req.match_info["id"])))

    async def shape(req):
        authenticate(req)
        geometry = await storage(catalog.admin_shape, int(req.match_info["id"]))
        if geometry is None:
            raise web.HTTPNotFound()
        return web.json_response(geometry, headers=HEADERS)

    app.router.add_get(BASE, page)
    app.router.add_get(BASE + "/", page)
    app.router.add_get(BASE + "/{file:console\\.js|console\\.css}", asset)
    collection = BASE + "/api/tracks"
    item = collection + "/{id:[1-9][0-9]{0,18}}"
    app.router.add_get(collection, listing)
    app.router.add_post(collection, upload)
    app.router.add_patch(item, edit)
    app.router.add_get(item + "/gpx", download)
    app.router.add_get(item + "/shape", shape)
