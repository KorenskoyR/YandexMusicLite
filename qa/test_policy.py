"""Offline checks for CI provenance and release scope."""
import hashlib
import json
import os
import unittest
from io import BytesIO
from pathlib import Path
from tempfile import TemporaryDirectory
from unittest.mock import patch

import ci_guard
import policy
import robolectric


class PolicyTest(unittest.TestCase):
    def test_scope(self):
        small = "app/src/main/res/values/strings.xml"
        ui = "app/src/main/java/com/korenskoy/yandexmusic/presentation/"
        self.assertEqual(policy.classify([small]), "small")
        self.assertEqual(policy.classify([ui + "settings/Dialog.kt"]), "standard")
        for path in ["unknown", "app/src/main/AndroidManifest.xml", ui + "account/Login.kt",
                     ui + "player/Audio.kt", ui + "settings/AuthViewModel.kt", "app/build.gradle.kts"]:
            with self.subTest(path=path):
                self.assertEqual(policy.classify([small, path]), "large")

    def test_hardware(self):
        self.assertEqual(policy.physical([policy.UI+"data/network/Api.kt"], "large"), [])
        self.assertEqual(policy.physical([policy.UI+"data/cache/Downloads.kt"], "large"), ["usbRemoval"])
        self.assertIn("btSco", policy.physical([policy.UI+"data/player/Player.kt"], "large"))
        self.assertEqual(policy.physical(["unknown"], "large"), policy.HARDWARE)

    def test_small_and_standard_receipts(self):
        for risk, scenarios in (("small", 0), ("standard", 10)):
            profile = dict(policy.scope(risk, 2), bases=["1.17.6"])
            data = dict(profile=profile, level=profile["level"], status="PASS", unavailable=[], decision=None,
                        checks=dict(host=117020, playback=4, upgrades=1, endurance=scenarios,
                                    manual=len(policy.reviews(profile)), smoke=len(profile["apis"])))
            policy.check_receipt(data, profile)
            with self.assertRaises(ValueError):
                policy.check_receipt(data, policy.scope(risk, 1))
            with self.assertRaises(ValueError):
                policy.check_receipt(dict(data, status="REVIEW", unavailable=["incident_review"], decision="a"*64),
                                     profile)

    def test_shadow(self):
        for count in (0, 1, 4):
            scope = policy.scope("small", count)
            self.assertTrue(scope["shadow"])
            self.assertEqual(len(scope["apis"]), 13)
            self.assertEqual(scope["upgrades"], 3)
        for risk, size in (("small", 3), ("standard", 5), ("large", 13)):
            scope = policy.scope(risk, 2)
            self.assertEqual(len(scope["apis"]), size)
            self.assertTrue({25, 35, 37} <= set(scope["apis"]))


class TrustedCiTest(unittest.TestCase):
    def test_failed_only_rerun(self):
        old = dict(name="Lint", run_id=42, head_sha="a"*40, run_attempt=1,
                   started_at="start", completed_at="end", conclusion="success")
        copied = dict(old, run_attempt=2)
        rerun = dict(copied, started_at="later")
        self.assertEqual(ci_guard.original_attempt(copied, [old, copied]), 1)
        self.assertEqual(ci_guard.original_attempt(rerun, [old, rerun]), 2)

    def test_runner_and_cache_proof(self):
        repo, sha = "a/b", "a" * 40
        run = dict(repository=dict(full_name=repo), head_repository=dict(full_name=repo),
                   path=".github/workflows/ci.yml", head_branch="main", head_sha=sha,
                   event="push", status="completed", conclusion="success", id=42)
        jobs = [dict(name=name, conclusion="success", status="completed", run_id=42, head_sha=sha,
                     started_at="2026-01-01T00:00:00Z", completed_at="2026-01-01T00:01:00Z", run_attempt=1)
                for name in ci_guard.REQUIRED]
        proofs = [dict(name=f"env-{group}-1-toolset", expired=False, size_in_bytes=22)
                  for group in ("Unit", "Lint", "Static")]

        def gh(*args):
            if args[0] == "git" or args[-1] == ".sha":
                return sha
            if "/runs?" in args[-1]:
                return json.dumps(dict(workflow_runs=[run]))
            if "/jobs?" in args[-1]:
                return json.dumps(dict(total_count=len(jobs), jobs=jobs))
            return json.dumps(dict(artifacts=proofs))

        with patch.dict(os.environ, GITHUB_SHA=sha, GITHUB_REF="refs/heads/main", GITHUB_REPOSITORY=repo), \
                patch.object(ci_guard, "command", side_effect=gh), patch.object(ci_guard.time, "time", return_value=1767225750), \
                patch.object(ci_guard, "toolchain", return_value="toolset"), patch("builtins.print"):
            ci_guard.verify()
            proofs[0]["expired"] = True
            with self.assertRaises(ValueError):
                ci_guard.verify()
            proofs[0].update(expired=False, name="env-Unit-1-other")
            with self.assertRaises(ValueError):
                ci_guard.verify()

    def test_provenance(self):
        repo, sha = "a/b", "a" * 40
        run = dict(repository=dict(full_name=repo), head_repository=dict(full_name=repo),
                   path=".github/workflows/ci.yml", head_branch="main", head_sha=sha,
                   event="push", status="completed", conclusion="success", id=42)
        jobs = [dict(name=name, conclusion="success", status="completed", run_id=42, head_sha=sha,
                     started_at="2026-01-01T00:00:00Z")
                for name in ci_guard.REQUIRED]

        def check(data=run, group=jobs, now=1767225601):
            ci_guard.validate(data, group, repo, sha, now)

        check()
        for key in run:
            with self.subTest(key=key), self.assertRaises((ValueError, TypeError)):
                check(dict(run, **{key: {} if "repository" in key else "other"}))
        for group in [jobs[1:], jobs + jobs[:1], [dict(jobs[0], conclusion="skipped"), *jobs[1:]]]:
            with self.assertRaises(ValueError):
                check(group=group)
        with self.assertRaises(ValueError):
            check(now=1767225601 + 86400)


class CacheTest(unittest.TestCase):
    def test_repair_only_bad_file(self):
        with TemporaryDirectory() as tmp:
            target = Path(tmp) / "sample.jar"
            target.write_bytes(b"bad")
            expected = hashlib.sha512(b"ok").hexdigest()
            with patch("robolectric.urlopen", side_effect=[BytesIO(b"bad"), BytesIO(b"ok")]) as fetch, \
                    patch("robolectric.time.sleep"):
                for _ in range(2):
                    robolectric.ensure(target, "unused", expected)
                self.assertEqual(fetch.call_count, 2)
                self.assertEqual(target.read_bytes(), b"ok")
                self.assertEqual(Path(str(target)+".sha512").read_text().strip(), expected)


if __name__ == "__main__":
    unittest.main()
