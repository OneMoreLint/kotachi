#!/bin/sh
# kotachi launcher.
#
# It exports nothing: Gradle and every other process kotachi starts sees the caller's
# environment unchanged. Settings reach the JVM as -D options only.
set -eu

self=$0
while [ -h "$self" ]; do
    link=$(readlink "$self")
    case $link in
        /*) self=$link ;;
        *) self=$(dirname "$self")/$link ;;
    esac
done
KOTACHI_HOME_DIR=$(cd "$(dirname "$self")/.." && pwd -P)

if [ -n "${KOTACHI_JAVA_HOME:-}" ]; then
    java_cmd=$KOTACHI_JAVA_HOME/bin/java
elif [ -n "${JAVA_HOME:-}" ] && [ -x "$JAVA_HOME/bin/java" ]; then
    java_cmd=$JAVA_HOME/bin/java
else
    java_cmd=$(command -v java 2>/dev/null || true)
fi
if [ -z "$java_cmd" ] || [ ! -x "$java_cmd" ]; then
    echo "kotachi: no Java runtime found; install JDK 17 or newer, or set JAVA_HOME (or KOTACHI_JAVA_HOME)" >&2
    exit 2
fi

real_java=$java_cmd
while [ -h "$real_java" ]; do
    link=$(readlink "$real_java")
    case $link in
        /*) real_java=$link ;;
        *) real_java=$(dirname "$real_java")/$link ;;
    esac
done
java_home=$(cd "$(dirname "$real_java")/.." && pwd -P)
spec=
if [ -r "$java_home/release" ]; then
    spec=$(sed -n 's/^JAVA_VERSION="\([^"]*\)".*/\1/p' "$java_home/release" | head -n 1)
fi
if [ -z "$spec" ]; then
    spec=$("$java_cmd" -XshowSettings:properties -version 2>&1 | sed -n 's/^ *java\.specification\.version = //p' | head -n 1)
fi
major=${spec#1.}
major=${major%%.*}
major=${major%%-*}
case $major in
    '' | *[!0-9]*)
        echo "kotachi: cannot tell the version of $java_cmd; kotachi needs JDK 17 or newer" >&2
        exit 2
        ;;
esac
if [ "$major" -lt 17 ]; then
    echo "kotachi: $java_cmd is Java $spec; kotachi needs JDK 17 or newer (set KOTACHI_JAVA_HOME)" >&2
    exit 2
fi

# A JVM crash report goes to the temp directory, never into the project being analyzed.
jvm_opts="-Xss16m -XX:+UseParallelGC"
error_file="-XX:ErrorFile=${TMPDIR:-/tmp}/kotachi-hs_err_pid%p.log"
if [ "$major" -ge 23 ]; then
    # The bundled IntelliJ core still uses sun.misc.Unsafe; keep newer JDKs quiet about it.
    jvm_opts="$jvm_opts --sun-misc-unsafe-memory-access=allow"
fi
stdout_tty=false
stderr_tty=false
[ -t 1 ] && stdout_tty=true
[ -t 2 ] && stderr_tty=true

extra_opts=${KOTACHI_OPTS:-}
# kotachi's own settings stop here; the user's build must not see them.
unset KOTACHI_OPTS KOTACHI_JAVA_HOME

# shellcheck disable=SC2086
exec "$java_cmd" $jvm_opts "$error_file" $extra_opts \
    -Dkotachi.stdout.tty=$stdout_tty -Dkotachi.stderr.tty=$stderr_tty \
    -cp "@CLASSPATH@" io.pfaulabs.kotachi.MainKt "$@"
