"""Opt-in certification for a reviewed, small, single-screen presentation change.

Review the production diff and record both app/src/main tree IDs in ui_scope.json.
Unchanged IDs, an unreviewed tree, or a change outside the permitted surface fail
closed. The normal release profile is still the default.
"""
import json
import re
import time
import xml.etree.ElementTree as ET

from policy import UI, changed_paths, classify
from release import command, require

SCOPE = "qa/ui_scope.json"
EVIDENCE = {"scope_review", "ui_tests", "visual_review", "signed_ui", "upgrade",
            "independent_review", "incident_review", "version_site_and_rollback"}


def build_commit(head):
    # Only the commit introducing this verifier may promote its direct parent's
    # candidate. No workflow, packaging, app, docs, or test inputs may differ.
    parents = command("git", "show", "-s", "--format=%P", head).split()
    if len(parents) == 1:
        delta = command("git", "diff", "--no-renames", "--name-status", "-z",
                        parents[0], head, "--").rstrip("\0").split("\0")
        if delta == ["M", "qa/policy.py", "M", "qa/release.py", "A", "qa/test_ui_release.py",
                     "A", "qa/ui_release.py", "A", SCOPE]:
            return parents[0]
    return head


def screen_path(paths):
    screens = []
    for path in paths:
        if path == SCOPE or path == "README.md" or path.startswith(("docs/", "app/src/test/", "app/src/androidTest/")):
            continue
        if re.fullmatch(r"app/src/main/res/values(?:-[\w-]+)?/(?:strings|ui_\d+)\.xml", path):
            continue
        require(path.startswith((UI + "presentation/", UI + "ui/")) and classify([path]) == "standard",
                "Not a presentation-only change")
        screens.append(path)
    require(len(screens) == 1, "Expected exactly one reviewed screen")
    return screens[0]


def ui_profile(stable, head):
    base = "refs/tags/v" + stable
    source = build_commit(head)
    paths = changed_paths(base, source)
    screen = screen_path(paths)
    trees = {key: command("git", "rev-parse", ref + ":app/src/main")
             for key, ref in (("base", base), ("reviewed", source))}
    require(trees["base"] != trees["reviewed"] and
            json.loads(command("git", "show", head + ":" + SCOPE)) == trees,
            "Production trees differ from the UI review")
    stat = command("git", "diff", "--no-renames", "--numstat", base, source, "--", screen).split("\t")
    require(len(stat) == 3 and stat[0].isdigit() and stat[1].isdigit()
            and 0 < int(stat[0]) + int(stat[1]) <= 80, "Screen change too large")
    for path in paths:
        if path.startswith("app/src/main/res/"):
            for ref in (base, source):
                root = ET.fromstring(command("git", "show", ref + ":" + path))
                require(root.tag == "resources" and all(e.tag == "string" and not len(e) for e in root),
                        "Only plain string resources are permitted")
    return dict(risk="ui", shadow=False, suite="UI", level="none", hardware=[], upgrades=1,
                bases=[stable], source=source, trees=trees)


def check_ui_evidence(data):
    proofs = data["checks"]
    require(data["level"] == "none" and data["status"] == "PASS" and
            data["decision"] is None and data["unavailable"] == [], "Incomplete UI review")
    require(isinstance(proofs, dict) and set(proofs) == EVIDENCE and
            all(isinstance(v, str) and re.fullmatch("[a-f0-9]{64}", v) for v in proofs.values()) and
            len(set(proofs.values())) == len(EVIDENCE), "Missing or duplicate UI evidence")


def verify_ci(repo, commit):
    from ci_guard import validate
    api = f"repos/{repo}/actions/"
    runs = json.loads(command("gh", "api", api + "workflows/ci.yml/runs?"
                             f"branch=main&event=push&head_sha={commit}&per_page=1"))["workflow_runs"]
    require(len(runs) == 1 and type(runs[0]["id"]) is int, "No main CI for release")
    jobs = json.loads(command("gh", "api", api + f"runs/{runs[0]['id']}/jobs?filter=latest&per_page=100"))
    require(jobs["total_count"] == len(jobs["jobs"]), "Truncated release CI")
    validate(runs[0], jobs["jobs"], repo, commit, time.time())
