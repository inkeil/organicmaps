"""Private GPX files and searchable metadata for the personal map gateway."""

import asyncio
import hashlib
import math
from pathlib import Path
from urllib.parse import quote
from xml.etree import ElementTree as ET

import psycopg2
from aiohttp import web
from botocore.exceptions import BotoCoreError, ClientError

from track_catalog import AlreadyShared, ArchivedTrack, MAX_BYTES


async def storage(operation, *args):
    try:
        return await asyncio.to_thread(operation, *args)
    except (psycopg2.Error, BotoCoreError, ClientError, OSError):
        raise web.HTTPServiceUnavailable(text="Track library storage unavailable") from None


class GpxTree(ET.TreeBuilder):
    def doctype(self, name, pubid, system):
        raise ValueError("DTD is not supported in GPX")


def distance(a, b):
    lat1, lon1 = map(math.radians, a)
    lat2, lon2 = map(math.radians, b)
    hav = (
        math.sin((lat2 - lat1) / 2) ** 2 + math.cos(lat1) * math.cos(lat2) * math.sin((lon2 - lon1) / 2) ** 2
    )
    return 12_742_000 * math.asin(min(1, math.sqrt(hav)))


def describe_gpx(data, fallback):
    root = ET.fromstring(data, parser=ET.XMLParser(target=GpxTree()))
    if root.tag not in (
        "gpx",
        "{http://www.topografix.com/GPX/1/0}gpx",
        "{http://www.topografix.com/GPX/1/1}gpx",
    ):
        raise ValueError("Expected GPX")
    ns = root.tag[:-3]
    title = root.findtext(f"{ns}metadata/{ns}name") or root.findtext(ns + "name")
    names = []
    length = ascent = 0
    first = None
    complete_elevation = True
    lines = []
    for line in root:
        if line.tag == ns + "trk":
            segments = (s.iterfind(ns + "trkpt") for s in line.iterfind(ns + "trkseg"))
        elif line.tag == ns + "rte":
            segments = [line.iterfind(ns + "rtept")]
        else:
            continue
        name = (line.findtext(ns + "name") or "").strip()[:160]
        if name and name not in names and len(names) < 24:
            names.append(name)
        for segment in segments:
            coordinates = []
            previous = previous_ele = None
            for point in segment:
                pos = float(point.get("lat", "nan")), float(point.get("lon", "nan"))
                if not (-90 <= pos[0] <= 90 and -180 <= pos[1] <= 180):
                    raise ValueError("Invalid coordinate")
                raw = point.findtext(ns + "ele")
                elevation = float(raw) if raw else None
                if elevation is not None and not math.isfinite(elevation):
                    raise ValueError("Invalid elevation")
                if previous is not None:
                    length += distance(previous, pos)
                    if previous_ele is None or elevation is None:
                        complete_elevation = False
                    else:
                        ascent += max(0, elevation - previous_ele)
                if first is None:
                    first = pos
                coordinates.append((pos[1], pos[0]))
                previous, previous_ele = pos, elevation
            if len(coordinates) >= 2:
                lines.append(coordinates)
    if not lines:
        raise ValueError("Expected a track or route with at least two connected points")
    title = (title or "").strip() or next(iter(names), None) or Path(fallback).stem.strip() or "GPX"
    title = " ".join(title.split())[:160]
    search = " ".join([title, *names, fallback]).casefold()
    if complete_elevation and ascent >= 2**63:
        raise ValueError("Invalid cumulative elevation")
    meta = (title, search, round(length), round(ascent) if complete_elevation else None, *first)
    return meta, {"type": "MultiLineString", "coordinates": lines}


