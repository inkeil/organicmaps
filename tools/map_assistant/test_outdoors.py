import asyncio
import json
import tempfile
import unittest
import uuid
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import AsyncMock, patch
from urllib.parse import parse_qs, urlsplit

from aiohttp import ClientSession, web
from aiohttp.test_utils import TestClient, TestServer

import outdoors
from server import Gateway


class OutdoorsTests(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.g = Gateway(Path(tmp.name), "phone-token", "unused")
        self.g.start = AsyncMock()
        self.g.rpc = AsyncMock(side_effect=[{"thread": {"id": "t"}}, {"turn": {"id": "u"}}])
        self.g.send = AsyncMock()
        app = web.Application()
        app.router.add_post("/v1/weather/forecast", self.g.forecast)
        app.router.add_post("/v1/map/{action}", self.g.handle)
        app.on_cleanup.append(self.g.close)
        self.client = TestClient(TestServer(app))
        await self.client.start_server()
        self.addAsyncCleanup(self.client.close)
        self.auth = {"Authorization": "Bearer phone-token"}
        self.g.http = ClientSession()

    async def upstream(self, method, handle):
        app = web.Application()
        app.router.add_route(method, "/provider", handle)
        server = TestServer(app)
        await server.start_server()
        self.addAsyncCleanup(server.close)
        return str(server.make_url("/provider"))

    async def test_forecast_auth_validation_and_batch_order(self):
        rows = [{"hourly": {}, "daily": {}, "latitude": n} for n in (34, 35)]

        async def meteo(req):
            self.assertNotIn("Authorization", req.headers)
            self.assertEqual("34,35", req.query["latitude"])
            self.assertEqual("400,1700", req.query["elevation"])
            self.assertEqual("16", req.query["forecast_days"])
            return web.json_response(rows)

        url = "/v1/weather/forecast"
        self.assertEqual(401, (await self.client.post(url, json={})).status)
        path = await self.upstream("GET", meteo)
        for points in (
            [],
            [{"latitude": 91, "longitude": 0}],
            [{"latitude": False, "longitude": 1}],
            [{"latitude": 0, "longitude": 1}, {"latitude": 2, "longitude": 3, "elevation": 100}],
        ):
            self.assertEqual(
                400, (await self.client.post(url, json={"points": points}, headers=self.auth)).status
            )
        with patch.object(outdoors, "FORECAST_URL", path):
            points = [{"latitude": n, "longitude": 108, "elevation": e} for n, e in [(34, 400), (35, 1700)]]
            res = await self.client.post(url, json={"points": points}, headers=self.auth)
            self.assertEqual({"forecasts": rows}, await res.json())
        self.assertNotIn("elevation", outdoors.forecast_params({"points": [{"latitude": 1, "longitude": 2}]}))
        self.g.start.assert_not_called()

    async def test_queries_reopen_and_closure_dedupes_and_labels(self):
        queries = []

        async def feed(req):
            self.assertNotIn("Authorization", req.headers)
            if "ceid" in req.query:
                return web.Response(
                    text="""<rss><channel><item><title>新闻</title>
                    <source>日报</source><link>https://news.google.com/rss/articles/ab</link>
                    </item></channel></rss>""",
                    content_type="application/xml",
                )
            self.assertEqual("rss", req.query["format"])
            queries.append(req.query["q"])
            return web.Response(
                text="""<rss><channel>
                <item><title>通行公告</title><link>https://example.org/notice</link><pubDate>now</pubDate></item>
                <item><title>Invalid</title><link>file:///etc</link></item>
                </channel></rss>""",
                content_type="text/xml",
            )

        path = await self.upstream("GET", feed)
        with patch.multiple(outdoors, BING_SEARCH=path, GOOGLE_NEWS=path):
            r = await outdoors.search_notices(self.g.http, {"place": "西安 某登山口"})
        self.assertEqual("completed", r["bing_search"])
        self.assertEqual(2, len(queries))
        self.assertTrue(any("恢复开放" in q for q in queries))
        self.assertTrue(any("封闭" in q for q in queries))
        self.assertEqual(
            ["https://example.org/notice", "https://news.google.com/rss/articles/ab"],
            [s["url"] for s in r["sources"]],
        )
        self.assertEqual("completed", r["google_news_search"])
        self.assertEqual("日报", r["sources"][1]["publisher"])
        self.assertNotIn("original_excerpt", r["sources"][0])
        self.assertNotIn("date", r["sources"][0])

    async def test_unavailable_and_partial_bing_search(self):
        async def blocked(req):
            return web.Response(text="<html>Unavailable</html>")

        path = await self.upstream("GET", blocked)
        with patch.multiple(outdoors, BING_SEARCH=path, GOOGLE_NEWS=path):
            result = await outdoors.search_notices(self.g.http, {"place": "某地"})
        self.assertEqual("unavailable", result["bing_search"])
        self.assertEqual([], result["sources"])
        candidate = {"url": "https://example.org/notice"}
        with patch.object(
            outdoors, "feed_results", AsyncMock(side_effect=[TimeoutError(), [candidate], TimeoutError()])
        ):
            result = await outdoors.search_notices(self.g.http, {"place": "某地"})
        self.assertEqual("partial", result["bing_search"])
        self.assertEqual("unavailable", result["google_news_search"])
        self.assertEqual([candidate], result["sources"])

    def test_browser_links_encode_the_selected_place(self):
        place = "南入口 A&B) #1"
        for name, url in outdoors.browser_searches(place).items():
            parts = urlsplit(url)
            self.assertEqual({"Bing": "www.bing.com", "Google": "www.google.com"}[name], parts.hostname)
            self.assertEqual("", parts.fragment)
            self.assertEqual(f"{place} 登山口 公告 (封闭 OR 管控 OR 恢复开放)", parse_qs(parts.query)["q"][0])
            self.assertNotIn(")", url)

    async def test_official_excerpt_requires_an_allowed_source_and_an_actual_page(self):
        async def page(req):
            return web.Response(
                text="<script>封闭</script><p>管理处：北入口于12月2日恢复通行。</p>", content_type="text/html"
            )

        url = await self.upstream("GET", page)
        row = {"url": "https://example.org/fake.gov.cn"}
        await outdoors.original_text(None, row)
        self.assertNotIn("original_excerpt", row)
        row["url"] = "https://parks.example.gov.cn/notices/12"
        with patch.object(
            self.g.http, "get", side_effect=lambda *a, **kw: ClientSession.get(self.g.http, url, **kw)
        ):
            await outdoors.original_text(self.g.http, row)
        self.assertIn("北入口", row["original_excerpt"])
        self.assertNotIn("封闭", row["original_excerpt"])

    async def test_offline_snapshot_for_a_track_with_source_text(self):
        args = {"place": "登山口", "for_selected_track": True}
        run = {"session": "session"}
        self.g.active["session"] = run
        result = {
            "ok": True,
            "place": args["place"],
            "checked_at": "2026-12-01",
            "sources": [{"original_excerpt": "公告"}],
        }
        try:
            with patch.object(outdoors, "search_notices", AsyncMock(return_value=result)):
                await self.g.search(run, 1, args)
            self.assertTrue(run["notice"]["for_selected_track"])
            self.assertEqual(result["checked_at"], run["notice"]["checked_at"])
        finally:
            self.g.active.pop("session")

    async def test_local_tool_never_sent_to_phone_or_other_turn(self):
        sid, rid = str(uuid.uuid4()), str(uuid.uuid4())
        await self.client.post(
            "/v1/map/turn", headers=self.auth, json={"session": sid, "request": rid, "message": "入口开放吗"}
        )
        stdout = asyncio.StreamReader()
        reader = asyncio.create_task(self.g.read(SimpleNamespace(stdout=stdout)))
        args = {"place": "某区某登山口", "for_selected_track": True}
        event = asyncio.Event()

        async def search(_, actual):
            self.assertEqual(args, actual)
            await event.wait()
            return {"ok": True, "sources": [], "checked_at": "2026-12-01", "place": args["place"]}

        try:
            with patch.object(outdoors, "search_notices", search):
                for num, (tool, fields) in enumerate(
                    [
                        ("search_trail_notices", args),
                        ("search_online_tracks", {"query": "notice:track:" + args["place"]}),
                    ]
                ):
                    stdout.feed_data(
                        (
                            json.dumps(
                                {
                                    "id": num,
                                    "method": "item/tool/call",
                                    "params": {
                                        "threadId": "t",
                                        "turnId": "u",
                                        "tool": tool,
                                        "arguments": fields,
                                        "callId": str(num),
                                    },
                                }
                            )
                            + "\n"
                        ).encode()
                    )
                await asyncio.sleep(0.01)
                run = self.g.active[sid]
                self.assertEqual({}, run["calls"])
                self.assertEqual(2, len(run["searches"]))
                event.set()
                await asyncio.gather(*run["searches"])
                self.assertEqual(2, self.g.send.await_count)
                self.g.finish(run, {"answer": "无法确认"})
                poll = await self.client.post(
                    "/v1/map/poll", headers=self.auth, json={"session": sid, "request": rid}
                )
                reply = await poll.json()
                self.assertNotIn("trail_notice", reply)
                self.assertEqual(1, reply["answer"].count("[Bing]("))
                self.assertEqual(1, reply["answer"].count("[Google]("))
                for url in outdoors.browser_searches(args["place"]).values():
                    self.assertIn(url, reply["answer"])
        finally:
            stdout.feed_eof()
            await reader
