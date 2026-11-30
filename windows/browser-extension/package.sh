#!/usr/bin/env bash
# package.sh <out.zip>      -- the store copy of the extension (no key: the store gives the ID)
# package.sh --dev <dir>    -- an unpacked developer copy whose manifest carries dev-key.txt (README.md)
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
files=(manifest.json background.js open.html open.js img _locales)
if [[ "${1:-}" == "--dev" ]]; then
  out="${2:?usage: package.sh --dev <dir>}"
  rm -rf "$out"
  mkdir -p "$out"
  for f in "${files[@]}"; do cp -r "$here/$f" "$out/"; done
  key="$(tr -d '\r\n' < "$here/dev-key.txt")"
  py=python3
  command -v python3 > /dev/null || py=python
  "$py" - "$out/manifest.json" "$key" <<'EOF'
import json, sys
p, key = sys.argv[1], sys.argv[2]
m = json.load(open(p, encoding="utf-8"))
m["key"] = key
json.dump(m, open(p, "w", encoding="utf-8"), indent=2, ensure_ascii=False)
EOF
  echo "unpacked developer copy in $out"
else
  out="${1:?usage: package.sh <out.zip>}"
  case "$out" in /*|[A-Za-z]:*) ;; *) out="$PWD/$out" ;; esac
  rm -f "$out"
  mkdir -p "$(dirname "$out")"
  py=python3
  command -v python3 > /dev/null || py=python
  # The files at the archive's root, as the stores want them; Python's zipfile, so no zip program is needed.
  (cd "$here" && "$py" - "$out" "${files[@]}" <<'EOF'
import os, sys, zipfile
out, names = sys.argv[1], sys.argv[2:]
with zipfile.ZipFile(out, "w", zipfile.ZIP_DEFLATED) as z:
    for n in names:
        paths = [n] if os.path.isfile(n) else sorted(os.path.join(d, f) for d, _, fs in os.walk(n) for f in fs)
        for p in paths:
            z.write(p, p.replace(os.sep, "/"))
EOF
  )
  echo "store copy in $out"
fi