class TrackLibrary:
    def __init__(self, catalog, authenticate):
        self.catalog = catalog
        self.authenticate = authenticate
        self.uploads = asyncio.Semaphore(2)

    def register(self, app):
        app.router.add_get("/v1/library/tracks", self.search)
        app.router.add_post("/v1/library/tracks", self.upload)
        app.router.add_post("/v1/library/shared-tracks", self.upload_shared)
        path = "/v1/library/tracks/{id:[0-9a-f]{64}}/sharing"
        app.router.add_get(path, self.sharing)
        app.router.add_post(path, self.sharing)
        app.router.add_get("/v1/library/tracks/{id:[0-9a-f]{64}}", self.download)

    def store(self, owner, data, filename, share=False):
        digest = hashlib.sha256(data).hexdigest()
        meta, geometry = describe_gpx(data, filename)
        return self.catalog.save(owner, digest, data, meta, geometry, share=share)

    async def upload(self, request):
        return await self.receive(request, self.authenticate(request))

    async def upload_shared(self, request):
        return await self.receive(request, self.authenticate(request), share=True)

    async def sharing(self, request):
        owner = self.authenticate(request)
        shared = None
        if request.method == "POST":
            try:
                data = await request.json()
            except (ValueError, UnicodeError):
                raise web.HTTPBadRequest() from None
            if not isinstance(data, dict) or set(data) != {"shared"} or type(data["shared"]) is not bool:
                raise web.HTTPBadRequest()
            shared = data["shared"]
        try:
            result = await storage(self.catalog.owner_sharing, owner, request.match_info["id"], shared)
        except AlreadyShared:
            raise web.HTTPConflict(text="another_copy_shared") from None
        if result is None:
            raise web.HTTPNotFound()
        return web.json_response(result, headers={"Cache-Control": "private, no-store"})

    async def receive(self, request, owner, share=False):
        filename = request.query.get("filename", "")
        if len(filename) > 200 or "\0" in filename:
            raise web.HTTPBadRequest()
        async with self.uploads:
            data = bytearray()
            async for chunk in request.content.iter_chunked(64 * 1024):
                if len(data) + len(chunk) > MAX_BYTES:
                    raise web.HTTPRequestEntityTooLarge(
                        max_size=MAX_BYTES, actual_size=len(data) + len(chunk)
                    )
                data.extend(chunk)
            try:
                result = await storage(self.store, owner, bytes(data), filename, share)
            except AlreadyShared:
                raise web.HTTPConflict(text="another_copy_shared") from None
            except ArchivedTrack:
                raise web.HTTPConflict(text="archived_track") from None
            except (ValueError, OverflowError, ET.ParseError, LookupError):
                raise web.HTTPBadRequest(text="Invalid GPX track") from None
        return web.json_response(result)

    async def query(self, owner, args):
        query, offset = args.get("query", ""), args.get("offset", 0)
        near_keys = ("latitude", "longitude", "radius_km")
        if (args.keys() - {"query", "offset", "max_ascent_m", *near_keys}
                or not isinstance(query, str) or len(query) > 160 or "\0" in query
                or type(offset) is not int or not 0 <= offset <= 999999999):
            raise ValueError("Invalid library search")
        near = None
        if any(k in args for k in near_keys):
            near = tuple(args.get(k) for k in near_keys)
            if (any(type(v) not in (int, float) for v in near)
                    or not (-90 <= near[0] <= 90 and -180 <= near[1] <= 180 and 0 < near[2] <= 500)):
                raise ValueError("Invalid radius search")
        ascent = args.get("max_ascent_m")
        if "max_ascent_m" in args and (type(ascent) is not int or not 0 <= ascent <= 1000000):
            raise ValueError("Invalid ascent limit")
        return await storage(self.catalog.find, owner, query, offset, near, ascent)

    async def search(self, request):
        owner = self.authenticate(request)
        params = request.query
        offset = params.get("offset", "0")
        if not offset.isascii() or not offset.isdigit() or len(offset) > 9:
            raise web.HTTPBadRequest()
        try:
            args = {"query": params.get("q", ""), "offset": int(offset)}
            for key in ("latitude", "longitude", "radius_km"):
                if key in params:
                    args[key] = float(params[key])
            if "max_ascent_m" in params:
                args["max_ascent_m"] = int(params["max_ascent_m"])
            result = await self.query(owner, args)
        except ValueError:
            raise web.HTTPBadRequest() from None
        return web.json_response(result, headers={"Cache-Control": "private, no-store"})

    async def download(self, request):
        owner = self.authenticate(request)
        row = await storage(self.catalog.load, owner, request.match_info["id"])
        return gpx_response(row)


def gpx_response(row):
    if row is None:
        raise web.HTTPNotFound()
    title, data = row
    disposition = "attachment; filename*=UTF-8''" + quote(title + ".gpx", safe="")
    return web.Response(
        body=data,
        content_type="application/gpx+xml",
        headers={"Cache-Control": "private, no-store", "Content-Disposition": disposition},
    )
