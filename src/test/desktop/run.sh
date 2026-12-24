#!/usr/bin/env bash
# Tries the plugin in a real Fiji (see Desk.java): compiles the check against that Fiji and starts it.
# Give it a fresh copy of Fiji, not one in use: it takes the plugin out of it and puts this jar and the check's own in.
#   run.sh <folder of a fresh Fiji> <the plugin's jar> <the last release's jar, or -> <folder for the results> <group>...
# Needs a JDK 11 or newer and a desktop nobody works on: it moves the mouse and types. On Linux Xvfb and a window manager do.
set -eu
here=$(cd "$(dirname "$0")" && pwd)
mkdir -p "$4"
full() { echo "$(cd "$(dirname "$1")" && pwd)/$(basename "$1")"; }
fiji=$(full "$1"); jar=$(full "$2"); last=$3; if [ "$last" != - ]; then last=$(full "$3"); fi; out=$(full "$4"); shift 4
case "$out" in *[[:space:]]*) echo "The folder for the results must have no space in its path (Java's options are split there): $out" >&2; exit 1;; esac
mkdir -p "$out/classes/inside" "$out/classes/outside" "$out/classes/agent"
# (Windows' Java takes Windows' paths and separates them by ;)
path() { if command -v cygpath > /dev/null; then cygpath -m "$1"; else echo "$1"; fi; }
sep=:; if command -v cygpath > /dev/null; then sep=';'; fi
plugins=$(find "$fiji" -maxdepth 2 -type d -name plugins | head -n 1)
ij=$(find "$(dirname "$plugins")/jars" -maxdepth 1 -name 'ij-1*.jar' | head -n 1)
cd "$here"
# Inside Fiji Java 8 may run; outside the JDK that runs this
javac -nowarn --release 8 -encoding UTF-8 -Xlint:-options -cp "$(path "$ij")$sep$(path "$jar")" -d "$(path "$out/classes/inside")" inside/*.java Pictures.java
javac -nowarn -encoding UTF-8 -cp "$(path "$ij")" -d "$(path "$out/classes/outside")" outside/*.java Pictures.java
javac -nowarn --release 8 -encoding UTF-8 -Xlint:-options -d "$(path "$out/classes/agent")" agent/*.java
printf 'Premain-Class: UpdateQuestion\n' > "$out/classes/manifest"
jar cfm "$(path "$out/classes/agent.jar")" "$(path "$out/classes/manifest")" -C "$(path "$out/classes/agent")" .
printf 'Plugins, "PFV Desktop Check", edu.abc.berkeley.DeskPlugin\n' > "$out/classes/inside/plugins.config"
jar cf "$(path "$plugins/PFV_Desktop_Check.jar")" -C "$(path "$out/classes/inside")" .
mkdir -p "$(dirname "$plugins")/scripts/Plugins"
cp inside/PFV_Desktop_Script.groovy "$(dirname "$plugins")/scripts/Plugins/"
if [ "$last" != - ]; then last=$(path "$last"); fi
exec java -Xmx3g -Dapple.awt.UIElement=false -cp "$(path "$out/classes/outside")$sep$(path "$ij")" edu.abc.berkeley.Desk "$(path "$fiji")" "$(path "$jar")" "$last" "$(path "$out")" "$*"
