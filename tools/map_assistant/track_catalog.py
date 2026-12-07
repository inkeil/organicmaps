"""PostGIS catalogue and private S3 objects for the map gateway."""

import base64
import hashlib
import json
from contextlib import closing
from pathlib import Path
from urllib.parse import urlsplit

import boto3
import psycopg2
from botocore.config import Config
from psycopg2.extras import RealDictCursor

PRIMARY_OWNER = "personal"
MAX_BYTES = 8 * 1024 * 1024
PAGE_SIZE = 12
CONFIG_PATH = Path("/etc/organicmaps-assistant/library.json")
LOCAL_DSN = "dbname=organicmaps_tracks"

SCHEMA = """
CREATE TABLE IF NOT EXISTS library_tracks (
    seq bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    owner text NOT NULL, digest text NOT NULL, title text NOT NULL, search text NOT NULL,
    length_m bigint NOT NULL, ascent_m bigint, start_lat double precision NOT NULL,
    start_lon double precision NOT NULL, path geography(MultiLineString,4326) NOT NULL,
    shared boolean NOT NULL DEFAULT false,
    UNIQUE (owner, digest)
);
CREATE INDEX IF NOT EXISTS library_owner_seq ON library_tracks (owner,seq DESC);
CREATE UNIQUE INDEX IF NOT EXISTS library_shared_digest ON library_tracks (digest) WHERE shared;
CREATE INDEX IF NOT EXISTS library_shared_seq ON library_tracks (seq DESC) WHERE shared;
CREATE INDEX IF NOT EXISTS library_path ON library_tracks USING gist (path);
CREATE INDEX IF NOT EXISTS library_search ON library_tracks USING gin (search gin_trgm_ops);
"""

# A private copy takes precedence when an identical file is also shared.
VISIBLE = """(t.owner = %s OR (t.shared AND NOT EXISTS (
    SELECT 1 FROM library_tracks mine WHERE mine.owner = %s AND mine.digest = t.digest)))"""


class TrackCatalog:
    def __init__(self, dsn, s3, bucket):
        self.dsn, self.s3, self.bucket = dsn, s3, bucket

    @classmethod
    def from_config(cls, settings):
        endpoint = urlsplit(settings["endpoint"])
        if endpoint.scheme != "https" or not endpoint.hostname or endpoint.username or endpoint.password:
            raise ValueError("The S3 endpoint must be an HTTPS service URL")
        if not all(settings.get(k) for k in ("region", "bucket", "access_key", "secret_key")):
            raise ValueError("Incomplete private S3 configuration")
        s3 = boto3.client(
            "s3", endpoint_url=settings["endpoint"], region_name=settings["region"],
            aws_access_key_id=settings["access_key"], aws_secret_access_key=settings["secret_key"],
            config=Config(signature_version="s3v4", connect_timeout=5, read_timeout=30,
                          retries={"max_attempts": 2}, s3={"addressing_style": "auto"}),
        )
        return cls(settings.get("database_dsn", LOCAL_DSN), s3, settings["bucket"])

    def connect(self):
        return psycopg2.connect(self.dsn, connect_timeout=5)

    def initialize(self):
        with closing(self.connect()) as db, db, db.cursor() as cur:
            cur.execute(SCHEMA)

    @staticmethod
    def key(digest):
        return f"track-library/gpx/{digest[:2]}/{digest}.gpx"

    def put(self, key, data):
        self.s3.put_object(
            Bucket=self.bucket, Key=key, Body=data, ContentType="application/gpx+xml",
            ContentMD5=base64.b64encode(hashlib.md5(data, usedforsecurity=False).digest()).decode(),
        )

    def read_object(self, key, digest):
        response = self.s3.get_object(Bucket=self.bucket, Key=key)
        with closing(response["Body"]) as stream:
            data = stream.read(MAX_BYTES + 1)
        if len(data) > MAX_BYTES or hashlib.sha256(data).hexdigest() != digest:
            raise OSError("Track object failed checksum verification")
        return data

    def save(self, owner, digest, data, meta, geometry, verify=False):
        with closing(self.connect()) as db, db, db.cursor() as cur:
            cur.execute(
                """INSERT INTO library_tracks
                   (owner,digest,title,search,length_m,ascent_m,start_lat,start_lon,path)
                   VALUES (%s,%s,%s,%s,%s,%s,%s,%s,ST_GeomFromGeoJSON(%s)::geography)
                   ON CONFLICT (owner,digest) DO NOTHING RETURNING title""",
                (owner, digest, *meta, json.dumps(geometry, separators=(",", ":"))),
            )
            saved = cur.fetchone()
            if saved:
                title = saved[0]
                # Only commit the catalogue row once the immutable, digest-addressed object exists.
                self.put(self.key(digest), data)
            else:
                cur.execute("SELECT title FROM library_tracks WHERE owner=%s AND digest=%s", (owner, digest))
                title = cur.fetchone()[0]
            if verify:
                self.read_object(self.key(digest), digest)
        return {"ok": True, "library_id": digest, "name": title, "already_present": saved is None}

    def find(self, owner, query, offset, near=None, max_ascent_m=None):
        where = [VISIBLE]
        args = [owner, owner]
        for term in query.casefold().split():
            # User input is a literal substring, including SQL pattern characters.
            escaped = term.replace("!", "!!").replace("%", "!%").replace("_", "!_")
            where.append("t.search LIKE %s ESCAPE '!'")
            args.append("%" + escaped + "%")
        if max_ascent_m is not None:
            where.append("t.ascent_m <= %s")
            args.append(max_ascent_m)
        fields = "t.digest AS library_id,t.title AS name,t.length_m,t.ascent_m,t.start_lat,t.start_lon"
        source = "library_tracks t"
        order = "t.seq DESC"
        if near:
            lat, lon, radius_km = near
            source += " CROSS JOIN (SELECT ST_SetSRID(ST_MakePoint(%s,%s),4326)::geography AS point) p"
            args = [lon, lat, *args, radius_km * 1000]
            where.append("ST_DWithin(t.path,p.point,%s)")
            fields += ",ST_Distance(t.path,p.point) AS distance_to_route_m"
            order = "distance_to_route_m,t.seq DESC"
        with closing(self.connect()) as db, db.cursor(cursor_factory=RealDictCursor) as cur:
            cur.execute(f"SELECT {fields} FROM {source} WHERE {' AND '.join(where)} "
                        f"ORDER BY {order} LIMIT %s OFFSET %s", (*args, PAGE_SIZE + 1, offset))
            rows = cur.fetchall()
        result = {"ok": True, "source": "private_gpx_library", "tracks": rows[:PAGE_SIZE]}
        if len(rows) > PAGE_SIZE:
            result["next_offset"] = offset + PAGE_SIZE
        return result

    def load(self, owner, digest):
        with closing(self.connect()) as db, db.cursor() as cur:
            cur.execute(f"SELECT t.title FROM library_tracks t WHERE t.digest=%s AND {VISIBLE}", (digest, owner, owner))
            row = cur.fetchone()
        if row:
            return row[0], self.read_object(self.key(digest), digest)
        return None
