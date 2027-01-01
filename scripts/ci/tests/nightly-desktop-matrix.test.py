#!/usr/bin/env python3
# SPDX-License-Identifier: Unlicense
"""Pin scheduled and manual target selection in nightly.yml's desktop matrix.

This fixture checks the workflow text and decoded fromJSON choices; it is not
workflow evidence itself.
"""

import json
import re
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[3]
WORKFLOW = ROOT / ".github/workflows/nightly.yml"


def _job_block(source, name):
    """Return one top-level job block from nightly.yml."""
    marker = f"\n  {name}:\n"
    assert marker in source, f"job {name} missing from nightly.yml"
    body = source.split(marker, 1)[1]
    end = re.search(r"\n  [a-zA-Z][a-zA-Z0-9_-]*:", body)
    return body[: end.start()] if end else body


class NightlyDesktopMatrixTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.source = WORKFLOW.read_text(encoding="utf-8")
        cls.job = _job_block(cls.source, "desktop-matrix")

    def rows(self, event):
        matrix = self.job.split("      matrix:\n", 1)[1].split("\n    runs-on:", 1)[0]
        expression = re.search(
            r"^        include: (\$\{\{[^\n]+\}\})$", matrix, re.MULTILINE
        )
        self.assertIsNotNone(
            expression, "desktop-matrix must select its include rows by event"
        )
        self.assertIn("github.event_name == 'schedule'", expression.group(1))
        choices = re.findall(r"fromJSON\('([^']+)'\)", expression.group(1))
        self.assertEqual(2, len(choices))
        return json.loads(choices[0 if event == "schedule" else 1])

    def test_schedule_keeps_windows_and_linux_without_macos(self):
        self.assertEqual(
            [
                {
                    "target": "windows-x64",
                    "runs-on": "windows-2025",
                    "timeout-minutes": 150,
                },
                {"target": "linux-x64", "runs-on": "ubuntu-24.04"},
                {"target": "linux-arm64", "runs-on": "ubuntu-24.04-arm"},
            ],
            self.rows("schedule"),
        )

    def test_manual_dispatch_keeps_all_four_targets(self):
        self.assertIn(
            "if: inputs.scope == '' || inputs.scope == 'full' || "
            "inputs.scope == 'desktop'",
            self.job,
        )
        self.assertEqual(
            [
                {
                    "target": "windows-x64",
                    "runs-on": "windows-2025",
                    "timeout-minutes": 150,
                },
                {"target": "macos-arm64", "runs-on": "macos-15"},
                {"target": "linux-x64", "runs-on": "ubuntu-24.04"},
                {"target": "linux-arm64", "runs-on": "ubuntu-24.04-arm"},
            ],
            self.rows("workflow_dispatch"),
        )


if __name__ == "__main__":
    unittest.main()
