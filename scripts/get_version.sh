#!/usr/bin/env bash
# Print the SDK version (source of truth: Version.java).
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
sed -n 's/^  public static final String VERSION = "\(.*\)";$/\1/p' "$ROOT/src/main/java/dev/finatic/server/Version.java"
