#!/usr/bin/env bash
#
# Records the released version in gradle.properties, the one place kotachi's version lives.
# The CLI reads it from kotachi.properties, which the build fills from this value, and the
# Gradle model step checks it, so --version, the archives and the changelog cannot drift.
# A final release also goes into the README's plugin snippet, which users copy; a release
# candidate does not.
#
# The release workflow runs this in the same commit that cuts CHANGELOG.md.
#
#   set-version.sh 0.1.0
#
# Idempotent: a file that already records the version is left unchanged.
set -euo pipefail

version=${1:?usage: set-version.sh <version>}

fail() {
    echo "$*" >&2
    exit 1
}

case "$version" in
    v*) fail "Pass the version without the leading v, got '$version'." ;;
esac
printf '%s' "$version" | grep -Eq '^[0-9]+\.[0-9]+\.[0-9]+(-rc\.[0-9]+)?$' ||
    fail "'$version' is not a version; expected MAJOR.MINOR.PATCH or MAJOR.MINOR.PATCH-rc.N."

file=gradle.properties
[ -f "$file" ] || fail "No $file in current directory."

tmp=$(mktemp)
trap 'rm -f "$tmp"' EXIT

awk -v version="$version" '
    /^version=/ && !replaced {
        print "version=" version
        replaced = 1
        next
    }
    { print }
    END {
        if (!replaced) {
            print "No version= line in gradle.properties." > "/dev/stderr"
            exit 1
        }
    }
' "$file" >"$tmp"
cat "$tmp" >"$file"

echo "Set version to $version in $file."

case "$version" in
    *-rc.*) exit 0 ;;
esac
readme=README.md
[ -f "$readme" ] || fail "No $readme in current directory."
awk -v version="$version" '
    /id\("io\.github\.onemorelint\.kotachi"\) version "[^"]*"/ {
        sub(/version "[^"]*"/, "version \"" version "\"")
        replaced = 1
    }
    { print }
    END {
        if (!replaced) {
            print "No plugin snippet with a version in README.md." > "/dev/stderr"
            exit 1
        }
    }
' "$readme" >"$tmp"
cat "$tmp" >"$readme"
echo "Set version to $version in $readme."
