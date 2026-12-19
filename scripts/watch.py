"""Daily official-source text hash watcher for country spend-control rule packs.

Fetches official source pages declared in sources.lock.json, strips HTML markup,
computes SHA-256 digests, writes dated change records under watch/<country>/<YYYY-MM-DD>.json
and watch/latest.json only when text changes, and never edits packs/<country>/rules.json.
"""

from __future__ import annotations

import argparse
import datetime as dt
import difflib
import hashlib
import html
import json
import os
import re
import sys
import urllib.request
from html.parser import HTMLParser
from pathlib import Path
from typing import Any


class _TextExtractor(HTMLParser):
    def __init__(self) -> None:
        super().__init__()
        self._skip_depth = 0
        self._chunks: list[str] = []

    def handle_starttag(self, tag: str, attrs: list[tuple[str, str | None]]) -> None:
        t = tag.lower()
        if t in ("script", "style", "noscript"):
            self._skip_depth += 1
        elif t in ("p", "div", "li", "br", "tr", "h1", "h2", "h3", "h4", "section", "article"):
            self._chunks.append("\n")

    def handle_endtag(self, tag: str) -> None:
        t = tag.lower()
        if t in ("script", "style", "noscript") and self._skip_depth > 0:
            self._skip_depth -= 1
        elif t in ("p", "div", "li", "tr", "h1", "h2", "h3", "h4", "section", "article"):
            self._chunks.append("\n")

    def handle_data(self, data: str) -> None:
        if self._skip_depth == 0:
            self._chunks.append(data)

    def text(self) -> str:
        raw = html.unescape("".join(self._chunks))
        lines = [re.sub(r"[ \t]+", " ", line).strip() for line in raw.splitlines()]
        cleaned = [line for line in lines if line]
        return "\n".join(cleaned)


def strip_markup(data: bytes) -> str:
    raw = data.decode("utf-8", errors="replace")
    if "<" not in raw or ">" not in raw:
        return raw.strip() if "\n" in raw else raw
    parser = _TextExtractor()
    parser.feed(raw)
    parser.close()
    return parser.text()


