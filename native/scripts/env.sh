#!/usr/bin/env bash
# Shared Android NDK r27c (arm64-v8a, API 28) cross-compilation environment for liePod.
# Source this file from native build and verification scripts.

if [[ -z "${REPO_ROOT:-}" ]]; then
  _ENV_SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
  REPO_ROOT="$(cd "${_ENV_SCRIPT_DIR}/../.." && pwd)"
  unset _ENV_SCRIPT_DIR
fi
export REPO_ROOT

export ANDROID_HOME="${ANDROID_HOME:-/opt/android-sdk}"
export ANDROID_SDK_ROOT="${ANDROID_SDK_ROOT:-${ANDROID_HOME}}"
export ANDROID_NDK_VERSION="${ANDROID_NDK_VERSION:-27.2.12479018}"
export ANDROID_NDK_HOME="${ANDROID_NDK_HOME:-${ANDROID_SDK_ROOT}/ndk/${ANDROID_NDK_VERSION}}"
export ANDROID_NDK_ROOT="${ANDROID_NDK_HOME}"

if [[ ! -d "${ANDROID_NDK_HOME}" ]]; then
  echo "ERROR: ANDROID_NDK_HOME not found: ${ANDROID_NDK_HOME}" >&2
  return 1 2>/dev/null || exit 1
fi

case "$(uname -s)-$(uname -m)" in
  Linux-x86_64)  _HOST_TAG="linux-x86_64" ;;
  Darwin-arm64)  _HOST_TAG="darwin-x86_64" ;;
  Darwin-x86_64) _HOST_TAG="darwin-x86_64" ;;
  *)             _HOST_TAG="linux-x86_64" ;;
esac
export HOST_TAG="${HOST_TAG:-${_HOST_TAG}}"
unset _HOST_TAG

export ANDROID_ABI="arm64-v8a"
export ANDROID_TRIPLE="aarch64-linux-android"
export API_LEVEL="28"

export TOOLCHAIN="${ANDROID_NDK_HOME}/toolchains/llvm/prebuilt/${HOST_TAG}"
export TOOLCHAIN_BIN="${TOOLCHAIN}/bin"
export SYSROOT="${TOOLCHAIN}/sysroot"

export CC="${TOOLCHAIN_BIN}/${ANDROID_TRIPLE}${API_LEVEL}-clang"
export CXX="${TOOLCHAIN_BIN}/${ANDROID_TRIPLE}${API_LEVEL}-clang++"
export AR="${TOOLCHAIN_BIN}/llvm-ar"
export RANLIB="${TOOLCHAIN_BIN}/llvm-ranlib"
export STRIP="${TOOLCHAIN_BIN}/llvm-strip"
export NM="${TOOLCHAIN_BIN}/llvm-nm"
export READELF="${TOOLCHAIN_BIN}/llvm-readelf"
export OBJCOPY="${TOOLCHAIN_BIN}/llvm-objcopy"
export LD="${TOOLCHAIN_BIN}/ld.lld"

export DEPS_PREFIX="${REPO_ROOT}/native/deps/${ANDROID_ABI}"
export DEPS_PKG_CONFIG_LIBDIR="${DEPS_PREFIX}/lib/pkgconfig"
export BUILD_DIR="${REPO_ROOT}/native/build"
export TARBALL_DIR="${BUILD_DIR}/tarballs"
export SRC_DIR="${BUILD_DIR}/src"
export STAMP_DIR="${BUILD_DIR}/stamps"
export MESON_CROSS_FILE="${BUILD_DIR}/android-arm64.meson"
export OUT_DIR="${BUILD_DIR}/out/${ANDROID_ABI}"

export COMMON_CFLAGS="-fPIC -O2"
export COMMON_LDFLAGS="-Wl,-z,max-page-size=16384"

if command -v nproc >/dev/null 2>&1; then
  export NPROC="$(nproc)"
else
  export NPROC="4"
fi
