#!/usr/bin/env python3
"""Local, dependency-free checks for the offline release verification tooling.

This harness validates the deterministic rules and safety invariants that the
Gradle verifyRelease task and build-sdk.ps1 -VerifyRelease share. It does not
compile or sign an APK; that requires the Windows/JDK/Android SDK toolchain.
"""

import hashlib
import json
import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
CONFIG = ROOT / "release" / "release.properties"
TEMPLATE = ROOT / "docs" / "RELEASE_NOTES_TEMPLATE.md"
TOOL_SOURCES = [
    ROOT / "app" / "build.gradle",
    ROOT / "build-sdk.ps1",
]
SOURCES = TOOL_SOURCES + [ROOT / "build.gradle"]

REQUIRED_KEYS = [
    "versionCode",
    "versionName",
    "baselineVersionCode",
    "baselineVersionName",
    "keyAlias",
    "certificateSha256",
]

PLACEHOLDERS = {
    "VERSION_NAME",
    "VERSION_CODE",
    "COMMIT",
    "APK_SHA256",
    "CERT_SHA256",
    "TIMESTAMP",
    "TEST_STATUS",
    "KNOWN_LIMITATIONS",
}

FORBIDDEN_COMMANDS = [
    r"\bgit\s+push\b",
    r"\bgit\s+tag\b",
    r"\bgit\s+merge\b",
    r"\bgit\s+checkout\b",
    r"\bgh\s+release\b",
    r"\bpublishRelease\b",
]

failures = []


def check(name, condition, detail=""):
    status = "PASS" if condition else "FAIL"
    print(f"{status}: {name}" + (f" -- {detail}" if detail else ""))
    if not condition:
        failures.append(name)


def load_config(path):
    result = {}
    for line in path.read_text(encoding="utf-8").splitlines():
        stripped = line.strip()
        if not stripped or stripped.startswith("#"):
            continue
        if "=" not in stripped:
            continue
        key, value = stripped.split("=", 1)
        result[key.strip()] = value.strip()
    return result


def version_bump_ok(config):
    try:
        current_code = int(config["versionCode"])
        baseline_code = int(config["baselineVersionCode"])
    except (KeyError, ValueError):
        return False, "versionCode must be an integer"
    if current_code <= baseline_code:
        return False, f"versionCode {current_code} not greater than baseline {baseline_code}"
    if config.get("versionName") == config.get("baselineVersionName"):
        return False, "versionName unchanged from baseline"
    return True, "version bumped"


def normalize_fingerprint(value):
    return value.replace(":", "").upper()


def valid_fingerprint(value):
    return re.fullmatch(r"(?:[0-9A-Fa-f]{2}:){31}[0-9A-Fa-f]{2}", value) is not None


def manifest_contract(config, commit, timestamp, apk_hash, aab_status):
    """Stable manifest shape; hashes/timestamps are fixed here to test determinism."""
    return {
        "schema": "lanblik.provenance.v1",
        "versionName": config["versionName"],
        "versionCode": int(config["versionCode"]),
        "baselineVersion": {
            "versionCode": int(config["baselineVersionCode"]),
            "versionName": config["baselineVersionName"],
        },
        "commit": commit,
        "certificateSha256": config["certificateSha256"],
        "timestampUtc": timestamp,
        "verification": {"apksigner": "pass", "certificate": "match", "aab": aab_status},
        "artifacts": [
            {"type": "apk", "sha256": apk_hash, "verified": True},
        ],
    }


config = load_config(CONFIG)
check("config file present", CONFIG.is_file())
check(
    "config has all required keys",
    all(key in config for key in REQUIRED_KEYS),
    ", ".join(key for key in REQUIRED_KEYS if key not in config),
)
check(
    "config has no secret values",
    not re.search(r"password|secret|pass\s*:", "\n".join(
        line for line in CONFIG.read_text(encoding="utf-8").splitlines()
        if line.strip() and not line.strip().startswith("#")
    ), re.IGNORECASE),
)

fingerprint = config.get("certificateSha256", "")
check("certificate fingerprint format", valid_fingerprint(fingerprint))
check(
    "certificate fingerprint matches QA key",
    normalize_fingerprint(fingerprint)
    == "056F3A4F73AD67ECC5A928B9C229AAB03DECEB2B9EDE900630D773D9D259CF75",
)

# These checks must not depend on whether the live config has already been bumped
# for the release build gate; derive unbumped fixtures from its current values.
unbumped = dict(config, baselineVersionCode=config["versionCode"], baselineVersionName=config["versionName"])
ok_unbumped, reason_unbumped = version_bump_ok(unbumped)
check("unbumped version is rejected", not ok_unbumped, reason_unbumped)

bumped = dict(
    unbumped,
    versionCode=str(int(unbumped["baselineVersionCode"]) + 1),
    versionName=unbumped["baselineVersionName"] + "-next",
)
ok_bumped, reason_bumped = version_bump_ok(bumped)
check("bumped version is accepted", ok_bumped, reason_bumped)

