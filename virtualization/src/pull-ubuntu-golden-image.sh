#!/usr/bin/env bash
set -euo pipefail

# Usage: ./pull-ubuntu-golden-image.sh [arm64|amd64] [output-directory]
ARCH="${1:-arm64}"
DEST="${2:-$HOME/.local/share/virtualization/images}"
case "$ARCH" in arm64|amd64) ;; *) echo 'Unsupported architecture' >&2; exit 1;; esac
for cmd in curl qemu-img shasum sudo; do
  command -v "$cmd" >/dev/null || { echo "Missing command: $cmd" >&2; exit 1; }
done
BASE=https://cloud-images.ubuntu.com/releases/noble/release
REMOTE="ubuntu-24.04-server-cloudimg-${ARCH}.img"
NAME="ubuntu-24.04-${ARCH}.qcow2"
mkdir -p "$DEST"
DEST=$(cd "$DEST" && pwd -P)
FINAL="$DEST/$NAME"
if [[ -e "$FINAL" || -L "$FINAL" ]]; then
  echo "Refusing to overwrite existing image: $FINAL" >&2; exit 1
fi
WORK=$(mktemp -d "$DEST/.download.XXXXXXXX")
trap 'rm -rf "$WORK"' EXIT
curl -fL --retry 3 "$BASE/SHA256SUMS" -o "$WORK/SHA256SUMS"
curl -fL --retry 3 "$BASE/$REMOTE" -o "$WORK/$REMOTE"
EXPECTED=$(awk -v f="$REMOTE" '{n=$2; sub(/^\*/, "", n); if(n==f) print $1}' "$WORK/SHA256SUMS")
[[ "$EXPECTED" =~ ^[[:xdigit:]]{64}$ ]] || { echo 'Missing or invalid SHA256 checksum' >&2; exit 1; }
ACTUAL=$(shasum -a 256 "$WORK/$REMOTE" | awk '{print $1}')
[[ "$ACTUAL" == "$EXPECTED" ]] || { echo 'SHA256 mismatch' >&2; exit 1; }
echo 'SHA256 verified.'
INFO=$(qemu-img info --output=json "$WORK/$REMOTE")
printf '%s\n' "$INFO"
printf '%s\n' "$INFO" | grep -Eq '"format"[[:space:]]*:[[:space:]]*"qcow2"' || { echo 'Not a QCOW2 image' >&2; exit 1; }
qemu-img check -f qcow2 "$WORK/$REMOTE"
# Root ownership prevents ordinary users from restoring write permissions.
sudo chown 0 "$WORK/$REMOTE"
sudo chmod 0444 "$WORK/$REMOTE"
# Atomic, no-clobber publication on the same filesystem.
ln "$WORK/$REMOTE" "$FINAL"
rm -f "$WORK/$REMOTE"
[[ ! -e "$WORK/$REMOTE" ]] || { echo "Temporary hard link still exists" >&2; exit 1; }
# No immutable flags: deletion is controlled by the parent directory permissions.
ls -l "$FINAL"
echo "Read-only golden image: $FINAL"
