#!/usr/bin/env python3
"""Runs kotachi over the pinned corpus in manifest.tsv.

    scripts/corpus/run.py [--kotachi PATH] [--profile all] [name ...]

Each repository is cloned at its pinned commit into scripts/corpus/work/<name> (ignored by
git) and checked with `kotachi check --format json`. Raw reports go to
scripts/corpus/results/raw/<name>.json, with run metadata in <name>.meta.json. Nothing is
asserted: summarize.py turns the raw reports into numbers.

Toolchains: builds that ask Gradle for a JDK toolchain need that JDK on the machine. Put JDKs
in scripts/corpus/work/jdks/<major>/ (or pass --jdks); they are offered to Gradle through
`org.gradle.java.installations.paths` in the child's environment only, and a manifest `java`
column names the major version a repository's Gradle itself must run on.

Android builds need an SDK: unpack Google's command-line tools into
scripts/corpus/work/android-sdk/cmdline-tools/latest; the run sets ANDROID_HOME to that directory, and
the Android Gradle plugin installs the platforms and build tools a build asks for.

Running a corpus repository runs its Gradle build scripts. Read them before adding a repo.
"""
import argparse
import csv
import json
import os
import re
import shutil
import subprocess
import sys
import time
from pathlib import Path

HERE = Path(__file__).resolve().parent
REPO = HERE.parent.parent
WORK = HERE / "work"
RAW = HERE / "results" / "raw"
# An Android SDK for the Android builds: cmdline-tools unpacked into work/android-sdk/cmdline-tools/latest.
ANDROID_SDK = WORK / "android-sdk"
PASSED_ENV = {"PATH", "HOME", "USER", "LOGNAME", "SHELL", "TMPDIR", "LANG", "LC_ALL", "TERM", "JAVA_HOME"}


def manifest():
    with open(HERE / "manifest.tsv", newline="") as f:
        return list(csv.DictReader(f, delimiter="\t"))


def checkout(entry):
    target = WORK / entry["name"]
    if (target / ".git").exists():
        head = subprocess.run(["git", "-C", str(target), "rev-parse", "HEAD"], capture_output=True, text=True).stdout.strip()
        if head == entry["commit"]:
            return target
    target.mkdir(parents=True, exist_ok=True)
    git = ["git", "-C", str(target)]
    subprocess.run(git + ["init", "-q"], check=True)
    subprocess.run(git + ["remote", "remove", "origin"], capture_output=True)
    subprocess.run(git + ["remote", "add", "origin", entry["url"]], check=True)
    subprocess.run(git + ["fetch", "-q", "--depth", "1", "origin", entry["commit"]], check=True)
    subprocess.run(git + ["checkout", "-q", "--force", "FETCH_HEAD"], check=True)
    return target


def excluded_dirs(root, exclude):
    """Directories of the excluded Gradle projects: the `projectDir` settings gives, else the project path."""
    settings = "".join(f.read_text(errors="replace") for f in sorted(root.glob("settings.gradle*")))
    dirs = []
    for raw in (exclude or "").split(","):
        module = raw.strip()
        if not module:
            continue
        moved = re.search(r'project\("' + re.escape(module) + r'"\)\.projectDir\s*=\s*file\("([^"]+)"\)', settings)
        relative = moved.group(1) if moved else module.lstrip(":").replace(":", "/")
        dirs.append(Path(relative).parts)
    return dirs


def kloc(root, exclude=""):
    """Non-blank lines of Kotlin, production and test, outside build and excluded directories."""
    excluded = excluded_dirs(root, exclude)
    prod = test = 0
    for path in sorted(root.rglob("*.kt")):
        parts = path.relative_to(root).parts
        if "build" in parts or ".gradle" in parts or "buildSrc" in parts or "build-logic" in parts:
            continue
        if any(parts[: len(prefix)] == prefix for prefix in excluded):
            continue
        try:
            lines = sum(1 for line in path.read_text(errors="replace").splitlines() if line.strip())
        except OSError:
            continue
        if any("test" in p.lower() for p in parts):
            test += lines
        else:
            prod += lines
    return round(prod / 1000, 1), round(test / 1000, 1)


