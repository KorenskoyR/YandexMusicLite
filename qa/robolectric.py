"""Warm the pinned Robolectric Maven cache, independently retrying each file."""
from concurrent.futures import ThreadPoolExecutor
import hashlib
from http.client import HTTPException
import json
from pathlib import Path
import shutil
import sys
import tempfile
import time
from urllib.request import urlopen


def valid(path, expected):
    if not path.is_file():
        return False
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha512").hexdigest() == expected


def ensure(path, url, expected, offline=False):
    checksum = Path(str(path) + ".sha512")
    if not valid(path, expected):
        if offline:
            raise ValueError(f"Missing or corrupt {path.name}")
        path.parent.mkdir(parents=True, exist_ok=True)
        for attempt in range(4):
            try:
                with tempfile.TemporaryDirectory(dir=path.parent) as tmp:
                    part = Path(tmp) / path.name
                    with urlopen(url, timeout=60) as source, part.open("wb") as target:
                        shutil.copyfileobj(source, target, 1024 * 1024)
                    if not valid(part, expected):
                        raise OSError("SHA-512 mismatch: " + path.name)
                    part.replace(path)
                break
            except (OSError, HTTPException):
                if attempt == 3:
                    raise
                time.sleep(2 ** attempt)
    if not checksum.exists() or checksum.read_bytes().strip() != expected.encode():
        if offline:
            raise ValueError(f"Invalid checksum file for {path.name}")
        checksum.write_bytes(expected.encode())


def main(offline):
    base = "org/robolectric/android-all-instrumented"
    pins = json.loads(Path(__file__).with_suffix(".json").read_text())
    with ThreadPoolExecutor(max_workers=3) as pool:
        pending = []
        for version, artifacts in pins.items():
            for ext, digest in artifacts.items():
                rel = f"{base}/{version}/android-all-instrumented-{version}.{ext}"
                pending.append(pool.submit(ensure, Path.home()/".m2/repository"/rel,
                                           "https://repo.maven.apache.org/maven2/" + rel, digest, offline))
        for job in pending:
            job.result()
    print(f"Verified {len(pending)} artifacts")


if __name__ == "__main__":
    main(sys.argv[1:] == ["--check"])
