"""Offline regression tests for publication controls."""
import policy
import hashlib
import json
import unittest
from pathlib import Path
from tempfile import TemporaryDirectory
from zipfile import ZipFile
from release import check_archive, check_run, check_upgrade, parse_tag, require, signer_certificate, validate_approval

SHA = "b" * 40
HASH = "c" * 64
TAG = f"YML-QA-v2 42 {HASH} {HASH}"


class GateTests(unittest.TestCase):
    def test_single_signer_build_tools_36_and_37(self):
        for prefix in ("Signer #1", "V3.0 Signer:"):
            with self.subTest(prefix=prefix):
                output = (f"{prefix} certificate DN: CN=Test\r\n"
                          f"{prefix} certificate SHA-256 digest: {HASH}\r\n"
                          f"{prefix} certificate SHA-1 digest: {'b' * 40}\r\n"
                          f"{prefix} certificate MD5 digest: {'a' * 32}")
                self.assertEqual(signer_certificate(output), HASH)

    def test_reject_ambiguous_or_malformed_signer(self):
        old = f"Signer #1 certificate SHA-256 digest: {HASH}"
        new = f"V3.0 Signer: certificate SHA-256 digest: {HASH}"
        for output in ("", old[:-1], old + "0", old[:-1] + "z", old.replace("#1", "#2"),
                       "unknown " + old, old + "\n" + old, new + "\n" + new, old + "\n" + new,
                       old + "\n" + old.replace("#1", "#2"), old + "\nSigner #2 certificate DN: CN=Other",
                       old + "\n" + new[:-1], new + "\n" + old[:-1], new.replace("V3.0", "V9.0")):
            with self.subTest(output=output), self.assertRaises(ValueError):
                signer_certificate(output)

    def test_receipt_requires_complete_matching_checks(self):
        profile = dict(policy.scope("large", 0), bases=["1.17.6", "1.17.5", "1.17.0"])
        counts = dict(host=117050, playback=24, endurance=10, upgrades=3,
                      manual=len(policy.reviews(profile)), smoke=13)
        def annotation():
            receipt = json.dumps(dict(commit=SHA, apk=HASH, run="42", report=HASH, level="standard", checks=counts,
                                      profile=profile, status="PASS", unavailable=[], decision=None))
            return f"YML-QA-v2 42 {HASH} {hashlib.sha256(receipt.encode()).hexdigest()}\n\n{receipt}"
        good = annotation()
        self.assertEqual(validate_approval(good, SHA, profile), ("42", HASH, HASH))
        for body, commit in ((good, "f"*40), (good + "1", SHA), (TAG, SHA)):
            with self.assertRaises(ValueError):
                validate_approval(body, commit, profile)
        counts["playback"] = 23
        with self.assertRaises(ValueError):
            validate_approval(annotation(), SHA, profile)
        counts["playback"] = 24
        for key in counts:
            previous = counts[key]
            counts[key] = 0
            with self.assertRaises(ValueError):
                validate_approval(annotation(), SHA, profile)
            counts[key] = previous

    def test_strict_annotation(self):
        self.assertEqual(parse_tag(TAG + "\n"), ("42", HASH, HASH))
        for value in ("", TAG + "\n" + TAG, TAG.replace("42", "-2"), TAG + "$(id)", TAG[:-1]):
            with self.assertRaises(ValueError):
                parse_tag(value)

    def test_candidate_provenance(self):
        run = dict(repository=dict(full_name="a/b"), path=".github/workflows/release.yml",
                   head_branch="main", head_sha=SHA, conclusion="success",
                   event="workflow_dispatch", status="completed")
        check_run(run, "a/b", SHA)
        for key in run:
            with self.subTest(key=key), self.assertRaises(ValueError):
                check_run({**run, key: {} if key == "repository" else "unexpected"}, "a/b", SHA)

    def test_forbidden_entries(self):
        with TemporaryDirectory() as d:
            apk = Path(d) / "app.apk"
            for name in ["assets/private.jks", ".env.prod", "local.properties", "assets/KEY.PEM", "lib/x/y.so"]:
                with ZipFile(apk, "w", compression=8) as z:
                    z.writestr("AndroidManifest.xml", "m")
                    z.writestr("classes.dex", "code")
                    z.writestr(name, "data")
                with self.subTest(name=name), self.assertRaises(ValueError):
                    check_archive(apk)

    def test_no_downgrades_or_re_signing(self):
        old = dict(code=72, version="1.17.5", certificate=HASH)
        new = dict(code=73, version="1.17.6", certificate=HASH)
        check_upgrade(old, new)
        for k, v in (("code", 72), ("version", "1.16.8"), ("certificate", "d" * 64)):
            with self.assertRaises(ValueError):
                check_upgrade(old, {**new, k:v})

    def test_release_never_rebuilds(self):
        workflow = (Path(__file__).resolve().parents[1] / ".github/workflows/release.yml").read_text(encoding="utf-8")
        require("  publish:\n" in workflow and "python3 qa/ci_guard.py" in workflow and "needs: quality" in workflow, "missing CI")
        pub = workflow.split("  publish:\n")[1]
        self.assertNotIn("assembleRelease", pub)
        self.assertIn("gh run download", pub)
        self.assertIn("--verify-tag", pub)
        self.assertNotIn("--clobber", pub)


if __name__ == "__main__":
    unittest.main()
