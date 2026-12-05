import json
import tempfile
import unittest
from pathlib import Path
from unittest import mock

from scripts import watch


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
                                "url": "https://www.pdpc.gov.sg/data-protection-obligations",
                                "sha256": watch.sha256_bytes(b"v1"),
                            },
                            {
                                "id": "rfc9562",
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

    def test_handles_fetch_error_without_modifying_packs(self):
        with tempfile.TemporaryDirectory() as tmp:
            lock_path = Path(tmp) / "sources.lock.json"
            lock_path.write_text(
                json.dumps(
                    {
                        "sources": [
                            {
                                "id": "broken",
                                "url": "https://example.invalid/rules",
                                "sha256": "0" * 64,
                            }
                        ]
                    }
                )
            )

            with mock.patch.object(
                watch,
                "fetch_url_bytes",
                side_effect=RuntimeError("network timeout"),
            ):
                report = watch.check_sources(lock_path)

            self.assertEqual(len(report["errors"]), 1)
            self.assertEqual(report["errors"][0]["id"], "broken")


if __name__ == "__main__":
    unittest.main()
