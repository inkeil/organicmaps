import asyncio
import hashlib
import io
import json
import tempfile
import unittest
import uuid
from pathlib import Path
from unittest.mock import AsyncMock

from aiohttp import web
from aiohttp.test_utils import TestClient, TestServer
from server import Gateway
from track_library import MAX_BYTES, TrackLibrary

GPX = """<gpx xmlns="http://www.topografix.com/GPX/1/1" version="1.1" creator="test">
<metadata><name>秦岭环线</name></metadata>
<trk><name>North Ridge</name><trkseg><trkpt lat="34" lon="108"><ele>1100</ele></trkpt>
<trkpt lat="34.01" lon="108"><ele>1150</ele></trkpt></trkseg>
<trkseg><trkpt lat="44" lon="110"><ele>2000</ele></trkpt>
<trkpt lat="44.01" lon="110"><ele>1990</ele></trkpt></trkseg></trk></gpx>""".encode()


class TrackLibraryTests(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.dir = Path(tmp.name)
        self.gateway = Gateway(self.dir, "phone-token", "unused")
        self.auth = {"Authorization": "Bearer phone-token"}
        self.path = "/v1/library/tracks"
        app = web.Application(client_max_size=128 * 1024)
        self.library = TrackLibrary(self.dir, self.gateway.authenticate)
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
        reopened = TrackLibrary(self.dir, self.gateway.authenticate)
        self.assertEqual(("秦岭环线", GPX), reopened.load(digest))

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
        item = await asyncio.to_thread(self.library.store, GPX, "ridge.gpx")
        g = self.gateway
        g.send = AsyncMock()
        run = {
            "id": str(uuid.uuid4()),
            "session": "session",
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
