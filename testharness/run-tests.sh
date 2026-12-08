#!/usr/bin/env bash
# Headless end-to-end tests for FastCushionLine.
#
# Builds the mod with Gradle/Loom, builds the test-harness mod, then runs the real
# Minecraft client under a virtual display. The harness creates a flat test world,
# builds each scenario's terrain, runs /fcl target through the mod and writes the
# results to run/fcltest-results.txt (one top-down screenshot per scenario goes to
# run/screenshots/), then quits.
#
# Needs: a GA JDK 25 (JAVA_HOME), Xvfb and Mesa (software OpenGL).
# Usage:  testharness/run-tests.sh                 # all scenarios
#         testharness/run-tests.sh flat,chasm_spur # just these
#         FCL_DEBUG=1 testharness/run-tests.sh ... # plus a per-action trace in the log
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"
JAVAC="${JAVA_HOME:+$JAVA_HOME/bin/}javac"
JAR="${JAVA_HOME:+$JAVA_HOME/bin/}jar"

./gradlew build --console=plain -q

# Compile the harness against the mod, the Loom-prepared Minecraft jars and every
# dependency jar Gradle has cached.
MOD_JAR="$(ls build/libs/fastcushionline-*.jar | grep -v -- -sources.jar | head -1)"
CP="$( (find .gradle/loom-cache/minecraftMaven -name '*.jar'; find "${GRADLE_USER_HOME:-$HOME/.gradle}/caches/modules-2/files-2.1" -name '*.jar') | tr '\n' ':')$MOD_JAR"
rm -rf testharness/out && mkdir -p testharness/out
"$JAVAC" -d testharness/out -cp "$CP" testharness/src/fcltest/FclTest.java
cp testharness/resources/fabric.mod.json testharness/out/
(cd testharness/out && "$JAR" cf ../fcltest.jar .)
mkdir -p run/mods && cp testharness/fcltest.jar run/mods/fcltest.jar

# Unattended game settings (no pause on lost focus, no onboarding screens).
if [ ! -f run/options.txt ]; then
	printf '%s\n' pauseOnLostFocus:false onboardAccessibility:false tutorialStep:none \
		skipMultiplayerWarning:true joinedFirstServer:true renderDistance:6 simulationDistance:6 \
		maxFps:30 narrator:0 soundCategory_master:0.0 > run/options.txt
fi

# Virtual display. The Composite extension provides the 32-bit visuals SDL wants,
# and SDL is told to use EGL because Xvfb's GLX has no sRGB-capable visual.
if [ -z "${DISPLAY:-}" ]; then
	export DISPLAY=:99
	pgrep -f "Xvfb :99" > /dev/null || { Xvfb :99 -screen 0 1280x720x24 +extension GLX +extension Composite \
		+extension RENDER -nolisten tcp > /dev/null 2>&1 & sleep 2; }
fi
export SDL_VIDEO_FORCE_EGL=1
export FCLTEST_ONLY="${1:-}"
# FCLTEST_WORLD=real runs trips through real biomes of a generated world (FCLTEST_SEED to pick one).

rm -f run/fcltest-results.txt
./gradlew runClient --console=plain -q > run/fcltest-game.log 2>&1 || true
cat run/fcltest-results.txt
