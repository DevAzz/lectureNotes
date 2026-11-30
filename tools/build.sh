#!/bin/sh
set -eu

usage() {
    printf 'Usage: sh tools/build.sh [--app-image | --installer [VERSION]]\n' >&2
    exit 2
}

mode=${1:-jar}
app_version=${2-1.0.0}
case "$#:$mode" in
    0:jar|1:--app-image|1:--installer|2:--installer) ;;
    *) usage ;;
esac
if ! printf '%s\n' "$app_version" | grep -Eq '^[1-9][0-9]*\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)$'; then
    printf 'Expected a numeric MAJOR.MINOR.PATCH version with MAJOR greater than zero.\n' >&2
    exit 2
fi

project=$(CDPATH='' cd -- "$(dirname -- "$0")/.." && pwd)
cd "$project"
java=java
if [ -n "${JAVA_HOME:-}" ]; then java="$JAVA_HOME/bin/java"; fi
java_settings=$("$java" -XshowSettings:properties -version 2>&1)
jdk=$(printf '%s\n' "$java_settings" | sed -n 's/^ *java.home = //p')
arch=$(printf '%s\n' "$java_settings" | sed -n 's/^ *os.arch = //p')
export JAVA_HOME="$jdk"
os=$(uname -s)
case "$os:$arch" in
    Linux:amd64|Linux:x86_64) classifier=linux ;;
    Darwin:x86_64|Darwin:amd64) classifier=mac; mac_arch=x64 ;;
    Darwin:aarch64|Darwin:arm64) classifier=mac-aarch64; mac_arch=arm64 ;;
    *) printf 'Unsupported desktop build: %s / %s\n' "$os" "$arch" >&2; exit 2 ;;
esac

mkdir -p "$project/target"
input=$(mktemp -d "$project/target/desktop-$classifier-XXXXXX")
mvn -B -ntp "-Dlecturenotes.runtime.dependencies=$input/lib" package
jar="$input/lecture-notes.jar"
cp "$project/target/lectureNotes-1.0-SNAPSHOT.jar" "$jar"

fx=javafx.controls,javafx.media
access=--enable-native-access=javafx.graphics,javafx.media,ALL-UNNAMED
fx_path=''
for module in base graphics controls media; do
    set -- "$input/lib/javafx-$module-"*"-$classifier.jar"
    [ -f "$1" ] || { printf 'JavaFX module for %s is missing: %s\n' "$classifier" "$module" >&2; exit 1; }
    fx_path="${fx_path:+$fx_path:}$1"
done
"$java" --module-path "$fx_path" --add-modules "$fx" "$access" -jar "$jar" --check

if [ "$mode" = jar ]; then
    printf 'Application JAR: %s\n' "$jar"
    exit 0
fi

mkdir -p "$project/target/dist"
distribution=$(mktemp -d "$project/target/dist/recordnotes-$classifier-XXXXXX")
set --
if [ "$os" = Darwin ]; then
    set -- --mac-package-identifier org.example.lecturenotes
    if [ "$mode" = --installer ] && [ -n "${RECORDNOTES_MAC_SIGN_IDENTITY:-}" ]; then
        set -- "$@" --mac-sign --mac-signing-key-user-name "$RECORDNOTES_MAC_SIGN_IDENTITY"
    fi
fi
"$jdk/bin/jpackage" --type app-image --name RecordNotes --dest "$distribution" \
    --app-version "$app_version" --input "$input" --main-jar lecture-notes.jar --main-class org.example.Main \
    --module-path "$jdk/jmods:$fx_path" \
    --add-modules "java.desktop,java.net.http,java.sql,jdk.crypto.ec,jdk.zipfs,$fx" \
    --java-options "--add-modules=$fx" --java-options "$access" "$@"

case "$os" in
    Darwin) launcher="$distribution/RecordNotes.app/Contents/MacOS/RecordNotes" ;;
    Linux) launcher="$distribution/RecordNotes/bin/RecordNotes" ;;
esac
"$launcher" --check

if [ "$mode" = --app-image ]; then
    printf '%s\n' "$launcher"
    exit 0
fi

case "$os" in
    Linux)
        # xdg-desktop-menu expects the shared menu directories even on a minimal system.
        "$jdk/bin/jpackage" --type deb --name RecordNotes --app-version "$app_version" \
            --app-image "$distribution/RecordNotes" --dest "$distribution" \
            --linux-package-name recordnotes --linux-shortcut \
            --linux-package-deps 'ffmpeg, pulseaudio-utils, libatomic1, libgtk-3-0, desktop-file-utils, gnome-menus'
        printf '%s\n' "$distribution"/*.deb
        ;;
    Darwin)
        set --
        if [ -n "${RECORDNOTES_MAC_SIGN_IDENTITY:-}" ]; then
            set -- --mac-sign --mac-signing-key-user-name "$RECORDNOTES_MAC_SIGN_IDENTITY"
        fi
        "$jdk/bin/jpackage" --type dmg --name RecordNotes --app-version "$app_version" \
            --app-image "$distribution/RecordNotes.app" --dest "$distribution" "$@"
        installer="$distribution/RecordNotes-$app_version-macos-$mac_arch.dmg"
        mv "$distribution/RecordNotes-$app_version.dmg" "$installer"
        printf '%s\n' "$installer"
        ;;
esac
