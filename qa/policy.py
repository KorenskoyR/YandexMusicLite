"""Shared release policy. Only committed changes relative to a stable tag count."""
import hashlib
import json
import re
from release import command, require, version_tuple

ANCHOR = "1.17.6"
LEVELS = ("none", "quick", "standard", "soak")
CORE = ["release_clean_install", "release_playback_and_output", "release_car_and_widgets",
        "release_restart_after_kill", "release_offline_and_storage", "all_png_review",
        "release_api_farm", "incident_review", "independent_review", "version_site_and_rollback"]
HARDWARE = ["btPause", "btSco", "huRest", "sleep_and_wake", "usbRemoval", "tv_remote"]
EXTRA = ["navOutput", "processRestart", "unstableReserve", "wifiNoInternet"]
SMOKE = ["manual", "nav", "offline3", "transient"]
UI = "app/src/main/java/com/korenskoy/yandexmusic/"
RISK = re.compile(r"auth|account|player|playback|network|audio|storage|cache|download|"
                  r"service|session|database|migration|viewmodel|offline|bluetooth|focus|queue|"
                  r"intent|notification|permission|widget|/car/|/radio/|/data/", re.I)


def classify(files):
    risk = "small"
    for path in files:
        if path.startswith(("docs/", "app/src/test/", "app/src/androidTest/")) or path == "README.md":
            continue
        if re.fullmatch(r"app/src/main/res/values(?:-[\w-]+)?/strings.xml", path):
            continue
        if (path.startswith((UI + "presentation/", UI + "ui/")) and path.endswith(".kt")
                and not RISK.search(path)):
            risk = "standard"
        else:
            return "large"
    return risk


def scope(risk, completed):
    require(risk in ("small", "standard", "large") and completed >= 0, "Invalid release scope")
    shadow = completed < 2 or (completed + 1) % 5 == 0
    full = risk == "large" or shadow
    apis = list(range(25, 38)) if full else ([25, 29, 33, 35, 37] if risk == "standard" else [25, 35, 37])
    return dict(risk=risk, shadow=shadow, apis=apis, upgrades=3 if full else 1,
                level="standard" if full else ("quick" if risk == "standard" else "none"),
                suite="All" if full else "Smoke",
                hardware=HARDWARE if full else (["tv_remote"] if risk == "standard" else []))


def reviews(profile):
    return CORE + profile["hardware"] + (EXTRA if profile["suite"] == "All" else []) + (
        ["shadow_comparison"] if profile["shadow"] else [])


def changed_paths(base, head):
    paths = command("git", "diff", "--no-renames", "--name-only", "-z", base, head, "--").split("\0")
    gradle = "app/build.gradle.kts"
    if gradle in paths:
        def normalized(ref):
            text = command("git", "show", f"{ref}:{gradle}")
            return re.sub(r'(?m)^([ \t]*versionCode = )\d+$|^([ \t]*versionName = )"\d+\.\d+\.\d+"$',
                          r"\1\2", text)
        if normalized(base) == normalized(head):
            paths.remove(gradle)
    return [p for p in paths if p]


def physical(paths, risk):
    if risk != "large":
        return ["tv_remote"] if risk == "standard" else []
    features = set()
    for path in paths:
        if path.startswith(("docs/", "app/src/test/", "app/src/androidTest/")) or path == "README.md":
            continue
        if not path.startswith(UI):
            return HARDWARE
        name = path[len(UI):].lower()
        audio = re.search("player|audio|playback|service|focus|intent|bluetooth|session|/car/|externalcontrol", name)
        storage = re.search("storage|download|cache|offline|database", name)
        if audio:
            features.update(["btPause", "btSco", "huRest", "sleep_and_wake"])
        if storage:
            features.add("usbRemoval")
        if name.startswith(("presentation/", "ui/")):
            features.add("tv_remote")
        elif not audio and not storage and not re.search("auth|account|network|api/", name):
            return HARDWARE
    return sorted(features)


def consecutive(tags):
    count = 0
    for tag in tags:
        ref = "refs/tags/v" + tag
        body = command("git", "for-each-ref", "--format=%(contents)", ref)
        header, _, receipt = body.partition("\n\n")
        if not header.startswith("YML-QA-v2 ") or not receipt:
            break
        if not header.endswith(" " + hashlib.sha256(receipt.encode()).hexdigest()):
            break
        data = json.loads(receipt)
        if data.get("commit") != command("git", "rev-parse", ref + "^{commit}"):
            break
        count += 1
    return count


def plan(version, head, *, ui=False):
    historic = "1.17.0"
    tags = sorted([s[1:] for s in command("git", "tag", "--merged", head).splitlines()
                   if re.fullmatch(r"v\d+\.\d+\.\d+", s) and version_tuple(s[1:]) < version_tuple(version)],
                  key=version_tuple, reverse=True)
    require(ANCHOR in tags and len(tags) >= 3, "Fetch release history first")
    completed = consecutive(tags[:tags.index(ANCHOR)])
    paths = changed_paths("refs/tags/v" + tags[0], head)
    profile = scope(classify(paths), completed)
    if ui:
        require(not profile["shadow"], "Control releases require the full comparison")
        from ui_release import ui_profile
        return ui_profile(tags[0], head)
    if not profile["shadow"]:
        profile["hardware"] = physical(paths, profile["risk"])
    bases = tags[:1]
    if profile["upgrades"] == 3:
        require(historic in tags[2:], "Choose an older supported baseline")
        bases.extend([tags[1], historic])
    return dict(profile, bases=bases)


def check_receipt(data, expected):
    require(json.dumps(data["profile"], sort_keys=True) == json.dumps(expected, sort_keys=True), "Unexpected profile or baseline")
    if expected["risk"] == "ui":
        from ui_release import check_ui_evidence
        check_ui_evidence(data)
        return
    require(data["level"] in LEVELS and LEVELS.index(data["level"]) >= LEVELS.index(expected["level"]),
            "Insufficient endurance")
    checks = data["checks"]
    required = dict(playback=24 if expected["suite"] == "All" else len(SMOKE),
                    upgrades=expected["upgrades"], endurance=0 if data["level"] == "none" else 10,
                    manual=len(reviews(expected)), smoke=len(expected["apis"]))
    require(set(checks) == set(required) | {"host"} and all(type(n) is int for n in checks.values())
            and checks["host"] >= 117000 and all(checks[k] == v for k, v in required.items()),
            "Missing required QA evidence")
    missing = data["unavailable"]
    require(isinstance(missing, list) and sorted(set(missing)) == missing and set(missing) <= set(expected["hardware"]),
            "Invalid hardware limitation")
    if missing:
        require(data["status"] == "REVIEW" and re.fullmatch("[a-f0-9]{64}", data["decision"]),
                "Missing owner decision for unavailable hardware")
    else:
        require(data["status"] == "PASS" and data["decision"] is None, "Unexpected exception")
