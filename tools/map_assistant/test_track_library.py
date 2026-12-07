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
