#!/usr/bin/env bash
#
# Tests install.sh against a local server that mirrors the GitHub Releases layout,
# including the /releases/latest redirect the script reads the version from.
#
#   test-install.sh kotachi-0.1.0.tar.gz 0.1.0
set -euo pipefail

archive=${1:?usage: test-install.sh <archive.tar.gz> <version>}
version=${2:?usage: test-install.sh <archive.tar.gz> <version>}
repo=$(cd "$(dirname "$0")/../.." && pwd -P)

fail() {
    echo "test-install: $*" >&2
    exit 1
}

work=$(mktemp -d)
server_pid=
cleanup() {
    [ -n "$server_pid" ] && kill "$server_pid" 2>/dev/null || true
    rm -rf "$work"
}
trap cleanup EXIT

mkdir -p "$work/site/download/v$version"
cp "$archive" "$work/site/download/v$version/kotachi-$version.tar.gz"
(cd "$work/site/download/v$version" && { sha256sum "kotachi-$version.tar.gz" 2>/dev/null || shasum -a 256 "kotachi-$version.tar.gz"; } >SHA256SUMS.txt)

cat >"$work/server.py" <<PY
import http.server, os, sys
os.chdir(sys.argv[1])
class Handler(http.server.SimpleHTTPRequestHandler):
    def do_GET(self):
        if self.path == "/latest":
            self.send_response(302)
            self.send_header("Location", "/tag/v$version")
            self.end_headers()
        elif self.path.startswith("/tag/"):
            self.send_response(200)
            self.end_headers()
            self.wfile.write(b"release page")
        else:
            super().do_GET()
    def log_message(self, *args):
        pass
server = http.server.HTTPServer(("127.0.0.1", 0), Handler)
print(server.server_address[1], flush=True)
server.serve_forever()
PY
python3 -I "$work/server.py" "$work/site" >"$work/port" &
server_pid=$!
for _ in $(seq 50); do [ -s "$work/port" ] && break; sleep 0.1; done
port=$(cat "$work/port")
url="http://127.0.0.1:$port"

home="$work/home"
mkdir -p "$home"
install() {
    env HOME="$home" PATH="$PATH" JAVA_HOME="${JAVA_HOME:-}" KOTACHI_RELEASES_URL="$url" sh "$repo/install.sh" "$@"
}

install 2>"$work/log" || { cat "$work/log" >&2; fail "install failed"; }
grep -q "installed kotachi $version at $home/.local/bin/kotachi" "$work/log" || { cat "$work/log" >&2; fail "the installed version was not printed"; }
[ "$("$home/.local/bin/kotachi" --version)" = "kotachi $version" ] || fail "the installed kotachi reports another version"
[ -f "$home/.local/share/kotachi/$version/.kotachi-install" ] || fail "no marker in the install directory"
echo "ok: latest via redirect, checksum, link, version printed"

install 2>"$work/log" || { cat "$work/log" >&2; fail "a second install failed"; }
echo "ok: reinstall over its own install"

# A directory the installer did not create is never deleted.
rm -rf "$home/.local/share/kotachi/$version"
mkdir -p "$home/.local/share/kotachi/$version"
echo keep >"$home/.local/share/kotachi/$version/user-file"
if install 2>"$work/log"; then fail "install replaced a directory it did not create"; fi
[ -f "$home/.local/share/kotachi/$version/user-file" ] || fail "a foreign directory was deleted"
grep -q "was not created by this installer" "$work/log" || fail "the refusal does not say why"
rm -rf "$home/.local/share/kotachi/$version"
echo "ok: foreign directory left alone"

# A foreign file at the link location is not replaced.
rm -f "$home/.local/bin/kotachi"
echo '#!/bin/sh' >"$home/.local/bin/kotachi"
if install 2>"$work/log"; then fail "install replaced a foreign kotachi"; fi
grep -q "is not a kotachi link made by this installer" "$work/log" || fail "the refusal does not say why"
rm -f "$home/.local/bin/kotachi"
echo "ok: foreign link left alone"

# Without curl the script says so before doing anything.
mkdir -p "$work/nocurl"
for tool in sh uname tar mkdir rm cat sed head awk cut mktemp; do
    path=$(command -v "$tool") && ln -sf "$path" "$work/nocurl/$tool"
done
if env -i HOME="$home" PATH="$work/nocurl" KOTACHI_RELEASES_URL="$url" "$work/nocurl/sh" "$repo/install.sh" 2>"$work/log"; then
    fail "install succeeded without curl"
fi
grep -q "curl is required" "$work/log" || { cat "$work/log" >&2; fail "missing curl was not explained"; }
echo "ok: missing curl explained"

# A wrong checksum aborts.
echo "0000000000000000000000000000000000000000000000000000000000000000  kotachi-$version.tar.gz" >"$work/site/download/v$version/SHA256SUMS.txt"
if install 2>"$work/log"; then fail "install accepted a wrong checksum"; fi
grep -q "checksum mismatch" "$work/log" || fail "the checksum failure was not explained"
echo "ok: checksum mismatch refused"
