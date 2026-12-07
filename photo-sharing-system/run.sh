#!/usr/bin/env bash
# Compile with plain javac (JDK 21+, no dependencies) and start the server.
set -euo pipefail
cd "$(dirname "$0")"
rm -rf out && mkdir -p out
javac -d out $(find src -name '*.java')
exec java -cp out com.photoshare.App
