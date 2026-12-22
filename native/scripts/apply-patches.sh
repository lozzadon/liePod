#!/usr/bin/env bash
# Sync third_party/qemu-ipod-classic into native/build/qemu-src (leaving the
# submodule pristine) and apply patches/qemu-android/*.patch with zero fuzz.
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/../.." && pwd)"

SUBMODULE_DIR="${REPO_ROOT}/third_party/qemu-ipod-classic"
PATCH_DIR="${REPO_ROOT}/patches/qemu-android"
DST_DIR="${REPO_ROOT}/native/build/qemu-src"

if [[ ! -f "${SUBMODULE_DIR}/meson.build" ]]; then
  echo "ERROR: qemu-ipod-classic submodule missing at ${SUBMODULE_DIR}" >&2
  exit 1
fi

if [[ ! -d "${PATCH_DIR}" ]]; then
  echo "ERROR: patch directory missing at ${PATCH_DIR}" >&2
  exit 1
fi

mapfile -t PATCHES < <(find "${PATCH_DIR}" -maxdepth 1 -type f -name '*.patch' | sort)
if [[ ${#PATCHES[@]} -eq 0 ]]; then
  echo "ERROR: no .patch files found in ${PATCH_DIR}" >&2
  exit 1
fi

mkdir -p "${DST_DIR}"
echo "Syncing ${SUBMODULE_DIR} -> ${DST_DIR} (excluding .git)..."
rsync -a --delete --exclude='.git' "${SUBMODULE_DIR}/" "${DST_DIR}/"

for p in "${PATCHES[@]}"; do
  echo "Applying $(basename "${p}")..."
  patch -d "${DST_DIR}" -p1 -F 0 --batch --forward -i "${p}"
done

# Ensure zero reject files exist for patched files (patch -F 0 already exits
# non-zero on failure, this is an extra safeguard).
if find "${DST_DIR}/hw/arm/ipod_classic" "${DST_DIR}/include/hw/arm/ipod_classic" \
    -maxdepth 1 -name '*.rej' | grep -q .; then
  echo "ERROR: reject files detected after patching!" >&2
  exit 1
fi

echo "Applied ${#PATCHES[@]} patches cleanly to ${DST_DIR}."