def sha256_bytes(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def sha256_text(text: str) -> str:
    return hashlib.sha256(text.encode("utf-8")).hexdigest()


def fetch_url_bytes(url: str, timeout: int = 20) -> bytes:
    req = urllib.request.Request(
        url,
        headers={"User-Agent": "card-spend-control-guard-watcher/1.0"},
    )
    with urllib.request.urlopen(req, timeout=timeout) as resp:
        return resp.read()


def _diff_lines(old_lines: list[str], new_lines: list[str]) -> list[str]:
    if not old_lines:
        return new_lines[:20]
    diff = [
        line
        for line in difflib.unified_diff(old_lines, new_lines, lineterm="", n=0)
        if (line.startswith("+") or line.startswith("-")) and not line.startswith(("+++", "---"))
    ]
    return diff[:30]


def _write_watch_artifacts(watch_dir: Path, changed: list[dict[str, Any]], check_date: str) -> list[str]:
    written: list[str] = []
    by_country: dict[str, list[dict[str, Any]]] = {}
    for entry in changed:
        cc = str(entry.get("country") or "default").lower()
        by_country.setdefault(cc, []).append(entry)

    for cc, entries in sorted(by_country.items()):
        cdir = watch_dir / cc
        cdir.mkdir(parents=True, exist_ok=True)
        out_file = cdir / f"{check_date}.json"
        payload = {"date": check_date, "country": cc.upper(), "updates": entries}
        out_file.write_text(json.dumps(payload, indent=2) + "\n", encoding="utf-8")
        written.append(str(out_file))

    latest_path = watch_dir / "latest.json"
    existing: dict[str, Any] = {}
    if latest_path.is_file():
        try:
            existing = json.loads(latest_path.read_text(encoding="utf-8"))
        except Exception:
            existing = {}
    countries = existing.get("countries") if isinstance(existing.get("countries"), dict) else {}
    for cc, entries in sorted(by_country.items()):
        key = cc.upper()
        countries[key] = {
            "latest_change_date": check_date,
            "url": entries[0]["url"],
            "changed_ids": [e["id"] for e in entries],
        }
    latest_payload = {"updated_on": check_date, "countries": countries}
    latest_path.parent.mkdir(parents=True, exist_ok=True)
    latest_path.write_text(json.dumps(latest_payload, indent=2) + "\n", encoding="utf-8")
    written.append(str(latest_path))
    return written


def check_sources(
    lock_path: Path,
    watch_dir: Path | None = None,
    date_str: str | None = None,
) -> dict[str, Any]:
    lock = json.loads(lock_path.read_text(encoding="utf-8"))
    check_date = date_str or dt.datetime.now(dt.timezone.utc).strftime("%Y-%m-%d")
    changed: list[dict[str, Any]] = []
    errors: list[dict[str, str]] = []
    unchanged_count = 0

    for item in lock.get("sources", []):
        src_id = item["id"]
        country = str(item.get("country") or "default").upper()
        url = item["url"]
        expected = item.get("sha256", "")
        old_lines = [str(x) for x in item.get("text_lines", [])] if isinstance(item.get("text_lines"), list) else []
        try:
            text = strip_markup(fetch_url_bytes(url))
            current = sha256_text(text)
            if current != expected:
                new_lines = text.splitlines()
                changed.append(
                    {
                        "id": src_id,
                        "country": country,
                        "url": url,
                        "old_hash": expected,
                        "new_hash": current,
                        "expected_sha256": expected,
                        "current_sha256": current,
                        "changed_lines": _diff_lines(old_lines, new_lines),
                    }
                )
            else:
                unchanged_count += 1
        except Exception as exc:
            errors.append({"id": src_id, "country": country, "url": url, "error": str(exc)})

    written_files: list[str] = []
    if changed and watch_dir is not None:
        written_files = _write_watch_artifacts(watch_dir, changed, check_date)

    return {
        "date": check_date,
        "unchanged_count": unchanged_count,
        "changed": changed,
        "errors": errors,
        "written_files": written_files,
        "requires_human_review": bool(changed),
    }


def update_lock(lock_path: Path) -> dict[str, Any]:
    lock = json.loads(lock_path.read_text(encoding="utf-8"))
    for item in lock.get("sources", []):
        text = strip_markup(fetch_url_bytes(item["url"]))
        item["sha256"] = sha256_text(text)
        item["text_lines"] = text.splitlines()[:200]
    lock_path.write_text(json.dumps(lock, indent=2) + "\n", encoding="utf-8")
    return lock


def _append_step_summary(report: dict[str, Any]) -> None:
    summary_file = os.environ.get("GITHUB_STEP_SUMMARY", "").strip()
    if not summary_file:
        return
    lines = [
        f"### Daily Official Source Watch ({report['date']})",
        f"- Unchanged: {report['unchanged_count']}, Changed: {len(report['changed'])}, Fetch errors: {len(report['errors'])}",
    ]
    for err in report["errors"]:
        lines.append(f"- Retry tomorrow `{err['id']}` ({err['url']}): {err['error']}")
    for chg in report["changed"]:
        lines.append(f"- Source changed `{chg['id']}` ({chg['country']}): human review required")
    with open(summary_file, "a", encoding="utf-8") as fh:
        fh.write("\n".join(lines) + "\n")


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Check official rule sources")
    parser.add_argument("--lock", default="sources.lock.json")
    parser.add_argument("--watch-dir", default="")
    parser.add_argument("--date", default="")
    parser.add_argument("--update", action="store_true")
    args = parser.parse_args(argv)

    lock_path = Path(args.lock)
    if args.update:
        updated = update_lock(lock_path)
        print(json.dumps(updated, indent=2))
        return 0

    wdir = Path(args.watch_dir) if args.watch_dir else None
    report = check_sources(lock_path, watch_dir=wdir, date_str=args.date or None)
    _append_step_summary(report)
    print(json.dumps(report, indent=2))
    return 0


if __name__ == "__main__":
    sys.exit(main())
