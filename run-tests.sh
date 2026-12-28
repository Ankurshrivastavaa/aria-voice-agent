#!/usr/bin/env bash
set -e
cd "$(dirname "$0")"
mkdir -p out-test
javac -d out-test $(find src/main/java src/test/java -name '*.java')
CALL_LOG_FILE="$(mktemp -d)/calls.jsonl" java -cp out-test com.aura.aria.AriaEngineTest
