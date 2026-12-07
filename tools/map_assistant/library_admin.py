"""Provision and migrate the map gateway track library."""

import argparse
import getpass
import hashlib
import json
import os
import sqlite3
from contextlib import closing
from pathlib import Path

import boto3
from botocore import UNSIGNED
from botocore.config import Config
from botocore.exceptions import ClientError

from track_catalog import CONFIG_PATH, LOCAL_DSN, PRIMARY_OWNER, TrackCatalog
from track_library import describe_gpx


def configure(path):
    print("Enter credentials for a private S3 bucket. The service needs GetObject and PutObject under track-library/.")
    with open("/dev/tty") as keyboard, open("/dev/tty", "w") as tty:
        def ask(label, default=""):
            print(label + (f" [{default}]" if default else "") + ": ", end="", file=tty, flush=True)
            value = keyboard.readline()
            if not value:
                raise SystemExit("Input closed")
            return value.strip() or default

        settings = {
            "endpoint": ask("S3 endpoint", "https://jp-tyo-1.linodeobjects.com"),
            "region": ask("S3 region", "jp-tyo-1"),
            "bucket": ask("Private bucket name"),
            "access_key": getpass.getpass("S3 access key: ", stream=tty),
            "secret_key": getpass.getpass("S3 secret key: ", stream=tty),
        }
    TrackCatalog.from_config(settings)
    with path.open("x") as f:
        json.dump(settings, f)


def check_objects(catalog, settings):
    # A fixed, non-sensitive probe also detects public bucket policies overriding object defaults.
    data = b"Organic Maps GPX storage check"
    digest = hashlib.sha256(data).hexdigest()
    key = catalog.key(digest)
    catalog.put(key, data)
    catalog.read_object(key, digest)
    public = boto3.client("s3", endpoint_url=settings["endpoint"], region_name=settings["region"],
                          config=Config(signature_version=UNSIGNED, connect_timeout=5, read_timeout=10))
    try:
        with closing(public.get_object(Bucket=catalog.bucket, Key=key)["Body"]):
            pass
    except ClientError as exc:
        if exc.response["ResponseMetadata"]["HTTPStatusCode"] not in (401, 403, 404):
            raise
    else:
        raise ValueError("Anonymous access succeeded. Make the track-library prefix private before uploading GPX.")


def migrate(catalog, source):
    count = 0
    with closing(sqlite3.connect(source.resolve().as_uri() + "?mode=ro", uri=True)) as old:
        for digest, title, search, length, ascent, lat, lon, data in old.execute(
            "SELECT id,title,search,length_m,ascent_m,start_lat,start_lon,gpx FROM tracks ORDER BY rowid"
        ):
            if hashlib.sha256(data).hexdigest() != digest:
                raise ValueError(f"Legacy GPX checksum mismatch: {digest}")
            _, geometry = describe_gpx(data, title)
            catalog.save(PRIMARY_OWNER, digest, data, (title, search, length, ascent, lat, lon), geometry, verify=True)
            count += 1
    return count


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action", choices=("configure", "db-type", "prepare", "migrate"))
    parser.add_argument("--config", type=Path, default=CONFIG_PATH)
    parser.add_argument("--legacy", type=Path)
    args = parser.parse_args()
    if args.action == "configure":
        os.umask(0o077)
        configure(args.config)
        return
    settings = json.loads(args.config.read_text())
    if args.action == "db-type":
        print("local" if settings.get("database_dsn", LOCAL_DSN) == LOCAL_DSN else "external")
        return
    catalog = TrackCatalog.from_config(settings)
    if args.action == "prepare":
        catalog.initialize()
        check_objects(catalog, settings)
    else:
        if not args.legacy:
            parser.error("migrate requires --legacy")
        print(f"Verified {migrate(catalog, args.legacy)} legacy GPX files")


if __name__ == "__main__":
    main()
