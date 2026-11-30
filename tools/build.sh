#!/bin/sh
set -eu

if [ "$#" -gt 1 ] || { [ "$#" -eq 1 ] && [ "$1" != '--app-image' ]; }; then
    printf 'Usage: sh tools/build.sh [--app-image]\n' >&2
    exit 2
fi
app_image=no
if [ "$#" -eq 1 ]; then app_image=yes; fi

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
    Darwin:x86_64|Darwin:amd64) classifier=mac ;;
    Darwin:aarch64|Darwin:arm64) classifier=mac-aarch64 ;;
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

if [ "$app_image" = no ]; then
    printf 'Application JAR: %s\n' "$jar"
    exit 0
fi

mkdir -p "$project/target/dist"
distribution=$(mktemp -d "$project/target/dist/recordnotes-$classifier-XXXXXX")
set --
if [ "$os" = Darwin ]; then set -- --mac-package-identifier org.example.lecturenotes; fi
"$jdk/bin/jpackage" --type app-image --name RecordNotes --dest "$distribution" \
    --input "$input" --main-jar lecture-notes.jar --main-class org.example.Main \
    --module-path "$jdk/jmods:$fx_path" \
    --add-modules "java.desktop,java.net.http,java.sql,jdk.crypto.ec,jdk.zipfs,$fx" \
    --java-options "--add-modules=$fx" --java-options "$access" "$@"

case "$os" in
    Darwin) launcher="$distribution/RecordNotes.app/Contents/MacOS/RecordNotes" ;;
    Linux) launcher="$distribution/RecordNotes/bin/RecordNotes" ;;
esac
"$launcher" --check
printf '%s\n' "$launcher"
