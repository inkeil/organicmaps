import asyncio
import hashlib
import json
import tempfile
import unittest
import uuid
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import AsyncMock

from aiohttp import web
from aiohttp.test_utils import TestClient, TestServer
from server import Gateway


class GatewayTests(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.addCleanup(self.directory.cleanup)
        self.g = Gateway(Path(self.directory.name), "test-token", "unused",
                         account_tokens={"friend": hashlib.sha256(b"friend-token").hexdigest()})
        self.g.start = AsyncMock()
        self.g.rpc = AsyncMock(
            side_effect=[{"thread": {"id": "t"}}, {"turn": {"id": "u"}}]
        )
        self.g.send = AsyncMock()
        app = web.Application()
        app.router.add_post("/v1/map/{action}", self.g.handle)
        app.on_cleanup.append(self.g.close)
        self.client = TestClient(TestServer(app))
        await self.client.start_server()
        self.addAsyncCleanup(self.client.close)
        self.base = {"session": str(uuid.uuid4()), "request": str(uuid.uuid4())}

    async def post(self, action, **updates):
        return await self.client.post(
            "/v1/map/" + action,
            json=dict(self.base, **updates),
            headers={"Authorization": "Bearer test-token"},
        )

    async def test_unauthorized_and_duplicate_turn(self):
        r = await self.client.post("/v1/map/turn", json=self.base)
        self.assertEqual(401, r.status)
        for _ in range(2):
            r = await self.post("turn", message="weather")
            self.assertEqual({"calls": []}, await r.json())
        self.assertEqual(2, self.g.rpc.await_count)
        self.assertEqual(409, (await self.post("turn", message="different")).status)
        r = await self.post("poll", session=str(uuid.uuid4()))
        self.assertEqual(404, r.status)
        run = self.g.active[self.base["session"]]
        self.g.finish(run, {"answer": "ok"})
        r = await self.post("turn", message="weather")
        self.assertEqual({"answer": "ok"}, await r.json())

    async def test_stream_wakes_poll_and_replays_final_answer(self):
        response = await self.post("turn", message="forecast", stream=True)
        self.assertEqual({"calls": [], "partial": "", "revision": 0}, await response.json())
        stdout = asyncio.StreamReader()
        reader = asyncio.create_task(self.g.read(SimpleNamespace(stdout=stdout)))
        try:
            poll = asyncio.create_task(self.post("poll", stream=True, after=0))
            await asyncio.sleep(0.01)
            for delta in ("明天", "有雨"):
                params = dict(threadId="t", turnId="u", itemId="a", delta=delta)
                stdout.feed_data((json.dumps(dict(method="item/agentMessage/delta", params=params)) + "\n").encode())
            snapshot = await (await asyncio.wait_for(poll, 2)).json()
            self.assertEqual("明天有雨", snapshot["partial"])
            # A retry with an old revision receives the whole current preview.
            self.assertEqual(snapshot, await (await self.post("poll", stream=True, after=0)).json())
            poll = asyncio.create_task(self.post("poll", stream=True, after=snapshot["revision"]))
            await asyncio.sleep(0.01)
            self.g.finish(self.g.active[self.base["session"]], {"answer": "明天有雨。"})
            self.assertEqual({"answer": "明天有雨。"}, await (await asyncio.wait_for(poll, 2)).json())
        finally:
            stdout.feed_eof()
            await reader

    async def test_tool_reply_retry_and_interrupted_session(self):
        await self.post("turn", message="mark a spring")
        run = self.g.active[self.base["session"]]
        run["calls"]["c"] = (
            99,
            {"id": "c", "name": "add_waypoint", "arguments": {"kind": "water"}},
        )
        for _ in range(2):
            r = await self.post("result", call="c", result={"ok": True, "id": "123"})
            self.assertEqual(200, r.status)
        self.g.send.assert_awaited_once()
        run["timer"].cancel()
        restarted = Gateway(Path(self.directory.name), "test-token", "unused")
        try:
            row = restarted.db.execute(
                "select answer from turns where id=?", (self.base["request"],)
            ).fetchone()
            self.assertEqual({"error": "turn_interrupted"}, json.loads(row[0]))
        finally:
            restarted.db.close()

    async def test_paired_accounts_cannot_poll_or_complete_each_others_turns(self):
        await self.post("turn", message="private route")
        other = {"Authorization": "Bearer friend-token"}
        for action in ("poll", "result"):
            r = await self.client.post("/v1/map/" + action, json=self.base, headers=other)
            self.assertEqual(404, r.status)
        self.g.rpc.side_effect = [{"thread": {"id": "friend-thread"}}, {"turn": {"id": "turn"}}]
        r = await self.client.post("/v1/map/turn", json={**self.base, "message": "another route"}, headers=other)
        self.assertEqual(200, r.status)
        first = self.g.active[self.base["session"]]
        second = self.g.active["friend:" + self.base["session"]]
        self.assertEqual("friend", second["owner"])
        self.g.finish(second, {"answer": "second"})
        self.g.finish(first, {"answer": "first"})
        self.assertEqual({"answer": "first"}, await (await self.post("poll")).json())
        r = await self.client.post("/v1/map/poll", json=self.base, headers=other)
        self.assertEqual({"answer": "second"}, await r.json())
