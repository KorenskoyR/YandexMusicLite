"""Verify the Android candidate before testing and again before publication."""
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import zipfile

ROOT = Path(__file__).resolve().parents[1]
APK = "YandexMusicLite.apk"
PACKAGE = "YandexMusicLite.KorenskoyR"


def require(condition, message):
    if not condition:
        raise ValueError(message)


def command(*args):
    return subprocess.check_output(args, encoding="utf-8", errors="replace", cwd=ROOT).strip()


def digest(file):
    with open(file, "rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def parse_tag(body):
    match = re.fullmatch(r"YML-QA-v2 ([1-9]\d{0,19}) ([a-f0-9]{64}) ([a-f0-9]{64})\n?", body)
    require(match, "Missing or malformed release approval")
    return match.groups()


def validate_approval(body, commit, expected):
    """Validate the compact public receipt. Private device logs stay with the owner."""
    header, separator, receipt = body.partition("\n\n")
    run, approved, checksum = parse_tag(header)
    require(separator and hashlib.sha256(receipt.encode()).hexdigest() == checksum,
            "Missing or changed QA receipt")
    data = json.loads(receipt)
    require(set(data) == {"commit", "apk", "run", "level", "checks", "report",
                          "profile", "status", "unavailable", "decision"} and
            data["commit"] == commit and data["apk"] == approved and data["run"] == run and
            re.fullmatch("[0-9a-f]{64}", data["report"]), "Unbound QA receipt")
    from policy import check_receipt
    check_receipt(data, expected)
    return run, approved, data["report"]


def check_run(run, repo, commit):
    require(run["repository"].get("full_name") == repo and
            run["path"] == ".github/workflows/release.yml" and
            run["head_branch"] == "main" and run["head_sha"] == commit and
            run["event"] == "workflow_dispatch" and run["status"] == "completed" and
            run["conclusion"] == "success", "Not the approved main candidate run")


def check_archive(apk):
    with zipfile.ZipFile(apk) as z:
        names = z.namelist()
        require(len(set(names)) == len(names) and {"AndroidManifest.xml", "classes.dex"} <= set(names),
                "Malformed APK")
        for entry in z.infolist():
            name = entry.filename.lower().replace("\\", "/").split("/")[-1]
            require(not (name.endswith((".jks", ".keystore", ".pem", ".key", ".p12", ".pfx")) or
                         name in ("local.properties", "keystore.properties", ".env") or name.startswith(".env.")),
                    "Forbidden APK content")
            require(not name.endswith(".so") or entry.compress_type == zipfile.ZIP_STORED,
                    "Compressed native library")


def version_tuple(version):
    require(re.fullmatch(r"\d+\.\d+\.\d+", version), "Invalid version")
    return tuple(map(int, version.split(".")))


def check_upgrade(old, new):
    require(old["certificate"] == new["certificate"], "Signing certificate changed")
    require(new["code"] > old["code"] and version_tuple(new["version"]) > version_tuple(old["version"]),
            "Version must increase relative to the published APK")


def signer_certificate(output):
    fields = {}
    signer = None
    for line in output.splitlines():
        match = re.fullmatch(r"(Signer #1|V3\.0 Signer:) certificate (DN|SHA-256 digest|SHA-1 digest|MD5 digest): (.+)", line)
        require(match and signer in (None, match[1]) and match[2] not in fields,
                "Unexpected or ambiguous APK signer output")
        signer, field, value = match.groups()
        fields[field] = value
    certificate = fields.get("SHA-256 digest", "")
    require(re.fullmatch(r"[0-9a-f]{64}", certificate), "Missing or malformed APK signer SHA-256")
    return certificate


def inspect_apk(apk):
    sdk = Path(os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT") or
               Path.home() / "AppData/Local/Android/Sdk")
    tools = max((x for x in (sdk / "build-tools").iterdir()
                 if re.fullmatch(r"\d+\.\d+\.\d+", x.name)), key=lambda x: version_tuple(x.name))
    exe = ".exe" if os.name == "nt" else ""
    manifest = command(tools / ("aapt" + exe), "dump", "badging", apk)
    match = re.search(r"package: name='([^']+)' versionCode='(\d+)' versionName='([^']+)'", manifest)
    require(match and match[1] == PACKAGE and "application-debuggable" not in manifest, "Wrong package or debug APK")
    signer = command("java", "-jar", tools / "lib/apksigner.jar", "verify", "--print-certs", apk)
    return dict(code=int(match[2]), version=match[3], certificate=signer_certificate(signer), sha256=digest(apk))


def inspect_candidate(apk, previous):
    check_archive(apk)
    new = inspect_apk(apk)
    check_upgrade(inspect_apk(previous), new)
    gradle = (ROOT / "app/build.gradle.kts").read_text(encoding="utf-8")
    require(f'versionName = "{new["version"]}"' in gradle and
            re.search(rf'(?m)^\s*versionCode = {new["code"]}\s*$', gradle), "Version differs from source")
    site = (ROOT / "docs/index.html").read_text(encoding="utf-8")
    require(re.search(r'"softwareVersion"\s*:\s*"' + re.escape(new["version"]) + '"', site),
            "Website version out of sync")
    return new


def approval(tag, head):
    from policy import plan
    require(re.fullmatch(r"v\d+\.\d+\.\d+", tag), "Unexpected release tag")
    ref = "refs/tags/" + tag
    require(command("git", "cat-file", "-t", ref) == "tag" and
            command("git", "rev-parse", ref + "^{commit}") == head, "Expected annotated tag on HEAD")
    body = command("git", "for-each-ref", "--format=%(contents)", ref)
    ui = json.loads(body.partition("\n\n")[2])["profile"]["risk"] == "ui"
    expected = plan(tag[1:], head, ui=ui)
    run, approved, report = validate_approval(body, head, expected)
    return expected, run, approved, report


def github():
    repo = os.environ["GITHUB_REPOSITORY"]
    head = command("git", "rev-parse", "HEAD")
    require(head == command("gh", "api", f"repos/{repo}/commits/main", "--jq", ".sha"),
            "Candidate commit is not current main")
    directory = ROOT / "release_artifacts"
    apk = directory / APK
    manifest = directory / "candidate.json"
    if sys.argv[1] == "build":
        run = os.environ["GITHUB_RUN_ID"]
        result = inspect_candidate(apk, Path(sys.argv[2]))
        result.update(commit=head, run=run)
        manifest.write_text(json.dumps(result, indent=2) + "\n", encoding="utf-8")
        print(result)
        return
    require(sys.argv[1] == "publish", "Unexpected mode")
    tag = os.environ["GITHUB_REF_NAME"]
    expected, run, approved, report = approval(tag, head)
    latest = command("gh", "release", "view", "--json", "tagName", "--jq", ".tagName")
    require(latest in (tag, "v" + expected["bases"][0]), "Unexpected prior stable release")
    source = expected.get("source", head)
    if expected["risk"] == "ui":
        from ui_release import verify_ci
        for commit in {source, head}:
            verify_ci(repo, commit)
    check_run(json.loads(command("gh", "api", f"repos/{repo}/actions/runs/{run}")), repo, source)
    print(f"candidate_run={run} apk_sha256={approved} report_sha256={report}")
    with open(os.environ["GITHUB_OUTPUT"], "a", encoding="utf-8") as f:
        print(f"run={run}\napk_sha={approved}", file=f)


def verify_download():
    directory = ROOT / "release_artifacts"
    data = json.loads((directory / "candidate.json").read_text(encoding="utf-8"))
    actual = inspect_candidate(directory / APK, Path(sys.argv[2]))
    head = command("git", "rev-parse", "HEAD")
    expected, run, approved, _ = approval(os.environ["GITHUB_REF_NAME"], head)
    require((run, approved) == tuple(sys.argv[3:5]), "Unexpected candidate selection")
    require(data == {**actual, "commit": expected.get("source", head), "run": run},
            "Downloaded artifact differs from candidate metadata")
    require(sys.argv[4] == actual["sha256"] and os.environ["GITHUB_REF_NAME"] == "v" + actual["version"],
            "APK hash or version differs from approval")


if __name__ == "__main__":
    if sys.argv[1] == "verify":
        verify_download()
    else:
        github()
