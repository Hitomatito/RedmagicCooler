#!/usr/bin/env bash
# Regenera las bindings Kotlin desde la librería host de este revision.
#   ./scripts/generate-bindings.sh --write   actualiza el fichero checked-in
#   ./scripts/generate-bindings.sh           comprueba que no haya drift (CI)
set -euo pipefail
cd "$(dirname "$0")/.."

mode="${1:---check}"
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT

cargo build --locked --quiet
cargo run --locked --quiet --bin uniffi-bindgen -- \
  generate --library target/debug/libthermal_core.so \
  --language kotlin --out-dir "$tmp" --config uniffi.toml --no-format

generated="$tmp/com/hitomatito/redmagicooler/thermalcore/thermal_core.kt"
dest="../../app/src/main/java/com/hitomatito/redmagicooler/thermalcore/thermal_core.kt"

if [ "$mode" = "--write" ]; then
  mkdir -p "$(dirname "$dest")"
  cp "$generated" "$dest"
  echo "bindings actualizadas en $dest"
else
  diff -u "$dest" "$generated"
  echo "bindings alineadas con el crate Rust"
fi
