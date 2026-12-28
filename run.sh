#!/usr/bin/env bash
# Builds and runs Aria with nothing but a JDK 21+ (no Maven, no downloads).
set -e
cd "$(dirname "$0")"
mkdir -p out
javac -d out $(find src/main/java -name '*.java')
cp -r src/main/resources/* out/
echo "Open http://localhost:${PORT:-8080} in Chrome"
java -cp out com.aura.aria.Main
