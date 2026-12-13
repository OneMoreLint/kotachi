#!/bin/sh
# Installs kotachi from GitHub Releases.
#
#   curl -LsSf https://github.com/OneMoreLint/kotachi/releases/latest/download/install.sh | sh
#
# Settings (environment):
#   KOTACHI_VERSION      version to install, without the leading v (default: the latest release)
#   KOTACHI_INSTALL_DIR  where versions are unpacked (default: ~/.local/share/kotachi)
#   KOTACHI_BIN_DIR      where the `kotachi` link goes (default: ~/.local/bin)
#   KOTACHI_RELEASES_URL a mirror of the releases page (default: GitHub)
#
# kotachi is one platform-independent archive that runs on Java 17 or newer, so this script
# works wherever a POSIX shell, curl, tar and a JDK 17+ are available. On Windows, use the
# .zip from the release page.
#
# It only ever deletes directories it created itself (they carry a .kotachi-install marker).
set -eu

repo_url=${KOTACHI_RELEASES_URL:-https://github.com/OneMoreLint/kotachi/releases}
install_dir=${KOTACHI_INSTALL_DIR:-${HOME:?HOME is not set}/.local/share/kotachi}
bin_dir=${KOTACHI_BIN_DIR:-$HOME/.local/bin}
marker=.kotachi-install

say() {
    printf 'kotachi-install: %s\n' "$*" >&2
}

fail() {
    say "error: $*"
    exit 1
}

# Platform.
case $(uname -s) in
    Linux | Darwin | FreeBSD | OpenBSD | NetBSD) ;;
    MINGW* | MSYS* | CYGWIN*)
        fail "unsupported platform $(uname -s): on Windows, download kotachi-<version>.zip from $repo_url and run bin\\kotachi.bat"
        ;;
    *) fail "unsupported platform $(uname -s): kotachi needs a POSIX system with Java 17 or newer" ;;
esac

# Tools.
command -v curl >/dev/null 2>&1 || fail "curl is required to download kotachi; install curl and run this again"
command -v tar >/dev/null 2>&1 || fail "tar is required to unpack kotachi; install tar and run this again"
if command -v sha256sum >/dev/null 2>&1; then
    sha256() { sha256sum "$1" | cut -d ' ' -f 1; }
elif command -v shasum >/dev/null 2>&1; then
    sha256() { shasum -a 256 "$1" | cut -d ' ' -f 1; }
else
    fail "sha256sum or shasum is required to verify the download"
fi

# Java 17+, the same lookup the launcher uses.
if [ -n "${KOTACHI_JAVA_HOME:-}" ]; then
    java_cmd=$KOTACHI_JAVA_HOME/bin/java
elif [ -n "${JAVA_HOME:-}" ] && [ -x "$JAVA_HOME/bin/java" ]; then
    java_cmd=$JAVA_HOME/bin/java
else
    java_cmd=$(command -v java 2>/dev/null || true)
fi
[ -n "$java_cmd" ] && [ -x "$java_cmd" ] ||
    fail "no Java runtime found; kotachi needs JDK 17 or newer (set JAVA_HOME, or KOTACHI_JAVA_HOME)"
spec=$("$java_cmd" -XshowSettings:properties -version 2>&1 | sed -n 's/^ *java\.specification\.version = //p' | head -n 1)
major=${spec#1.}
major=${major%%.*}
case $major in
    '' | *[!0-9]*) fail "cannot tell the version of $java_cmd; kotachi needs JDK 17 or newer" ;;
esac
[ "$major" -ge 17 ] || fail "$java_cmd is Java $spec; kotachi needs JDK 17 or newer (set JAVA_HOME, or KOTACHI_JAVA_HOME)"

# Version: the latest release is read off the redirect GitHub serves for /releases/latest,
# which is not rate-limited the way the API is.
version=${KOTACHI_VERSION:-}
if [ -z "$version" ]; then
    effective=$(curl -sSfL -o /dev/null -w '%{url_effective}' "$repo_url/latest") ||
        fail "cannot reach $repo_url/latest"
    case $effective in
        */tag/v*) version=${effective##*/tag/v} ;;
        *) fail "cannot tell the latest version from $effective; set KOTACHI_VERSION" ;;
    esac
fi
version=${version#v}
case $version in
    *[!0-9A-Za-z.-]* | '') fail "'$version' is not a version" ;;
esac

archive=kotachi-$version.tar.gz
tmp=$(mktemp -d "${TMPDIR:-/tmp}/kotachi-install.XXXXXX")
stage=""
trap 'rm -rf "$tmp" ${stage:+"$stage"}' EXIT INT TERM

say "downloading kotachi $version"
curl -sSfL -o "$tmp/$archive" "$repo_url/download/v$version/$archive" ||
    fail "cannot download $repo_url/download/v$version/$archive"
curl -sSfL -o "$tmp/SHA256SUMS.txt" "$repo_url/download/v$version/SHA256SUMS.txt" ||
    fail "cannot download the checksums for $version"
want=$(awk -v f="$archive" '$2 == f || $2 == "*" f { print $1 }' "$tmp/SHA256SUMS.txt")
[ -n "$want" ] || fail "SHA256SUMS.txt for $version does not list $archive"
got=$(sha256 "$tmp/$archive")
[ "$want" = "$got" ] || fail "checksum mismatch for $archive: expected $want, got $got"

# Unpack next to the destination, then move into place.
mkdir -p "$install_dir" "$bin_dir"
target=$install_dir/$version
if [ -e "$target" ] && [ ! -f "$target/$marker" ]; then
    fail "$target exists and was not created by this installer; move it away and run this again"
fi
stage=$(mktemp -d "$install_dir/.staging.XXXXXX")
tar -xzf "$tmp/$archive" -C "$stage"
[ -x "$stage/kotachi-$version/bin/kotachi" ] || { rm -rf "$stage"; fail "$archive does not contain kotachi-$version/bin/kotachi"; }
: >"$stage/kotachi-$version/$marker"
if [ -e "$target" ]; then
    rm -rf "$target"
fi
mv "$stage/kotachi-$version" "$target"
rmdir "$stage"

# The link on PATH: replaced only if it is ours.
link=$bin_dir/kotachi
if [ -e "$link" ] || [ -h "$link" ]; then
    current=$(readlink "$link" 2>/dev/null || true)
    case $current in
        "$install_dir"/*) rm -f "$link" ;;
        *) fail "$link exists and is not a kotachi link made by this installer; remove it and run this again" ;;
    esac
fi
ln -s "$target/bin/kotachi" "$link"

# Older versions this installer made.
for old in "$install_dir"/*; do
    if [ -d "$old" ] && [ -f "$old/$marker" ] && [ "$old" != "$target" ]; then
        rm -rf "$old"
    fi
done

installed=$("$link" --version) || fail "the installed kotachi does not run: $link --version failed"
say "installed $installed at $link"
case ":${PATH:-}:" in
    *":$bin_dir:"*) ;;
    *) say "add $bin_dir to PATH to run kotachi from anywhere" ;;
esac
