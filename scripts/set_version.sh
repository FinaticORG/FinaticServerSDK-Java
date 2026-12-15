#!/usr/bin/env bash
# Set the SDK version everywhere it appears, then regenerate (needs docker).
# Usage: scripts/set_version.sh 0.2.0
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"; cd "$ROOT"
V="${1:?usage: set_version.sh X.Y.Z}"
[[ "$V" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]] || { echo "not semver: $V" >&2; exit 1; }
sed -i "s/^  public static final String VERSION = \".*\";$/  public static final String VERSION = \"$V\";/" src/main/java/dev/finatic/server/Version.java
sed -i "s/^  artifactVersion: .*/  artifactVersion: $V/" config/openapi-generator.yaml
python3 - "$V" <<'PY'
import re, sys
from pathlib import Path
v = sys.argv[1]
pom = Path("pom.xml")
pom.write_text(re.sub(r"(<artifactId>finatic-server</artifactId>\s*<version>)[^<]+(</version>)", rf"\g<1>{v}\g<2>", pom.read_text(), count=1))
ex = Path("examples/pom.xml")
ex.write_text(re.sub(r"(<artifactId>finatic-server</artifactId>\s*<version>)[^<]+(</version>)", rf"\g<1>{v}\g<2>", ex.read_text(), count=1))
readme = Path("README.md")
text = readme.read_text()
text = re.sub(r"(<artifactId>finatic-server</artifactId>\s*<version>)[^<]+(</version>)", rf"\g<1>{v}\g<2>", text, count=1)
text = re.sub(r"(dev\.finatic:finatic-server:)[0-9][^\"`]*", rf"\g<1>{v}", text)
readme.write_text(text)
PY
scripts/generate.sh >/dev/null
echo "version set to $V"
