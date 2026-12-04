"""Private GPX files and searchable metadata for the personal map gateway."""

import asyncio
import hashlib
import math
import sqlite3
from contextlib import closing
from pathlib import Path
from urllib.parse import quote
from xml.etree import ElementTree as ET

from aiohttp import web

MAX_BYTES = 8 * 1024 * 1024
PAGE_SIZE = 12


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
    has_line = False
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
                    has_line = True
                    length += distance(previous, pos)
                    if previous_ele is None or elevation is None:
                        complete_elevation = False
                    else:
                        ascent += max(0, elevation - previous_ele)
                if first is None:
                    first = pos
                previous, previous_ele = pos, elevation
    if not has_line:
        raise ValueError("Expected a track or route with at least two connected points")
    title = (title or "").strip() or next(iter(names), None) or Path(fallback).stem.strip() or "GPX"
    title = " ".join(title.split())[:160]
    search = " ".join([title, *names, fallback]).casefold()
    return title, search, round(length), round(ascent) if complete_elevation else None, *first


class TrackLibrary:
    def __init__(self, state_dir, authenticate):
        self.path = Path(state_dir) / "track-library.sqlite"
        self.authenticate = authenticate
        self.uploads = asyncio.Semaphore(2)
        with closing(sqlite3.connect(self.path)) as db:
            db.execute("""CREATE TABLE IF NOT EXISTS tracks (
                id TEXT PRIMARY KEY, title TEXT NOT NULL, search TEXT NOT NULL, length_m INTEGER NOT NULL,
                ascent_m INTEGER, start_lat REAL NOT NULL, start_lon REAL NOT NULL,
                gpx BLOB NOT NULL)""")

    def register(self, app):
        app.router.add_get("/v1/library/tracks", self.search)
        app.router.add_post("/v1/library/tracks", self.upload)
        app.router.add_get("/v1/library/tracks/{id:[0-9a-f]{64}}", self.download)

    def store(self, data, filename):
        digest = hashlib.sha256(data).hexdigest()
        with closing(sqlite3.connect(self.path)) as db, db:
            row = db.execute("SELECT title FROM tracks WHERE id=?", (digest,)).fetchone()
            if row:
                return {"ok": True, "library_id": digest, "name": row[0], "already_present": True}
            meta = describe_gpx(data, filename)
            saved = (
                db.execute(
                    "INSERT INTO tracks VALUES (?,?,?,?,?,?,?,?) ON CONFLICT(id) DO NOTHING",
                    (digest, *meta, data),
                ).rowcount
                == 1
            )
            title = (
                meta[0]
                if saved
                else db.execute("SELECT title FROM tracks WHERE id=?", (digest,)).fetchone()[0]
            )
        return {"ok": True, "library_id": digest, "name": title, "already_present": not saved}

    async def upload(self, request):
        self.authenticate(request)
        filename = request.query.get("filename", "")
        if len(filename) > 200:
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
                result = await asyncio.to_thread(self.store, bytes(data), filename)
            except (ValueError, OverflowError, ET.ParseError, LookupError):
                raise web.HTTPBadRequest(text="Invalid GPX track") from None
        return web.json_response(result)

    def find(self, query, offset):
        with closing(sqlite3.connect(self.path)) as db:
            db.row_factory = sqlite3.Row
            terms = query.casefold().split()
            conditions = " AND ".join("instr(search, ?) > 0" for _ in terms) or "1"
            rows = db.execute(
                "SELECT id AS library_id,title AS name,length_m,ascent_m,start_lat,start_lon "
                f"FROM tracks WHERE {conditions} ORDER BY rowid DESC LIMIT ? OFFSET ?",
                (*terms, PAGE_SIZE + 1, offset),
            ).fetchall()
        result = {"ok": True, "source": "private_gpx_library", "tracks": [dict(r) for r in rows[:PAGE_SIZE]]}
        if len(rows) > PAGE_SIZE:
            result["next_offset"] = offset + PAGE_SIZE
        return result

    async def query(self, args):
        query, offset = args.get("query", ""), args.get("offset", 0)
        if (
            args.keys() - {"query", "offset"}
            or not isinstance(query, str)
            or len(query) > 160
            or type(offset) is not int
            or not 0 <= offset <= 999999999
        ):
            raise ValueError("Invalid search")
        return await asyncio.to_thread(self.find, query.strip(), offset)

    async def search(self, request):
        self.authenticate(request)
        query, offset = request.query.get("q", "").strip(), request.query.get("offset", "0")
        if not offset.isascii() or not offset.isdigit() or len(offset) > 9:
            raise web.HTTPBadRequest()
        try:
            result = await self.query({"query": query, "offset": int(offset)})
        except ValueError:
            raise web.HTTPBadRequest() from None
        return web.json_response(result, headers={"Cache-Control": "private, no-store"})

    def load(self, digest):
        with closing(sqlite3.connect(self.path)) as db:
            row = db.execute("SELECT title,gpx FROM tracks WHERE id=?", (digest,)).fetchone()
        return row

    async def download(self, request):
        self.authenticate(request)
        row = await asyncio.to_thread(self.load, request.match_info["id"])
        if row is None:
            raise web.HTTPNotFound()
        title, data = row
        disposition = "attachment; filename*=UTF-8''" + quote(title + ".gpx", safe="")
        return web.Response(
            body=data,
            content_type="application/gpx+xml",
            headers={"Cache-Control": "private, no-store", "Content-Disposition": disposition},
        )
