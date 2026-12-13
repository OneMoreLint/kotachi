#!/usr/bin/env bash
#
# Prints the Homebrew formula for one release, for OneMoreLint/homebrew-tap.
#
#   homebrew-formula.sh 0.1.0 <sha256 of kotachi-0.1.0.tar.gz>
#
# The formula depends on Homebrew's openjdk and hands it to the launcher as
# KOTACHI_JAVA_HOME, which the launcher reads and unsets: the user's Gradle builds still
# see their own JAVA_HOME.
set -euo pipefail

version=${1:?usage: homebrew-formula.sh <version> <sha256>}
sha=${2:?usage: homebrew-formula.sh <version> <sha256>}

printf '%s' "$version" | grep -Eq '^[0-9]+\.[0-9]+\.[0-9]+$' || {
    echo "'$version' is not a release version; prereleases do not go to Homebrew." >&2
    exit 1
}
printf '%s' "$sha" | grep -Eq '^[0-9a-f]{64}$' || {
    echo "'$sha' is not a SHA-256." >&2
    exit 1
}

cat <<RUBY
class Kotachi < Formula
  desc "Whole-program linter for Kotlin that finds structural slop"
  homepage "https://github.com/OneMoreLint/kotachi"
  url "https://github.com/OneMoreLint/kotachi/releases/download/v${version}/kotachi-${version}.tar.gz"
  sha256 "${sha}"
  license "MIT"

  depends_on "openjdk"

  def install
    libexec.install Dir["*"]
    (bin/"kotachi").write_env_script libexec/"bin/kotachi", KOTACHI_JAVA_HOME: Language::Java.java_home
  end

  test do
    assert_equal "kotachi #{version}", shell_output("#{bin}/kotachi --version").strip
    assert_match "unknown command or path", shell_output("#{bin}/kotachi no-such-command 2>&1", 2)
  end
end
RUBY