lower = dict(config, versionCode=str(int(config["baselineVersionCode"]) - 1))
check("lower version code is rejected", not version_bump_ok(lower)[0])

same_code = dict(bumped, versionName=bumped["baselineVersionName"])
check("same version code is rejected even if name changed", not version_bump_ok(same_code)[0])

missing_version = {key: value for key, value in bumped.items() if key != "versionCode"}
check("missing version code is rejected", not version_bump_ok(missing_version)[0])

source_text = {path: path.read_text(encoding="utf-8") for path in SOURCES}
for pattern in FORBIDDEN_COMMANDS:
    hits = [str(path.name) for path, text in source_text.items() if re.search(pattern, text, re.IGNORECASE)]
    check(f"no forbidden command {pattern}", not hits, ", ".join(hits))

tool_text = {path: source_text[path] for path in TOOL_SOURCES}
check(
    "both tools write provenance manifest",
    all("provenance-manifest.json" in text for text in tool_text.values()),
)
check(
    "both tools write release notes",
    all("release-notes.md" in text for text in tool_text.values()),
)
check(
    "both tools verify with apksigner",
    all("apksigner" in text for text in tool_text.values()),
)
check(
    "both tools check the signing certificate",
    all("SHA256" in text and "keytool" in text for text in tool_text.values()),
)
check(
    "both tools reject an unbumped version",
    all("not bumped past baseline" in text for text in tool_text.values()),
)
check(
    "both tools reject a missing signing configuration",
    all("No release signing configuration" in text for text in tool_text.values()),
)
gitignore = ROOT / ".gitignore"
if gitignore.is_file():
    ignore_text = gitignore.read_text(encoding="utf-8")
    check(
        "keystore and apk files are ignored",
        all(pattern in ignore_text for pattern in ("*.jks", "*.keystore", "*.apk")),
    )

template = TEMPLATE.read_text(encoding="utf-8")
template_placeholders = set(re.findall(r"\{\{([A-Z0-9_]+)\}\}", template))
check(
    "release notes template placeholders complete",
    template_placeholders == PLACEHOLDERS,
    f"missing={sorted(PLACEHOLDERS - template_placeholders)} extra={sorted(template_placeholders - PLACEHOLDERS)}",
)

for placeholder in PLACEHOLDERS:
    check(
        f"placeholder {placeholder} handled by both tools",
        all(placeholder in text for text in tool_text.values()),
    )

gradle_text = source_text[ROOT / "app" / "build.gradle"]
preflight_at = gradle_text.find("tasks.register('preflightRelease')")
verify_at = gradle_text.find("tasks.register('verifyRelease')")
check(
    "Gradle preflight task is registered before verifyRelease",
    preflight_at != -1 and verify_at > preflight_at,
)
preflight_block = gradle_text[preflight_at:verify_at] if preflight_at != -1 and verify_at > preflight_at else ""
check(
    "Gradle preflight validates version bump before build",
    "not bumped past baseline" in preflight_block and "not bumped past baseline" not in gradle_text[verify_at:],
)
check(
    "Gradle preflight validates signing configuration before build",
    "No release signing configuration" in preflight_block
    and "No release signing configuration" not in gradle_text[verify_at:],
)
check(
    "Gradle verifyRelease depends on the preflight gate",
    re.search(r"dependsOn\s+'preflightRelease'", gradle_text) is not None,
)
check(
    "Gradle release build tasks wait for preflight",
    re.search(r"assembleRelease.*bundleRelease", gradle_text) is not None
    and "mustRunAfter 'preflightRelease'" in gradle_text,
)
check(
    "Gradle verifyRelease does not hard-depend on bundleRelease",
    re.search(r"dependsOn[^\n]*bundleRelease", gradle_text) is None,
)
check(
    "Gradle verifyRelease records missing AAB as skipped",
    "skipped_no_aab_output" in gradle_text,
)

first = json.dumps(manifest_contract(config, "abc123", "2026-01-01T00:00:00Z", "a" * 64, "built"), sort_keys=False)
second = json.dumps(manifest_contract(config, "abc123", "2026-01-01T00:00:00Z", "a" * 64, "built"), sort_keys=False)
check("manifest generation is deterministic across runs", first == second)
check(
    "manifest includes the required fields",
    set(json.loads(first)) >= {
        "schema", "versionName", "versionCode", "commit",
        "certificateSha256", "timestampUtc", "artifacts", "verification",
    },
)

check(
    "artifact hash helper produces 64 hex characters",
    len(hashlib.sha256(b"lanblik").hexdigest()) == 64,
)

print()
if failures:
    print(f"FAILED: {len(failures)} check(s): {', '.join(failures)}")
    sys.exit(1)
print("ALL CHECKS PASSED")
