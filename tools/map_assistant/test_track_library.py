import asyncio
import hashlib
import io
import os
import sqlite3
from contextlib import closing
import json
import tempfile
import unittest
import uuid
from pathlib import Path
from unittest.mock import AsyncMock, patch

import boto3
import psycopg2
from psycopg2.extensions import make_dsn

from aiohttp import web
from aiohttp.test_utils import TestClient, TestServer
from server import Gateway
import track_console
from library_admin import migrate
from track_catalog import MAX_BYTES, PRIMARY_OWNER, TrackCatalog

TEST_DSN = os.getenv("MAP_TEST_POSTGRES_DSN")

GPX = """<gpx xmlns="http://www.topografix.com/GPX/1/1" version="1.1" creator="test">
<metadata><name>秦岭环线</name></metadata>
<trk><name>North Ridge</name><trkseg><trkpt lat="34" lon="108"><ele>1100</ele></trkpt>
<trkpt lat="34.01" lon="108"><ele>1150</ele></trkpt></trkseg>
<trkseg><trkpt lat="44" lon="110"><ele>2000</ele></trkpt>
<trkpt lat="44.01" lon="110"><ele>1990</ele></trkpt></trkseg></trk></gpx>""".encode()


@unittest.skipUnless(TEST_DSN, "Set MAP_TEST_POSTGRES_DSN to a disposable PostGIS database with pg_trgm")
class TrackLibraryTests(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.dir = Path(tmp.name)
        from moto import mock_aws

        aws = mock_aws()
        aws.start()
        self.addCleanup(aws.stop)
        s3 = boto3.client("s3", region_name="us-east-1")
        s3.create_bucket(Bucket="private-test-gpx")
        # The caller-supplied database can be shared. Only remove this test's unique schema.
        schema = "library_test_" + uuid.uuid4().hex
        with closing(psycopg2.connect(TEST_DSN)) as db, db, db.cursor() as cur:
            cur.execute("CREATE SCHEMA " + schema)
        def drop_schema():
            with closing(psycopg2.connect(TEST_DSN)) as db, db, db.cursor() as cur:
                cur.execute("DROP SCHEMA " + schema + " CASCADE")
        self.addCleanup(drop_schema)
        self.catalog = TrackCatalog(make_dsn(TEST_DSN, options=f"-csearch_path={schema},public"), s3,
                                    "private-test-gpx")
        self.catalog.initialize()
        accounts = {"other": hashlib.sha256(b"other-token").hexdigest()}
        self.gateway = Gateway(self.dir, "phone-token", "unused", self.catalog, accounts)
        self.auth = {"Authorization": "Bearer phone-token"}
        self.path = "/v1/library/tracks"
        app = web.Application(client_max_size=128 * 1024)
        self.library = self.gateway.library
        self.library.register(app)
        self.admin = {"Authorization": "Bearer " + "test-admin" * 4}
        track_console.register(app, self.library, "test-admin" * 4)
        app.on_cleanup.append(self.gateway.close)
        self.client = TestClient(TestServer(app))
        await self.client.start_server()
        self.addAsyncCleanup(self.client.close)

    async def test_upload_search_import_and_restart(self):
        for method, path in [("get", self.path), ("post", self.path), ("get", self.path + "/" + "a" * 64)]:
            self.assertEqual(401, (await getattr(self.client, method)(path)).status)
        self.assertEqual([], (await (await self.client.get(self.path, headers=self.auth)).json())["tracks"])

        async def upload():
            r = await self.client.post(
                self.path, headers=self.auth, params={"filename": "ridge.gpx"}, data=GPX
            )
            self.assertEqual(200, r.status)
            return await r.json()

        first, second = await asyncio.gather(upload(), upload())
        digest = hashlib.sha256(GPX).hexdigest()
        self.assertEqual(digest, first["library_id"])
        self.assertEqual([False, True], sorted([first["already_present"], second["already_present"]]))
        self.assertEqual("秦岭环线", first["name"])
        for q in ("秦岭", "NORTH RIDGE", "ridge.gpx", "ridge 秦岭"):
            reply = await self.client.get(self.path, params={"q": q}, headers=self.auth)
            (row,) = (await reply.json())["tracks"]
            self.assertEqual(digest, row["library_id"])
            self.assertAlmostEqual(2224, row["length_m"], delta=3)
            self.assertEqual(50, row["ascent_m"])
        r = await self.client.get(self.path + "/" + digest, headers=self.auth)
        self.assertEqual(200, r.status)
        self.assertEqual(GPX, await r.read())
        self.assertEqual(404, (await self.client.get(self.path + "/" + "0" * 64, headers=self.auth)).status)
        reopened = TrackCatalog(self.catalog.dsn, self.catalog.s3, self.catalog.bucket)
        self.assertEqual(("秦岭环线", GPX), reopened.load(PRIMARY_OWNER, digest))

    async def test_reject_bad_files_and_preserve_legitimate_routes(self):
        for data in (
            b"",
            b"<html/>",
            b"<gpx><wpt lat='1' lon='1'/></gpx>",
            b"<gpx><rte><rtept lat='nan' lon='1'/><rtept lat='1' lon='1'/></rte></gpx>",
            b"<!DOCTYPE gpx [<!ENTITY test 'test'>]><gpx/>",
        ):
            reply = await self.client.post(self.path, data=data, headers=self.auth)
            self.assertEqual(400, reply.status)
        self.assertEqual(
            413,
            (
                await self.client.post(self.path, headers=self.auth, data=io.BytesIO(b"x" * (MAX_BYTES + 1)))
            ).status,
        )
        route = b"<gpx><rte><rtept lat='0' lon='0'/><rtept lat='0' lon='1'/></rte></gpx>"
        for i in range(13):
            data = route.replace(b"<rte>", f"<rte><name>Test {i}</name>".encode())
            resp = await self.client.post(self.path, headers=self.auth, data=data)
            self.assertEqual(200, resp.status)
        first = await (await self.client.get(self.path, headers=self.auth)).json()
        self.assertEqual(12, first["next_offset"])
        self.assertIsNone(first["tracks"][0]["ascent_m"])
        last = await (await self.client.get(self.path, headers=self.auth, params={"offset": 12})).json()
        self.assertEqual("Test 0", last["tracks"][0]["name"])
        self.assertNotIn("next_offset", last)
        for offset in ("-1", "abc", "100000000000000000000"):
            self.assertEqual(
                400, (await self.client.get(self.path, headers=self.auth, params={"offset": offset})).status
            )

    async def test_new_and_resumed_chat_find_ids_on_gateway_then_dispatch_phone_import(self):
        item = await asyncio.to_thread(self.library.store, PRIMARY_OWNER, GPX, "ridge.gpx")
        g = self.gateway
        g.send = AsyncMock()
        run = {
            "id": str(uuid.uuid4()),
            "session": "session",
            "owner": PRIMARY_OWNER,
            "searches": set(),
            "calls": {},
            "revision": 0,
            "changed": asyncio.Event(),
        }
        g.active["session"] = run
        try:
            for tool, args in (
                ("search_library_tracks", {"query": "秦岭"}),
                ("search_tracks", {"query": "library:秦岭"}),
            ):
                self.assertTrue(
                    g.dispatch_tool(run, 9, {"tool": tool, "arguments": args, "callId": "search"})
                )
                await asyncio.gather(*run["searches"])
                self.assertEqual({}, run["calls"])
                content = g.send.await_args.args[0]["result"]["contentItems"][0]["text"]
                (candidate,) = json.loads(content)["tracks"]
                self.assertEqual(item["library_id"], candidate["library_id"])
            self.assertTrue(
                g.dispatch_tool(
                    run,
                    10,
                    {
                        "tool": "import_online_track",
                        "arguments": {"relation_id": "library:" + item["library_id"]},
                        "callId": "download",
                    },
                )
            )
            _, phone = next(iter(run["calls"].values()))
            self.assertEqual("import_library_track", phone["name"])
            self.assertEqual({"library_id": item["library_id"]}, phone["arguments"])
        finally:
            g.active.pop("session")

    async def test_spatial_search_access_and_sharing(self):
        first = await self.client.post(self.path, headers=self.auth, data=GPX)
        digest = (await first.json())["library_id"]
        other = {"Authorization": "Bearer other-token"}
        resource = self.path + "/" + digest
        self.assertEqual(404, (await self.client.get(resource, headers=other)).status)
        self.assertEqual([], (await (await self.client.get(self.path, headers=other)).json())["tracks"])

        async def search(lat, lon, ascent=50):
            r = await self.client.get(self.path, headers=self.auth, params={
                "latitude": lat, "longitude": lon, "radius_km": 1, "max_ascent_m": ascent})
            return (await r.json())["tracks"]

        self.assertLess((await search(44.005, 110))[0]["distance_to_route_m"], 1)
        self.assertEqual([], await search(39, 109))
        self.assertEqual([], await search(34, 108, 49))
        for params in ({"radius_km": 2}, {"latitude": 0, "longitude": 181, "radius_km": 1},
                       {"max_ascent_m": -1}, {"offset": "-1"}):
            self.assertEqual(400, (await self.client.get(self.path, headers=self.auth, params=params)).status)
        with closing(self.catalog.connect()) as db, db, db.cursor() as cur:
            cur.execute("UPDATE library_tracks SET shared=true WHERE owner=%s AND digest=%s", (PRIMARY_OWNER, digest))
        self.assertEqual(GPX, await (await self.client.get(resource, headers=other)).read())
        other_upload = await self.client.post(self.path, headers=other, data=GPX)
        self.assertFalse((await other_upload.json())["already_present"])
        self.assertEqual(1, len((await (await self.client.get(self.path, headers=other)).json())["tracks"]))

    async def test_migration_preserves_identity_and_retries_after_object_failure(self):
        old = self.dir / "track-library.sqlite"
        digest = hashlib.sha256(GPX).hexdigest()
        with closing(sqlite3.connect(old)) as db, db:
            db.execute("CREATE TABLE tracks(id,title,search,length_m,ascent_m,start_lat,start_lon,gpx)")
            db.execute("INSERT INTO tracks VALUES (?,?,?,?,?,?,?,?)",
                       (digest, "Legacy title", "old filename.gpx", 2224, 50, 34, 108, GPX))
        with patch.object(self.catalog, "read_object", side_effect=OSError("store interrupted")):
            with self.assertRaises(OSError):
                migrate(self.catalog, old)
        self.assertEqual([], self.catalog.find(PRIMARY_OWNER, "", 0)["tracks"])
        for _ in range(2):
            self.assertEqual(1, migrate(self.catalog, old))
        row, = self.catalog.find(PRIMARY_OWNER, "filename.gpx", 0)["tracks"]
        self.assertEqual(digest, row["library_id"])
        self.assertEqual(("Legacy title", GPX), self.catalog.load(PRIMARY_OWNER, digest))
        self.assertIsNone(self.catalog.load("other", digest))
        self.assertTrue(old.is_file())
        with closing(sqlite3.connect(old)) as db, db:
            db.execute("UPDATE tracks SET id=?", ("a" * 64,))
        with self.assertRaisesRegex(ValueError, "checksum mismatch"):
            migrate(self.catalog, old)

    async def test_object_failures_do_not_return_success_or_corrupt_download(self):
        with patch.object(self.catalog, "put", side_effect=OSError("store offline")):
            self.assertEqual(503, (await self.client.post(self.path, headers=self.auth, data=GPX)).status)
        self.assertEqual([], self.catalog.find(PRIMARY_OWNER, "", 0)["tracks"])
        r = await self.client.post(self.path, headers=self.auth, data=GPX)
        digest = (await r.json())["library_id"]
        self.catalog.put(self.catalog.key(digest), b"wrong bytes")
        self.assertEqual(503, (await self.client.get(self.path + "/" + digest, headers=self.auth)).status)

    async def test_console_requires_independent_credentials_and_edits_live_library(self):
        path = "/admin/tracks/api/tracks"
        for method, url in (("get", path), ("post", path), ("patch", path + "/1"),
                            ("get", path + "/1/gpx"), ("get", path + "/1/shape")):
            for headers in ({}, self.auth):
                self.assertEqual(401, (await getattr(self.client, method)(url, headers=headers)).status)
        self.assertEqual(401, (await self.client.get(self.path, headers=self.admin)).status)
        page = await self.client.get("/admin/tracks")
        self.assertIn("登录轨迹库", await page.text())
        for asset in ("console.js", "console.css"):
            self.assertEqual(200, (await self.client.get("/admin/tracks/" + asset)).status)
        self.assertEqual(404, (await self.client.get("/admin/tracks/library.json")).status)
        upload = await self.client.post(path, data=GPX, params={"filename": "archive-trip.gpx"}, headers=self.admin)
        digest = (await upload.json())["library_id"]
        listing = await self.client.get(path, headers=self.admin)
        row, = (await listing.json())["tracks"]
        item = path + "/" + row["id"]
        self.assertEqual(PRIMARY_OWNER, row["owner"])
        self.assertFalse(row["shared"])
        shape = await (await self.client.get(item + "/shape", headers=self.admin)).json()
        self.assertEqual(2, len(shape["coordinates"]))

        async def edit(action, **fields):
            return await self.client.patch(item, json={"action": action, **fields}, headers=self.admin)

        friend = {"Authorization": "Bearer other-token"}
        self.assertEqual(404, (await self.client.get(self.path + "/" + digest, headers=friend)).status)
        self.assertEqual(400, (await edit("rename", name="  ")).status)
        self.assertEqual(200, (await edit("rename", name="周末北坡")).status)
        self.assertEqual(200, (await edit("share")).status)
        for word in ("周末", "archive-trip.gpx"):
            phone = await self.client.get(self.path, params={"q": word}, headers=friend)
            found, = (await phone.json())["tracks"]
            self.assertEqual(("周末北坡", digest), (found["name"], found["library_id"]))
        self.assertEqual(200, (await edit("archive")).status)
        for headers in (friend, self.auth):
            self.assertEqual(404, (await self.client.get(self.path + "/" + digest, headers=headers)).status)
        self.assertEqual(409, (await self.client.post(path, data=GPX, headers=self.admin)).status)
        self.assertEqual(409, (await edit("share")).status)
        archived = await self.client.get(path, params={"view": "archived"}, headers=self.admin)
        self.assertEqual([row["id"]], [t["id"] for t in (await archived.json())["tracks"]])
        self.assertEqual(GPX, await (await self.client.get(item + "/gpx", headers=self.admin)).read())
        self.assertEqual(200, (await edit("restore")).status)
        self.assertEqual(404, (await self.client.get(self.path + "/" + digest, headers=friend)).status)
        self.assertEqual(GPX, await (await self.client.get(self.path + "/" + digest, headers=self.auth)).read())

    async def test_console_shared_copies_and_archived_owner(self):
        path = "/admin/tracks/api/tracks"
        for owner in (PRIMARY_OWNER, "other"):
            self.library.store(owner, GPX, "route.gpx")
        other, personal = (await (await self.client.get(path, headers=self.admin)).json())["tracks"]

        async def edit(row, action):
            return await self.client.patch(path + "/" + row["id"], json={"action": action}, headers=self.admin)

        self.assertEqual(200, (await edit(personal, "share")).status)
        self.assertEqual(409, (await edit(other, "share")).status)
        self.assertEqual(200, (await edit(other, "archive")).status)
        only, = self.catalog.find("other", "", 0)["tracks"]
        self.assertEqual(GPX, self.catalog.load("other", only["library_id"])[1])
        self.assertEqual(200, (await edit(personal, "unshare")).status)
        self.assertEqual([], self.catalog.find("other", "", 0)["tracks"])

    async def test_owner_can_publish_and_withdraw_without_admin_access(self):
        digest = hashlib.sha256(GPX).hexdigest()
        path = self.path + "/" + digest
        visibility = path + "/sharing"
        other = {"Authorization": "Bearer other-token"}
        async def read(auth):
            return await self.client.get(visibility, headers=auth)
        async def write(auth, **data):
            return await self.client.post(visibility, headers=auth, json=data)

        # Reading a proposal can never publish a private upload.
        await self.client.post(self.path, headers=self.auth, data=GPX)
        self.assertFalse((await (await read(self.auth)).json())["shared"])
        self.assertEqual(404, (await self.client.get(path, headers=other)).status)
        self.assertEqual(400, (await write(self.auth, shared="true")).status)
        for _ in range(2):
            self.assertTrue((await (await write(self.auth, shared=True)).json())["shared"])
        self.assertEqual(GPX, await (await self.client.get(path, headers=other)).read())
        self.assertEqual(404, (await read(other)).status)
        self.assertEqual(404, (await write(other, shared=False)).status)
        self.assertEqual(400, (await write(other, owner="personal", shared=False)).status)
        theirs, = (await (await self.client.get(self.path, headers=other)).json())["tracks"]
        self.assertFalse(theirs["owned_by_me"])
        self.assertTrue(theirs["shared"])
        self.assertFalse((await (await write(self.auth, shared=False)).json())["shared"])
        self.assertEqual(404, (await self.client.get(path, headers=other)).status)
        self.assertEqual(200, (await self.client.get(path, headers=self.auth)).status)

    async def test_shared_upload_atomic_retry_conflict_and_archive(self):
        path = "/v1/library/shared-tracks"
        other = {"Authorization": "Bearer other-token"}
        self.assertEqual(401, (await self.client.post(path, data=GPX)).status)
        with patch.object(self.catalog, "put", side_effect=OSError("disconnected")):
            self.assertEqual(503, (await self.client.post(path, headers=self.auth, data=GPX)).status)
        self.assertEqual([], self.catalog.find(PRIMARY_OWNER, "", 0)["tracks"])
        responses = await asyncio.gather(*(self.client.post(path, headers=self.auth, data=GPX) for _ in range(2)))
        records = [await response.json() for response in responses]
        self.assertEqual([False, True], sorted(r["already_present"] for r in records))
        self.assertTrue(all(r["shared"] for r in records))
        self.assertEqual(409, (await self.client.post(path, headers=other, data=GPX)).status)
        self.assertFalse(self.catalog.find("other", "", 0)["tracks"][0]["owned_by_me"])
        row, = self.catalog.admin_list("", "active", 0)["tracks"]
        self.catalog.admin_edit(int(row["id"]), "archive")
        self.assertEqual(409, (await self.client.post(path, headers=self.auth, data=GPX)).status)
        self.assertEqual([], self.catalog.find("other", "", 0)["tracks"])