def jdk_homes(directory):
    """Major version -> JAVA_HOME for each JDK in the directory (macOS bundles or plain layouts)."""
    homes = {}
    if not directory.is_dir():
        return homes
    for child in sorted(directory.iterdir()):
        for home in (child / "Contents" / "Home", child):
            if (home / "bin" / "java").exists():
                homes[child.name] = home
                break
    return homes


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--kotachi", help="launcher to run; default: a copy of cli/build/install/kotachi staged under work/")
    parser.add_argument("--profile", default="all")
    parser.add_argument("--timeout", type=int, default=1800)
    parser.add_argument("--java-home", help="JAVA_HOME for kotachi and the corpus builds (old Gradle versions reject new JDKs)")
    parser.add_argument("--jdks", default=str(WORK / "jdks"), help="directory of JDKs named by major version, offered to Gradle as toolchains")
    parser.add_argument("names", nargs="*")
    args = parser.parse_args()
    entries = manifest()
    if args.names:
        known = {entry["name"] for entry in entries}
        unknown = [name for name in args.names if name not in known]
        if unknown:
            sys.exit(f"unknown corpus repositories: {', '.join(unknown)}")
    RAW.mkdir(parents=True, exist_ok=True)
    if not args.kotachi:
        # Build from the working tree, so the corpus never measures a stale install.
        subprocess.run([str(REPO / "gradlew"), "-q", ":cli:installDist"], cwd=REPO, check=True)
        # A private copy, so rebuilding kotachi while the corpus runs cannot pull jars from under it.
        staged = WORK / "kotachi-dist"
        shutil.rmtree(staged, ignore_errors=True)
        shutil.copytree(REPO / "cli/build/install/kotachi", staged, symlinks=True)
        args.kotachi = str(staged / "bin/kotachi")
    version = subprocess.run([args.kotachi, "--version"], capture_output=True, text=True).stdout.strip()
    jdks = jdk_homes(Path(args.jdks))
    for entry in entries:
        if args.names and entry["name"] not in args.names:
            continue
        print(f"== {entry['name']}", file=sys.stderr)
        root = checkout(entry)
        command = [args.kotachi, "check", str(root), "--format", "json", "--profile", args.profile]
        if entry["exclude"]:
            command += ["--exclude", entry["exclude"]]
        start = time.monotonic()
        java_home = args.java_home
        if entry.get("java"):
            wanted_jdk = entry["java"]
            if wanted_jdk not in jdks:
                sys.exit(f"{entry['name']} requires JDK {wanted_jdk}; put it under {args.jdks}/{wanted_jdk}")
            java_home = str(jdks[wanted_jdk])
        try:
            # Only what a build needs: corpus builds read tokens and signing keys from the environment.
            env = {k: v for k, v in os.environ.items() if k in PASSED_ENV}
            if java_home:
                env["JAVA_HOME"] = java_home
            if ANDROID_SDK.is_dir():
                env["ANDROID_HOME"] = str(ANDROID_SDK)
            if jdks:
                paths = ",".join(str(home) for home in jdks.values())
                # A project property in the environment reaches the daemon; -D in GRADLE_OPTS does not.
                env["ORG_GRADLE_PROJECT_org.gradle.java.installations.paths"] = paths
            result = subprocess.run(command, capture_output=True, text=True, timeout=args.timeout, env=env)
            code, stdout, stderr = result.returncode, result.stdout, result.stderr
        except subprocess.TimeoutExpired:
            code, stdout, stderr = -1, "", "timed out"
        seconds = round(time.monotonic() - start, 1)
        prod, test = kloc(root, entry.get("exclude", ""))
        (RAW / f"{entry['name']}.json").write_text(stdout)
        meta = {
            "name": entry["name"],
            "kind": entry["kind"],
            "commit": entry["commit"],
            "kotachi": version,
            "profile": args.profile,
            "java_home": java_home or "",
            "exit_code": code,
            "seconds": seconds,
            "kloc_prod": prod,
            "kloc_test": test,
            "stderr_tail": stderr.strip().splitlines()[-40:],
        }
        (RAW / f"{entry['name']}.meta.json").write_text(json.dumps(meta, indent=2, sort_keys=True) + "\n")
        print(f"   exit {code} in {seconds}s, {prod} KLOC prod", file=sys.stderr)


if __name__ == "__main__":
    os.environ.pop("NO_COLOR", None)
    main()
