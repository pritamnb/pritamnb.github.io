#!/usr/bin/env bash
# Compile sources + tests and run the end-to-end test against a real server on a random port.
set -euo pipefail
cd "$(dirname "$0")"
rm -rf out && mkdir -p out
javac -d out $(find src test -name '*.java')
exec java -cp out com.photoshare.EndToEndTest
