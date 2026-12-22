#!/usr/bin/env bash
# Cross-compile libqemu-ipod.so for Android arm64-v8a (API 28).
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/../.." && pwd)"

# shellcheck source=env.sh
source "${SCRIPT_DIR}/env.sh"

export PATH="${TOOLCHAIN_BIN}:${PATH}"

QEMU_SRC_DIR="${BUILD_DIR}/qemu-src"
QEMU_BUILD_DIR="${BUILD_DIR}/qemu-arm64-build"
OUT_SO="${OUT_DIR}/libqemu-ipod.so"

# Fail early if static dependencies from Task 2 are missing.
if [[ ! -f "${DEPS_PREFIX}/lib/libglib-2.0.a" || ! -d "${DEPS_PKG_CONFIG_LIBDIR}" ]]; then
  echo "ERROR: Missing arm64-v8a static dependencies in ${DEPS_PREFIX}." >&2
  echo "Run: bash native/scripts/build-deps-arm64.sh" >&2
  exit 1
fi

# Cache meson wrap subprojects across apply-patches.sh's rsync --delete.
SUBPROJECT_CACHE="${BUILD_DIR}/qemu-subprojects"
SUBPROJECT_NAMES=(dtc keycodemapdb berkeley-softfloat-3 berkeley-testfloat-3)
mkdir -p "${SUBPROJECT_CACHE}"
for sp in "${SUBPROJECT_NAMES[@]}"; do
  if [[ -d "${QEMU_SRC_DIR}/subprojects/${sp}" ]]; then
    if [[ ! -d "${SUBPROJECT_CACHE}/${sp}" ]]; then
      mv "${QEMU_SRC_DIR}/subprojects/${sp}" "${SUBPROJECT_CACHE}/${sp}"
    else
      rm -rf "${QEMU_SRC_DIR}/subprojects/${sp}"
    fi
  fi
done

# Always sync pristine submodule + patches/qemu-android/*.patch cleanly.
bash "${SCRIPT_DIR}/apply-patches.sh"

for sp in "${SUBPROJECT_NAMES[@]}"; do
  if [[ -d "${SUBPROJECT_CACHE}/${sp}" ]]; then
    cp -a "${SUBPROJECT_CACHE}/${sp}" "${QEMU_SRC_DIR}/subprojects/${sp}"
  fi
done

# Ensure host tools and NDK LLVM tools are selected cleanly with zero host pkg-config leakage.
export PKG_CONFIG_PATH=""
export PKG_CONFIG_LIBDIR="${DEPS_PKG_CONFIG_LIBDIR}"
export PKG_CONFIG="$(command -v pkg-config)"

mkdir -p "${QEMU_BUILD_DIR}" "${OUT_DIR}"

EXTRA_CFLAGS="-fPIC -I${DEPS_PREFIX}/include"
EXTRA_LDFLAGS="-L${DEPS_PREFIX}/lib -lcrypto -Wl,-z,max-page-size=16384"

CONFIGURE_ARGS=(
  --cross-prefix="${ANDROID_TRIPLE}${API_LEVEL}-"
  --target-list=arm-softmmu
  --disable-sdl
  --disable-gtk
  --disable-vnc
  --disable-cocoa
  --disable-capstone
  --disable-slirp
  --disable-curses
  --disable-docs
  --disable-tools
  --disable-guest-agent
  --disable-werror
  --disable-vhost-user
  --disable-vhost-kernel
  --disable-vhost-net
  --disable-vhost-crypto
  --disable-vhost-user-blk-server
  --disable-vhost-vdpa
  --disable-libvduse
  --disable-vduse-blk-export
  --disable-dbus-display
  --disable-virtfs
  --disable-tpm
  --disable-keyring
  --disable-multiprocess
  --disable-plugins
  --disable-replication
  --disable-l2tpv3
  --disable-hv-balloon
  --disable-attr
  --enable-pie
  --enable-tcg
  --audio-drv-list=
  --extra-cflags="${EXTRA_CFLAGS}"
  --extra-ldflags="${EXTRA_LDFLAGS}"
  -Dandroid_shared_lib=true
  -Db_staticpic=true
)

# Force static pkg-config resolution so QEMU never attempts to link dynamic host/dep libs.
export PKG_CONFIG_ALL_STATIC=1

CONFIGURE_CMD_STAMP="${QEMU_BUILD_DIR}/.configure-args"
CURRENT_ARGS="$(printf '%s\n' "${CONFIGURE_ARGS[@]}")"

if [[ ! -f "${QEMU_BUILD_DIR}/build.ninja" ]] \
   || [[ ! -f "${CONFIGURE_CMD_STAMP}" ]] \
   || [[ "$(cat "${CONFIGURE_CMD_STAMP}")" != "${CURRENT_ARGS}" ]] \
   || [[ "${FORCE_CONFIGURE:-0}" == "1" ]]; then
  echo "Configuring QEMU arm-softmmu as Android arm64-v8a shared library..."
  (
    cd "${QEMU_BUILD_DIR}"
    "${QEMU_SRC_DIR}/configure" "${CONFIGURE_ARGS[@]}"
  )
  for sp in "${SUBPROJECT_NAMES[@]}"; do
    if [[ -d "${QEMU_SRC_DIR}/subprojects/${sp}" && ! -d "${SUBPROJECT_CACHE}/${sp}" ]]; then
      cp -a "${QEMU_SRC_DIR}/subprojects/${sp}" "${SUBPROJECT_CACHE}/${sp}"
    fi
  done
  printf '%s\n' "${CURRENT_ARGS}" > "${CONFIGURE_CMD_STAMP}"
else
  echo "Reusing existing QEMU configuration in ${QEMU_BUILD_DIR} (set FORCE_CONFIGURE=1 to reconfigure)."
fi

echo "Building libqemu-ipod.so with ninja (${NPROC} jobs)..."
ninja -C "${QEMU_BUILD_DIR}" -j "${NPROC}" libqemu-ipod.so

BUILT_SO="${QEMU_BUILD_DIR}/libqemu-ipod.so"
if [[ ! -f "${BUILT_SO}" ]]; then
  echo "ERROR: Expected build artifact not found: ${BUILT_SO}" >&2
  exit 1
fi

UNSTRIPPED_BYTES="$(stat -c%s "${BUILT_SO}")"
cp -f "${BUILT_SO}" "${OUT_SO}"
"${STRIP}" --strip-unneeded "${OUT_SO}"
STRIPPED_BYTES="$(stat -c%s "${OUT_SO}")"

echo "Built ${OUT_SO}"
echo "  unstripped: ${UNSTRIPPED_BYTES} bytes (${BUILT_SO})"
echo "  stripped:   ${STRIPPED_BYTES} bytes (${OUT_SO})"
