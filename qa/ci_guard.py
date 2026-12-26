"""Bind a candidate to a recent successful main push and the same toolchain."""
from datetime import datetime
import hashlib
import json
import os
from pathlib import Path
import subprocess
import sys
import time

from release import command, require

REQUIRED = {"Secret scan (gitleaks)", "Unit tests, screenshots & lint",
            "Static analysis (detekt)", "Lint & instrumentation APK", "Unit tests & screenshots"}


def validate(run, jobs, repo, sha, now):
    require(run["repository"].get("full_name") == run["head_repository"].get("full_name") == repo
            and run["path"] == ".github/workflows/ci.yml" and run["head_branch"] == "main"
            and run["head_sha"] == sha and run["event"] == "push"
            and run["status"] == "completed" and run["conclusion"] == "success"
            and type(run["id"]) is int and run["id"] > 0,
            "No recent trusted main CI. Run CI on main first.")
    require(len(jobs) == len(REQUIRED) and {j["name"] for j in jobs} == REQUIRED
            and all(j["run_id"] == run["id"] and j["head_sha"] == sha
                    and 0 <= now - datetime.fromisoformat(j["started_at"]).timestamp() < 86400
                    and j["status"] == "completed" and j["conclusion"] == "success" for j in jobs),
            "Incomplete CI jobs")


def original_attempt(job, history):
    # A failed-only retry gives reused jobs new IDs and attempt numbers but retains their times.
    keys = ("name", "started_at", "completed_at", "run_id", "head_sha", "conclusion")
    matches = [item["run_attempt"] for item in history if all(item[k] == job[k] for k in keys)]
    require(matches, "Missing CI attempt history")
    return min(matches)


def toolchain():
    parts = [os.environ["ImageOS"], os.environ["ImageVersion"], os.environ["RUNNER_ARCH"],
             subprocess.check_output(["java", "-version"], stderr=subprocess.STDOUT).decode(),
             sys.version, os.environ["GITHUB_SHA"]]
    return hashlib.sha256(json.dumps(parts).encode()).hexdigest()


def verify():
    repo = os.environ["GITHUB_REPOSITORY"]
    sha = os.environ["GITHUB_SHA"]
    require(os.environ["GITHUB_REF"] == "refs/heads/main" and sha == command("git", "rev-parse", "HEAD")
            == command("gh", "api", f"repos/{repo}/commits/main", "--jq", ".sha"), "Expected current main")

    def api(path):
        return json.loads(command("gh", "api", f"repos/{repo}/actions/{path}"))

    results = api(f"workflows/ci.yml/runs?branch=main&event=push&head_sha={sha}&per_page=1")
    require(results["workflow_runs"], "No main push CI for this commit")
    run = results["workflow_runs"][0]
    base = f"runs/{run['id']}"
    jobs = api(base + "/jobs?filter=latest&per_page=100")
    require(jobs["total_count"] == len(jobs["jobs"]), "Truncated CI jobs")
    validate(run, jobs["jobs"], repo, sha, time.time())
    history = api(base + "/jobs?filter=all&per_page=100")
    require(history["total_count"] == len(history["jobs"]), "Truncated CI attempts")
    artifacts = api(base + "/artifacts?per_page=100")["artifacts"]
    names = {a["name"] for a in artifacts if not a["expired"] and a["size_in_bytes"] > 0}
    current = toolchain()
    for job in jobs["jobs"]:
        if job["name"] in ("Unit tests & screenshots", "Lint & instrumentation APK", "Static analysis (detekt)"):
            attempt = original_attempt(job, history["jobs"])
            marker = f"env-{job['name'].split()[0]}-{attempt}-{current}"
            require(marker in names, "Toolchain changed or proof missing. Rerun all main CI jobs.")
    print("Verified main CI", run["id"], sha)


if __name__ == "__main__":
    if sys.argv[1:] == ["stamp"]:
        with Path(os.environ["GITHUB_OUTPUT"]).open("a") as out:
            print("id=" + toolchain(), file=out)
    else:
        verify()
