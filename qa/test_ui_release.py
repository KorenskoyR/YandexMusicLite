"""The UI path must reject scope creep, stale reviews and mismatched builds."""
import hashlib
import json
import os
from pathlib import Path
import sys
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch

import policy
import release
import ui_release as ui


class UiReleaseTest(unittest.TestCase):
    head = "b" * 40
    parent = "c" * 40
    screen = policy.UI + "presentation/settings/SettingsSheet.kt"
    strings = "app/src/main/res/values/ui_123.xml"

    def test_exact_introduction_only(self):
        diff = ("M\0qa/policy.py\0M\0qa/release.py\0A\0qa/test_ui_release.py\0"
                "A\0qa/ui_release.py\0A\0qa/ui_scope.json\0")
        for change in (diff, diff + "M\0app/build.gradle.kts\0", diff.replace("A", "M"),
                       diff + "M\0.github/workflows/release.yml\0", "M\0qa/release.py\0"):
            with self.subTest(change=change), patch.object(ui, "command", side_effect=[self.parent, change]):
                self.assertEqual(ui.build_commit(self.head), self.parent if change == diff else self.head)
        with patch.object(ui, "command", return_value=self.parent + " " + "d" * 40):
            self.assertEqual(ui.build_commit(self.head), self.head)

    def test_surface(self):
        good = [self.screen, self.strings, ui.SCOPE, "app/src/test/screenshots/settings.png", "docs/index.html"]
        self.assertEqual(ui.screen_path(good), self.screen)
        for path in ["app/src/main/AndroidManifest.xml", policy.UI + "data/Storage.kt", "qa/release.py",
                     "app/build.gradle.kts", self.screen + ".kt", "app/src/main/res/values/styles.xml"]:
            with self.subTest(path=path), self.assertRaises(ValueError):
                ui.screen_path([*good, path])
        for path in ["player/Panel.kt", "AudioPanel.kt", "AccountSettings.kt", "PanelViewModel.kt"]:
            with self.subTest(path=path), self.assertRaises(ValueError):
                ui.screen_path([policy.UI + "presentation/" + path])

    def test_tree_size_and_string_resources(self):
        trees = dict(base="a" * 40, reviewed="b" * 40)
        text = '<resources><string name="a">new</string></resources>'
        def profile(record=trees, size=23, resource=text):
            with patch.object(ui, "build_commit", return_value=self.head), \
                    patch.object(ui, "changed_paths", return_value=[self.screen, self.strings]), \
                    patch.object(ui, "command", side_effect=[*trees.values(), json.dumps(record),
                                 f"10\t{size}\t{self.screen}", text, resource]):
                return ui.ui_profile("1.2.3", self.head)
        self.assertEqual(profile()["source"], self.head)
        for options in (dict(record=dict(trees, reviewed=self.parent)), dict(size=71),
                        dict(resource="<resources><bool/></resources>")):
            with self.subTest(options=options), self.assertRaises(ValueError):
                profile(**options)

    def test_control_release_cannot_opt_in(self):
        with patch.object(policy, "command", return_value="v1.17.6\nv1.17.5\nv1.17.0"), \
                patch.object(policy, "changed_paths", return_value=[self.screen]):
            self.assertTrue(policy.plan("1.17.7", self.head)["shadow"])
            with self.assertRaises(ValueError):
                policy.plan("1.17.7", self.head, ui=True)

    def test_artifact_must_match_both_tag_and_build(self):
        actual = dict(sha256="f" * 64, version="1.2.3", code=42, certificate="a" * 64)
        approval = (dict(source=self.parent), "123", actual["sha256"], "d"*64)
        with TemporaryDirectory() as tmp, patch.object(release, "ROOT", Path(tmp)), \
                patch.object(release, "approval", return_value=approval), \
                patch.object(release, "command", return_value=self.head), \
                patch.object(release, "inspect_candidate", return_value=actual), \
                patch.dict(os.environ, GITHUB_REF_NAME="v1.2.3"), \
                patch.object(sys, "argv", ["release.py", "verify", "old.apk", "123", actual["sha256"]]):
            manifest = Path(tmp) / "release_artifacts" / "candidate.json"
            manifest.parent.mkdir()
            good = dict(**actual, commit=self.parent, run="123")
            manifest.write_text(json.dumps(good))
            release.verify_download()
            for change in (dict(commit=self.head), dict(sha256="b"*64), dict(run="124")):
                manifest.write_text(json.dumps({**good, **change}))
                with self.subTest(change=change), self.assertRaises(ValueError):
                    release.verify_download()

    def test_ci_failure_cannot_promote(self):
        with patch.object(ui, "command", return_value='{"workflow_runs":[]}'), self.assertRaises(ValueError):
            ui.verify_ci("example/project", self.head)
        with patch.object(ui, "command", side_effect=['{"workflow_runs":[{"id":1}]}',
                         '{"total_count":5,"jobs":[]}']), self.assertRaises(ValueError):
            ui.verify_ci("example/project", self.head)

    def test_review_and_build_are_bound_to_approval(self):
        profile = dict(risk="ui", source=self.parent)
        proofs = {k: hashlib.sha256(k.encode()).hexdigest() for k in ui.EVIDENCE}
        data = dict(profile=profile, level="none", status="PASS", unavailable=[], decision=None,
                    checks=proofs, commit=self.head, apk="a"*64, run="42", report="f"*64)
        def approval(**changes):
            receipt = json.dumps({**data, **changes})
            checksum = hashlib.sha256(receipt.encode()).hexdigest()
            body = f"YML-QA-v2 42 {data['apk']} {checksum}\n\n{receipt}"
            return release.validate_approval(body, self.head, profile)
        self.assertEqual(approval()[0], "42")
        for key in ui.EVIDENCE:
            with self.subTest(key=key), self.assertRaises(ValueError):
                approval(checks={k: v for k, v in proofs.items() if k != key})
        for change in [dict(status="BLOCKED"), dict(status="REVIEW"), dict(commit=self.parent),
                       dict(profile=dict(profile, source=self.head)), dict(checks=dict.fromkeys(proofs, "1"*64))]:
            with self.subTest(change=change), self.assertRaises(ValueError):
                approval(**change)
