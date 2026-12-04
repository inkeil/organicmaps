"""Upstream data services for the personal map gateway."""

import asyncio
import datetime
import json
import os
from html.parser import HTMLParser
from urllib.parse import urlsplit

from aiohttp import ClientError, ClientSession, ClientTimeout, DummyCookieJar, web

FORECAST_URL = "https://api.open-meteo.com/v1/forecast"
SEARCH_URL = "https://api.wsa.cloud.tencent.com/SearchPro"
NOTICE_TOOL = {
    "type": "function",
    "name": "search_trail_notices",
    "description": "Look up closure AND reopening notices for a named trailhead and locality. Use get_map_context if the user refers to the map. Ask for the entrance if ambiguous.",
    "inputSchema": {
        "type": "object",
        "properties": {
            "place": {
                "type": "string",
                "description": "Entrance or trail name with city/county",
                "maxLength": 120,
            },
            "for_selected_track": {
                "type": "boolean",
                "description": "True only for a lookup about the track selected on the phone.",
            },
        },
        "required": ["place"],
        "additionalProperties": False,
    },
    "deferLoading": False,
}


def checked_at():
    return datetime.datetime.now(datetime.timezone.utc).isoformat(timespec="seconds")


def forecast_params(body):
    points = body.get("points") if isinstance(body, dict) else None
    if not isinstance(points, list) or not 1 <= len(points) <= 16:
        raise ValueError("invalid points")
    fields = {"latitude": (-90, 90), "longitude": (-180, 180)}
    if isinstance(points[0], dict) and "elevation" in points[0]:
        fields["elevation"] = (-12000, 10000)
    for point in points:
        if not isinstance(point, dict) or point.keys() != fields.keys():
            raise ValueError("invalid fields")
        for name, (low, high) in fields.items():
            value = point[name]
            if type(value) not in (float, int) or not low <= value <= high:
                raise ValueError("invalid coordinate")
    return {
        **{name: ",".join(str(p[name]) for p in points) for name in fields},
        "hourly": "temperature_2m,precipitation_probability,wind_gusts_10m,weather_code,is_day",
        "daily": "sunrise,sunset,weather_code,temperature_2m_min,temperature_2m_max,precipitation_probability_max",
        "timezone": "auto",
        "timeformat": "unixtime",
        "forecast_days": "16",
    }


async def weather(session, body):
    try:
        params = forecast_params(body)
    except ValueError:
        raise web.HTTPBadRequest() from None
    try:
        async with session.get(FORECAST_URL, params=params, allow_redirects=False) as response:
            response.raise_for_status()
            data = await response.json()
        rows = data if isinstance(data, list) else [data]
        if len(rows) != len(body["points"]) or not all(
            isinstance(row, dict) and "hourly" in row and "daily" in row for row in rows
        ):
            raise ValueError("invalid forecast")
        return {"forecasts": rows}
    except (ClientError, asyncio.TimeoutError, ValueError):
        raise web.HTTPBadGateway(text="Weather provider unavailable") from None


def source_host(url):
    try:
        parts = urlsplit(url)
        if (
            parts.scheme in ("https", "http")
            and parts.hostname
            and not parts.username
            and not parts.password
            and parts.port in (None, 80, 443)
        ):
            return parts.hostname.lower()
    except ValueError:
        pass
    return ""


def official(host):
    configured = os.environ.get("TRAIL_NOTICE_OFFICIAL_HOSTS", "").lower().split(",")
    return host.endswith(".gov.cn") or bool(host and host in {h.strip() for h in configured})


class PageText(HTMLParser):
    def __init__(self):
        super().__init__()
        self.hidden = False
        self.blocks = []

    def handle_starttag(self, tag, attrs):
        if tag in ("script", "style", "noscript"):
            self.hidden = True

    def handle_endtag(self, tag):
        if tag in ("script", "style", "noscript"):
            self.hidden = False

    def handle_data(self, data):
        if not self.hidden and data.strip():
            self.blocks.append(data.strip())


async def original_text(session, row):
    url = row["url"]
    if not official(source_host(url)) or not url.startswith("https://"):
        return
    try:
        async with session.get(url, allow_redirects=False, timeout=ClientTimeout(total=5)) as response:
            if response.status != 200 or response.content_type not in ("text/html", "text/plain"):
                return
            raw = bytearray()
            async for chunk in response.content.iter_chunked(16384):
                raw.extend(chunk)
                if len(raw) >= 384 * 1024:
                    break
            try:
                body = raw.decode(response.charset or "utf-8")
            except UnicodeDecodeError:
                body = raw.decode("gb18030", errors="replace")
        parser = PageText()
        parser.feed(body)
        # Preserve passages around the actual notice, skipping navigation menus.
        text = "\n".join(parser.blocks)
        keywords = (
            "封闭",
            "关闭",
            "恢复开放",
            "重新开放",
            "临时管控",
            "封山",
            "恢复通行",
            "禁止进入",
            "暂停开放",
            "开放时间",
        )
        hits = sorted({i for word in keywords if (i := text.find(word)) >= 0})
        if hits:
            start = max(0, hits[0] - 280)
            row["original_excerpt"] = text[start : start + 2400]
    except (ClientError, asyncio.TimeoutError, ValueError, LookupError):
        return


async def lookup(session, place, term, key):
    async with session.post(
        SEARCH_URL,
        headers={"Authorization": "Bearer " + key},
        json={"Query": f"{place} {term} 公告", "Cnt": 10},
        allow_redirects=False,
    ) as response:
        response.raise_for_status()
        data = (await response.json()).get("Response", {})
    if not isinstance(data, dict) or not isinstance(data.get("Pages"), list) or "Error" in data:
        raise ValueError("Search provider error")
    rows = []
    for page in data["Pages"]:
        try:
            item = json.loads(page) if isinstance(page, str) else page
            url = item["url"]
            if not isinstance(url, str) or len(url) > 2048 or not source_host(url):
                continue
            rows.append(
                {
                    "url": url,
                    **{
                        k: str(item.get(k) or "")[:limit]
                        for k, limit in (("title", 180), ("site", 80), ("date", 40), ("passage", 480))
                    },
                }
            )
        except (KeyError, TypeError, ValueError):
            continue
    return rows


async def search_notices(session, args):
    place = args.get("place")
    if (
        args.keys() - {"place", "for_selected_track"}
        or type(args.get("for_selected_track", False)) is not bool
        or not isinstance(place, str)
        or not 1 <= len(place.strip()) <= 120
    ):
        return {"ok": False, "error": "invalid_place"}
    key = os.environ.get("TENCENTCLOUD_WSA_APIKEY")
    if not key:
        return {"ok": False, "error": "trail_search_not_configured"}
    groups = await asyncio.gather(
        *(
            lookup(session, place.strip(), term, key)
            for term in ("登山口 封闭 封山 管控", "登山口 恢复开放 解封")
        ),
        return_exceptions=True,
    )
    if any(isinstance(result, BaseException) for result in groups):
        return {"ok": False, "error": "trail_search_unavailable"}
    # Alternate the two searches before truncating, so reopening notices can surface.
    unique = {}
    for index in range(max(map(len, groups))):
        for group in groups:
            if index < len(group):
                row = group[index]
                unique.setdefault(row["url"], row)
    rows = sorted(unique.values(), key=lambda r: not official(source_host(r["url"])))[:6]
    await asyncio.gather(*(original_text(session, row) for row in rows))
    return {"ok": True, "place": place.strip(), "checked_at": checked_at(), "sources": rows}


def http_client():
    return ClientSession(timeout=ClientTimeout(total=18), cookie_jar=DummyCookieJar(), trust_env=True)
