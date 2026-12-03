import json
import tempfile
import unittest
import uuid
from pathlib import Path
from unittest.mock import AsyncMock

from aiohttp import web
from aiohttp.test_utils import TestClient, TestServer
from server import Gateway


class GatewayTests(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.addCleanup(self.directory.cleanup)
        self.g = Gateway(Path(self.directory.name), "test-token", "unused")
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
