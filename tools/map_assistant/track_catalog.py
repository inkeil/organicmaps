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
from psycopg2.errors import UniqueViolation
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
ALTER TABLE library_tracks ADD COLUMN IF NOT EXISTS archived boolean NOT NULL DEFAULT false;
CREATE INDEX IF NOT EXISTS library_owner_seq ON library_tracks (owner,seq DESC);
CREATE UNIQUE INDEX IF NOT EXISTS library_shared_digest ON library_tracks (digest) WHERE shared;
CREATE INDEX IF NOT EXISTS library_shared_seq ON library_tracks (seq DESC) WHERE shared;
CREATE INDEX IF NOT EXISTS library_path ON library_tracks USING gist (path);
CREATE INDEX IF NOT EXISTS library_search ON library_tracks USING gin (search gin_trgm_ops);
"""

# A private copy takes precedence when an identical file is also shared.
VISIBLE = """NOT t.archived AND (t.owner = %s OR (t.shared AND NOT EXISTS (
    SELECT 1 FROM library_tracks mine WHERE mine.owner = %s AND mine.digest = t.digest AND NOT mine.archived)))"""


class ArchivedTrack(Exception):
    pass


class AlreadyShared(Exception):
    pass


def search_terms(query):
    for term in query.casefold().split():
        yield "%" + term.replace("!", "!!").replace("%", "!%").replace("_", "!_") + "%"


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

    def save(self, owner, digest, data, meta, geometry, verify=False, share=False):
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
                cur.execute("SELECT title,archived FROM library_tracks WHERE owner=%s AND digest=%s FOR UPDATE", (owner, digest))
                title, archived = cur.fetchone()
                if archived and not verify:
                    raise ArchivedTrack()
            if share:
                self._set_shared(cur, owner, digest, True)
            if verify:
                self.read_object(self.key(digest), digest)
        result = {"ok": True, "library_id": digest, "name": title, "already_present": saved is None}
        if share:
            result["shared"] = True
        return result

    @staticmethod
    def _set_shared(cur, owner, digest, shared):
        try:
            cur.execute("UPDATE library_tracks SET shared=%s WHERE owner=%s AND digest=%s AND NOT archived",
                        (shared, owner, digest))
        except UniqueViolation:
            raise AlreadyShared() from None

    def owner_sharing(self, owner, digest, shared=None):
        with closing(self.connect()) as db, db, db.cursor() as cur:
            cur.execute("SELECT title,shared FROM library_tracks "
                        "WHERE owner=%s AND digest=%s AND NOT archived FOR UPDATE", (owner, digest))
            row = cur.fetchone()
            if not row:
                return None
            title, current = row
            if shared is not None and current != shared:
                self._set_shared(cur, owner, digest, shared)
                current = shared
        return {"ok": True, "name": title, "library_id": digest, "shared": current}

    def find(self, owner, query, offset, near=None, max_ascent_m=None):
        where = [VISIBLE]
        args = [owner, owner]
        for pattern in search_terms(query):
            where.append("t.search LIKE %s ESCAPE '!'")
            args.append(pattern)
        if max_ascent_m is not None:
            where.append("t.ascent_m <= %s")
            args.append(max_ascent_m)
        fields = "t.digest AS library_id,t.title AS name,t.length_m,t.ascent_m,t.start_lat,t.start_lon,t.shared,(t.owner=%s) AS owned_by_me"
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
                        f"ORDER BY {order} LIMIT %s OFFSET %s", (owner, *args, PAGE_SIZE + 1, offset))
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

    def admin_list(self, query, view, offset):
        conditions = [{"active": "NOT archived", "shared": "shared AND NOT archived",
                       "private": "NOT shared AND NOT archived", "archived": "archived"}[view]]
        args = list(search_terms(query))
        conditions.extend("search LIKE %s ESCAPE '!'" for _ in args)
        with closing(self.connect()) as db, db.cursor(cursor_factory=RealDictCursor) as cur:
            cur.execute(
                "SELECT seq::text AS id, owner, title AS name, length_m, ascent_m, shared, archived, "
                "start_lat, start_lon FROM library_tracks WHERE " + " AND ".join(conditions)
                + " ORDER BY seq DESC LIMIT %s OFFSET %s", (*args, PAGE_SIZE + 1, offset))
            rows = cur.fetchall()
        return {"tracks": rows[:PAGE_SIZE], "has_more": len(rows) > PAGE_SIZE}

    def admin_edit(self, seq, action, name=None):
        with closing(self.connect()) as db, db, db.cursor() as cur:
            cur.execute("SELECT title,search,archived,owner,digest FROM library_tracks WHERE seq=%s FOR UPDATE", (seq,))
            row = cur.fetchone()
            if not row:
                return False
            title, aliases, archived, owner, digest = row
            if action == "rename":
                # Keep aliases from the GPX and the original upload filename across renames.
                aliases = aliases.removeprefix(title.casefold() + " ")
                cur.execute("UPDATE library_tracks SET title=%s, search=%s WHERE seq=%s",
                            (name, name.casefold() + " " + aliases, seq))
            elif action in ("share", "unshare"):
                if archived:
                    raise ArchivedTrack()
                self._set_shared(cur, owner, digest, action == "share")
            elif action == "archive":
                cur.execute("UPDATE library_tracks SET shared=false, archived=true WHERE seq=%s", (seq,))
            elif action == "restore":
                cur.execute("UPDATE library_tracks SET archived=false WHERE seq=%s", (seq,))
            else:
                raise ValueError("Unknown edit")
        return True

    def admin_shape(self, seq):
        with closing(self.connect()) as db, db.cursor() as cur:
            cur.execute("SELECT ST_AsGeoJSON(ST_Simplify(path::geometry,0.0001,true)) FROM library_tracks "
                        "WHERE seq=%s", (seq,))
            row = cur.fetchone()
        return json.loads(row[0]) if row else None

    def admin_download(self, seq):
        with closing(self.connect()) as db, db.cursor() as cur:
            cur.execute("SELECT title,digest FROM library_tracks WHERE seq=%s", (seq,))
            row = cur.fetchone()
        if row:
            title, digest = row
            return title, self.read_object(self.key(digest), digest)
        return None
