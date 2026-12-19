import json
import os
import tempfile
import unittest
from pathlib import Path
from unittest import mock

from scripts import watch

FIXTURE_HTML = Path(__file__).resolve().parent / "fixtures" / "source_page.html"


class WatchScriptTest(unittest.TestCase):
    def test_detects_changed_and_unchanged_sources(self):
        with tempfile.TemporaryDirectory() as tmp:
            lock_path = Path(tmp) / "sources.lock.json"
            lock_path.write_text(
                json.dumps(
                    {
                        "sources": [
                            {
                                "id": "pdpc",
                                "country": "SG",
                                "url": "https://www.pdpc.gov.sg/data-protection-obligations",
                                "sha256": watch.sha256_bytes(b"v1"),
                            },
                            {
                                "id": "rfc9562",
                                "country": "DEFAULT",
                                "url": "https://datatracker.ietf.org/doc/html/rfc9562",
                                "sha256": watch.sha256_bytes(b"same"),
                            },
                        ]
                    }
                )
            )

            with mock.patch.object(
                watch,
                "fetch_url_bytes",
                side_effect=[b"v2-changed", b"same"],
            ):
                report = watch.check_sources(lock_path)

            self.assertEqual(len(report["changed"]), 1)
            self.assertEqual(report["changed"][0]["id"], "pdpc")
            self.assertEqual(report["unchanged_count"], 1)
            self.assertTrue(report["requires_human_review"])

    def test_html_fixture_unchanged_writes_nothing_under_watch(self):
        html_bytes = FIXTURE_HTML.read_bytes()
        clean_text = watch.strip_markup(html_bytes)
        with tempfile.TemporaryDirectory() as tmp:
            tmp_path = Path(tmp)
            watch_dir = tmp_path / "watch"
            lock_path = tmp_path / "sources.lock.json"
            lock_path.write_text(
                json.dumps(
                    {
                        "sources": [
                            {
                                "id": "sg_pdpc_obligations",
                                "country": "SG",
                                "url": "https://www.pdpc.gov.sg/data-protection-obligations",
                                "sha256": watch.sha256_text(clean_text),
                                "text_lines": clean_text.splitlines(),
                            }
                        ]
                    }
                ),
                encoding="utf-8",
            )
            with mock.patch.object(watch, "fetch_url_bytes", return_value=html_bytes):
                report = watch.check_sources(lock_path, watch_dir=watch_dir, date_str="2026-12-19")
            self.assertEqual(report["changed"], [])
            self.assertEqual(report["written_files"], [])
            self.assertFalse(watch_dir.exists())

    def test_html_fixture_one_line_change_writes_single_dated_file_and_latest(self):
        orig_html = FIXTURE_HTML.read_text(encoding="utf-8")
        orig_text = watch.strip_markup(orig_html.encode("utf-8"))
        changed_html = orig_html.replace("3 calendar days", "2 calendar days").encode("utf-8")
        with tempfile.TemporaryDirectory() as tmp:
            tmp_path = Path(tmp)
            watch_dir = tmp_path / "watch"
            lock_path = tmp_path / "sources.lock.json"
            lock_path.write_text(
                json.dumps(
                    {
                        "sources": [
                            {
                                "id": "sg_pdpc_obligations",
                                "country": "SG",
                                "url": "https://www.pdpc.gov.sg/data-protection-obligations",
                                "sha256": watch.sha256_text(orig_text),
                                "text_lines": orig_text.splitlines(),
                            }
                        ]
                    }
                ),
                encoding="utf-8",
            )
            with mock.patch.object(watch, "fetch_url_bytes", return_value=changed_html):
                report = watch.check_sources(lock_path, watch_dir=watch_dir, date_str="2026-12-19")

            dated_file = watch_dir / "sg" / "2026-12-19.json"
            latest_file = watch_dir / "latest.json"
            self.assertTrue(dated_file.is_file())
            self.assertTrue(latest_file.is_file())
            self.assertEqual(len(report["written_files"]), 2)
            dated_data = json.loads(dated_file.read_text(encoding="utf-8"))
            update = dated_data["updates"][0]
            self.assertEqual(update["url"], "https://www.pdpc.gov.sg/data-protection-obligations")
            self.assertNotEqual(update["old_hash"], update["new_hash"])
            self.assertTrue(any("2 calendar days" in line for line in update["changed_lines"]))
            latest_data = json.loads(latest_file.read_text(encoding="utf-8"))
            self.assertEqual(latest_data["countries"]["SG"]["latest_change_date"], "2026-12-19")

    def test_fetch_error_never_turns_red_and_logs_summary(self):
        with tempfile.TemporaryDirectory() as tmp:
            tmp_path = Path(tmp)
            lock_path = tmp_path / "sources.lock.json"
            summary_path = tmp_path / "summary.md"
            lock_path.write_text(
                json.dumps(
                    {
                        "sources": [
                            {
                                "id": "broken",
                                "country": "SG",
                                "url": "https://example.invalid/rules",
                                "sha256": "0" * 64,
                            }
                        ]
                    }
                ),
                encoding="utf-8",
            )

            with mock.patch.dict(os.environ, {"GITHUB_STEP_SUMMARY": str(summary_path)}), mock.patch.object(
                watch, "fetch_url_bytes", side_effect=RuntimeError("network timeout")
            ):
                rc = watch.main(["--lock", str(lock_path), "--date", "2026-12-19"])

            self.assertEqual(rc, 0)
            self.assertIn("Retry tomorrow `broken`", summary_path.read_text(encoding="utf-8"))


if __name__ == "__main__":
    unittest.main()
