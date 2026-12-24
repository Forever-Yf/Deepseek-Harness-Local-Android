"""Exercise the emergency fixer through its real dry-run and --apply entry point."""

import json
from pathlib import Path
import subprocess
import sys
from tempfile import TemporaryDirectory
import unittest


FIX = Path(__file__).with_name("fix-workspace-registry.py")


def registry():
    return {
        "unit": {"name": "workspace", "version": 2},
        "global": {"workspaceIds": ["b", "a"], "defaultWorkspaceId": "a"},
        "tables": {"workspaces": {
            "a": {"path": "/same/", "sessionIds": ["old"]},
            "b": {"path": "/same", "sessionIds": ["new"]},
        }},
    }


class WorkspaceFixerTest(unittest.TestCase):
    def setUp(self):
        temp = TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.file = Path(temp.name) / "workspace.json"

    def invoke(self, *args):
        return subprocess.run([sys.executable, str(FIX), "--file", str(self.file), *args],
                              capture_output=True, text=True)

    def refused(self, text):
        self.file.write_text(text, encoding="utf-8")
        for args in ([], ["--apply"]):
            result = self.invoke(*args)
            self.assertEqual(2, result.returncode, result.stderr)
            self.assertIn("refusing", result.stderr)
            self.assertEqual(text, self.file.read_text(encoding="utf-8"))
            self.assertEqual([self.file], list(self.file.parent.iterdir()))

    def test_v3_and_interrupted_upgrade_are_never_repaired_as_v2(self):
        doc = registry()
        doc["unit"]["version"] = 3
        self.refused(json.dumps(doc))
        envs = doc["tables"]["environments"] = {}
        for key, row in doc["tables"]["workspaces"].items():
            row.pop("path")
            row["defaultEnvironmentId"] = key
            envs[key] = {"resources": [{"kind": "dir", "path": "/same"}], "createdAt": "c", "updatedAt": "u"}
            self.refused(json.dumps(doc))

    def test_ambiguous_records_and_duplicate_json_keys_preserve_original_bytes(self):
        for bad in (None, "", 3, [], "   ", "/a\x00b"):
            doc = registry()
            doc["tables"]["workspaces"]["b"]["path"] = bad
            self.refused(json.dumps(doc))
        doc = registry()
        doc["tables"]["workspaces"]["a"]["defaultEnvironmentId"] = "env"
        self.refused(json.dumps(doc))
        doc = registry()
        doc.pop("unit")
        self.refused(json.dumps(doc))
        self.refused(json.dumps(registry()).replace('"version": 2', '"version": 3, "version": 2'))

    def test_v2_requires_explicit_apply_and_keeps_order_history_and_backup(self):
        original = json.dumps(registry())
        self.file.write_text(original, encoding="utf-8")
        self.assertEqual(0, self.invoke().returncode)
        self.assertEqual(original, self.file.read_text(encoding="utf-8"))
        self.assertEqual(0, self.invoke("--apply").returncode)
        doc = json.loads(self.file.read_text(encoding="utf-8"))
        self.assertEqual(["b"], doc["global"]["workspaceIds"])
        self.assertEqual("b", doc["global"]["defaultWorkspaceId"])
        self.assertEqual(["new", "old"], doc["tables"]["workspaces"]["b"]["sessionIds"])
        backups = list(self.file.parent.glob("workspace.json.before-dedupe-*"))
        self.assertEqual(1, len(backups))
        self.assertEqual(original, backups[0].read_text(encoding="utf-8"))


if __name__ == "__main__":
    unittest.main()
