"""Daily official-source hash watcher for country spend-control rule packs.

Compares live SHA-256 digests of official regulatory and ISO standards pages against
sources.lock.json. Any change opens a human-review issue/report; rules under
packs/<country>/rules.json are never mutated automatically.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import sys
import urllib.request
from pathlib import Path


def sha256_bytes(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def fetch_url_bytes(url: str, timeout: int = 20) -> bytes:
    req = urllib.request.Request(
        url,
        headers={"User-Agent": "card-spend-control-guard-watcher/1.0"},
    )
    with urllib.request.urlopen(req, timeout=timeout) as resp:
        return resp.read()


def check_sources(lock_path: Path) -> dict:
    lock = json.loads(lock_path.read_text(encoding="utf-8"))
    changed = []
    errors = []
    unchanged_count = 0

    for item in lock.get("sources", []):
        src_id = item["id"]
        url = item["url"]
        expected = item.get("sha256", "")
        try:
            current = sha256_bytes(fetch_url_bytes(url))
            if current != expected:
                changed.append(
                    {
                        "id": src_id,
                        "url": url,
                        "expected_sha256": expected,
                        "current_sha256": current,
                    }
                )
            else:
                unchanged_count += 1
        except Exception as exc:
            errors.append({"id": src_id, "url": url, "error": str(exc)})

    return {
        "unchanged_count": unchanged_count,
        "changed": changed,
        "errors": errors,
        "requires_human_review": bool(changed),
    }


def update_lock(lock_path: Path) -> dict:
    lock = json.loads(lock_path.read_text(encoding="utf-8"))
    for item in lock.get("sources", []):
        item["sha256"] = sha256_bytes(fetch_url_bytes(item["url"]))
    lock_path.write_text(json.dumps(lock, indent=2) + "\n", encoding="utf-8")
    return lock


def main() -> int:
    parser = argparse.ArgumentParser(description="Check official rule sources")
    parser.add_argument("--lock", default="sources.lock.json")
    parser.add_argument("--update", action="store_true")
    args = parser.parse_args()

    lock_path = Path(args.lock)
    if args.update:
        updated = update_lock(lock_path)
        print(json.dumps(updated, indent=2))
        return 0

    report = check_sources(lock_path)
    print(json.dumps(report, indent=2))
    if report["errors"]:
        return 2
    return 0


if __name__ == "__main__":
    sys.exit(main())
