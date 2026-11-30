#!/usr/bin/env python3
"""Build and seal a local release candidate from a clean Git commit."""

import argparse
import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
from pathlib import Path

from generate_release_manifest import atomic_write_text, sha256_of
from validate_release_manifest import validate_manifest

ABIS = ("arm64-v8a", "armeabi-v7a", "universal")
DB = Path("app/src/main/java/io/zer0/muse/data/session/MuseDb.kt")


def git(*args: str) -> str:
    return subprocess.check_output(["git", *args], text=True, encoding="utf-8").strip()


def capture_source() -> dict:
    if git("status", "--porcelain", "--untracked-files=all"):
        raise RuntimeError("候选包需要干净的工作树，请先固定源码和发布说明。")
    return {"commit": git("rev-parse", "HEAD"), "tree": git("rev-parse", "HEAD^{tree}")}


def capture_inputs() -> list[dict]:
    # Record packaging inputs that can be supplied outside Git. Never archive local config or signing secrets.
    paths = set(Path("app/src/main/jniLibs").rglob("*.so"))
    paths.update(Path("app/src/main/assets").glob("muse-*-assets.zip"))
    return [{"path": path.as_posix(), "sha256": sha256_of(path)} for path in sorted(paths) if path.is_file()]


def run(*args: str) -> None:
    subprocess.run(args, check=True)


def build(tag: str, version_code: int) -> None:
    source = capture_source()
    inputs = capture_inputs()
    notes = Path("releases") / tag / "release_body.md"
    out = Path("build") / "release-candidates" / tag
    if out.exists():
        raise RuntimeError("候选目录已存在。请先归档现有候选，避免覆盖已验收的安装包。")
    run(sys.executable, "ci/script/check_release_body_bilingual.py", str(notes))
    run(
        "gradlew.bat" if os.name == "nt" else "./gradlew",
        ":app:assembleRelease", ":app:lintVitalRelease", "--rerun-tasks",
        f"-PversionName={tag[1:]}", f"-PversionCode={version_code}",
    )
    if capture_source() != source or capture_inputs() != inputs:
        raise RuntimeError("构建期间来源发生变化，候选包未归档。")

    out.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix=".candidate-", dir=out.parent) as temporary:
        staging = Path(temporary) / "candidate"
        staging.mkdir()
        apk_args: list[str] = []
        for abi in ABIS:
            raw = Path(f"app/build/outputs/apk/release/app-{abi}-release.apk")
            apk = staging / f"Muse_{tag}_{abi}.apk"
            shutil.copy2(raw, apk)
            apk_args.extend(("--apk", str(apk)))
        run(sys.executable, "ci/script/validate_release_apks.py", *apk_args)
        manifest = staging / "manifest.json"
        run(
            sys.executable, "ci/script/generate_release_manifest.py",
            "--version-name", tag[1:], "--version-code", str(version_code), *apk_args,
            "--db-file", str(DB), "--release-notes", str(notes),
            "--commit-sha", source["commit"], "--source-ref", tag, "--out", str(manifest),
        )
        receipt = {
            "source": source,
            "buildInputs": inputs,
            "versionName": tag[1:],
            "versionCode": version_code,
            "manifestSha256": sha256_of(manifest),
            "checks": ["release-notes", "assembleRelease", "lintVitalRelease", "apk-signatures"],
        }
        if capture_source() != source or capture_inputs() != inputs:
            raise RuntimeError("归档期间来源发生变化，候选包未归档。")
        atomic_write_text(staging / "build-receipt.json", json.dumps(receipt, indent=2) + "\n")
        staging.rename(out)
    print(f"候选包与构建凭据已写入 {out}")


def verify(tag: str, candidate: Path) -> None:
    receipt = json.loads((candidate / "build-receipt.json").read_text(encoding="utf-8"))
    commit = git("rev-parse", "--verify", f"refs/tags/{tag}^{{commit}}")
    tree = git("rev-parse", f"{commit}^{{tree}}")
    if receipt["source"] != {"commit": commit, "tree": tree}:
        raise RuntimeError("候选源码与标签不一致。")
    if git("rev-parse", "HEAD") != commit or git("diff", "HEAD", "--", DB.as_posix()):
        raise RuntimeError("请在标签对应的源码下核对数据库版本。")
    manifest = candidate / "manifest.json"
    if receipt["manifestSha256"] != sha256_of(manifest):
        raise RuntimeError("候选 manifest 与构建记录不一致。")
    data = json.loads(manifest.read_text(encoding="utf-8"))
    if data.get("versionCode") != receipt["versionCode"] or not data.get("apkArtifacts"):
        raise RuntimeError("候选版本号或 APK 清单与构建记录不一致。")
    apks = [candidate / f"Muse_{tag}_{abi}.apk" for abi in ABIS]
    errors = validate_manifest(manifest, apks, DB, tag, commit)
    if errors:
        raise RuntimeError("\n".join(errors))
    print("候选包、manifest、构建提交与标签一致。")


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("tag")
    mode = parser.add_mutually_exclusive_group(required=True)
    mode.add_argument("--version-code", type=int, help="Build a candidate.")
    mode.add_argument("--verify", type=Path, help="Verify a candidate against an existing local tag.")
    args = parser.parse_args()
    if not re.fullmatch(r"v\d+\.\d+\.\d+", args.tag):
        parser.error("使用 vX.Y.Z 格式的正式版本标签。")
    try:
        if args.version_code is not None:
            if args.version_code <= 0:
                parser.error("versionCode 必须大于零。")
            build(args.tag, args.version_code)
        else:
            verify(args.tag, args.verify)
    except (OSError, ValueError, KeyError, subprocess.CalledProcessError, RuntimeError) as error:
        parser.exit(1, f"{error}\n")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
