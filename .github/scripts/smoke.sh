#!/usr/bin/env bash
#
# Smoke-tests a packaged kotachi the way a user runs it: unpacked, reached through a
# symlink on PATH, in an environment stripped to `env -i PATH=/usr/bin:/bin HOME=<empty>`,
# so nothing from the build machine (JAVA_HOME, GRADLE_*, a warm Gradle home) helps it.
#
#   smoke.sh kotachi-0.1.0.tar.gz 0.1.0
#
# SMOKE_JAVA_HOME, when set, is the only variable passed through (as JAVA_HOME); without it
# kotachi must find /usr/bin/java. SMOKE_OLD_JAVA_HOME, when set, must be refused.
set -euo pipefail

archive=${1:?usage: smoke.sh <archive.tar.gz> <version>}
version=${2:?usage: smoke.sh <archive.tar.gz> <version>}
repo=$(cd "$(dirname "$0")/../.." && pwd -P)

fail() {
    echo "smoke: $*" >&2
    exit 1
}

work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
mkdir -p "$work/opt" "$work/bin" "$work/home"
tar -xzf "$archive" -C "$work/opt"
dist=$(find "$work/opt" -mindepth 1 -maxdepth 1 -type d | head -n 1)
ln -s "$dist/bin/kotachi" "$work/bin/kotachi"

# No path of the build machine may be baked into the distribution.
if grep -rIl -e "$repo" -e "${HOME:-/nonexistent}/" "$dist" >/dev/null 2>&1; then
    grep -rIl -e "$repo" -e "${HOME:-/nonexistent}/" "$dist" >&2
    fail "the distribution contains paths of the build machine"
fi

run() {
    local extra=()
    [ -n "${SMOKE_JAVA_HOME:-}" ] && extra+=("JAVA_HOME=$SMOKE_JAVA_HOME")
    env -i PATH=/usr/bin:/bin HOME="$work/home" "${extra[@]}" "$work/bin/kotachi" "$@"
}

actual=$(run --version)
[ "$actual" = "kotachi $version" ] || fail "--version printed '$actual', expected 'kotachi $version'"
echo "ok: --version -> $actual"

run --help | grep -q "unwired-code" || fail "--help does not list the rules"
echo "ok: --help"

set +e
run no-such-command >/dev/null 2>"$work/err"
code=$?
set -e
[ "$code" -eq 2 ] || fail "an unknown command exited $code, expected 2"
grep -q "unknown command or path" "$work/err" || fail "an unknown command did not say so: $(cat "$work/err")"
echo "ok: unknown command -> exit 2"

if [ -n "${SMOKE_OLD_JAVA_HOME:-}" ]; then
    set +e
    env -i PATH=/usr/bin:/bin HOME="$work/home" KOTACHI_JAVA_HOME="$SMOKE_OLD_JAVA_HOME" "$work/bin/kotachi" --version 2>"$work/err"
    code=$?
    set -e
    [ "$code" -eq 2 ] || fail "Java older than 17 exited $code, expected 2"
    grep -q "needs JDK 17" "$work/err" || fail "Java older than 17 was not explained: $(cat "$work/err")"
    echo "ok: old Java refused"
fi

# A real check: the unwired-code fixture with this repository's Gradle wrapper, run with only
# its rule as FixtureTest runs it. The text report must match the expected output byte for byte.
project="$work/project"
cp -R "$repo/tests/fixtures/unwired-code/reported" "$project"
cp "$repo/gradlew" "$project/"
mkdir -p "$project/gradle"
cp -R "$repo/gradle/wrapper" "$project/gradle/"
set +e
(cd "$project" && run check --only unwired-code >"$work/out" 2>"$work/err")
code=$?
set -e
[ "$code" -eq 1 ] || { cat "$work/err" >&2; fail "check exited $code, expected 1"; }
diff -u "$repo/tests/fixtures/unwired-code/reported/expected.txt" "$work/out" || fail "check output differs from the fixture"
# No progress output when stderr is not a terminal; notes are allowed.
if grep -v "^note:" "$work/err" | grep -q .; then
    cat "$work/err" >&2
    fail "stderr carries more than notes although it is not a terminal"
fi
leftovers=$(cd "$project" && find . -iname '*kotachi*' -not -path './build/*' -not -path './.gradle/*' -not -path './.kotlin/*')
[ -z "$leftovers" ] || fail "check left files in the project: $leftovers"
echo "ok: check on a fixture -> exit 1, expected findings"
