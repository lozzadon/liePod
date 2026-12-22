#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/../.." && pwd)"

if [[ -f "${SCRIPT_DIR}/env.sh" ]]; then
  # shellcheck source=env.sh
  source "${SCRIPT_DIR}/env.sh"
fi

DEPS_PREFIX="${DEPS_PREFIX:-${REPO_ROOT}/native/deps/arm64-v8a}"
BUILD_DIR="${BUILD_DIR:-${REPO_ROOT}/native/build}"
MESON_CROSS_FILE="${MESON_CROSS_FILE:-${BUILD_DIR}/android-arm64.meson}"
ANDROID_NDK_HOME="${ANDROID_NDK_HOME:-/opt/android-sdk/ndk/27.2.12479018}"
TOOLCHAIN_BIN="${TOOLCHAIN_BIN:-${ANDROID_NDK_HOME}/toolchains/llvm/prebuilt/linux-x86_64/bin}"
READELF="${READELF:-${TOOLCHAIN_BIN}/llvm-readelf}"

failures=0
fail() {
  echo "FAIL: $*" >&2
  failures=$((failures + 1))
}

if [[ ! -d "${DEPS_PREFIX}" ]]; then
  echo "FAIL: Missing deps prefix directory: ${DEPS_PREFIX}" >&2
  exit 1
fi

if [[ ! -x "${READELF}" ]]; then
  echo "FAIL: llvm-readelf not found or not executable: ${READELF}" >&2
  exit 1
fi

REQUIRED_LIBS=(
  "libz.a"
  "libffi.a"
  "libpcre2-8.a"
  "libintl.a"
  "libglib-2.0.a"
  "libgthread-2.0.a"
  "libgmodule-2.0.a"
  "libgobject-2.0.a"
  "libgio-2.0.a"
  "libpixman-1.a"
  "libcrypto.a"
)

for lib in "${REQUIRED_LIBS[@]}"; do
  archive="${DEPS_PREFIX}/lib/${lib}"
  if [[ ! -f "${archive}" ]]; then
    fail "Missing static archive: ${archive}"
    continue
  fi
  if [[ ! -s "${archive}" ]]; then
    fail "Empty static archive: ${archive}"
    continue
  fi

  header_out="$("${READELF}" -h "${archive}" 2>&1)" || {
    fail "llvm-readelf failed on ${archive}: ${header_out}"
    continue
  }

  classes="$(printf '%s\n' "${header_out}" | awk '/^[[:space:]]*Class:/{print $2}')"
  machines="$(printf '%s\n' "${header_out}" | awk '/^[[:space:]]*Machine:/{print $2}')"

  if [[ -z "${classes}" || -z "${machines}" ]]; then
    fail "No ELF object headers found in ${archive}"
    continue
  fi

  bad_class="$(printf '%s\n' "${classes}" | grep -v '^ELF64$' || true)"
  bad_machine="$(printf '%s\n' "${machines}" | grep -v '^AArch64$' || true)"
  if [[ -n "${bad_class}" ]]; then
    fail "Non-ELF64 object(s) in ${archive}: ${bad_class}"
  fi
  if [[ -n "${bad_machine}" ]]; then
    fail "Non-AArch64 object(s) in ${archive}: ${bad_machine}"
  fi
  obj_count="$(printf '%s\n' "${machines}" | wc -l | tr -d ' ')"
  echo "OK: ${lib} (${obj_count} ELF64 AArch64 objects)"
done

# Guard against stray shared libraries that could cause unwanted DT_NEEDED entries.
stray_so="$(find "${DEPS_PREFIX}/lib" -maxdepth 1 \( -name '*.so' -o -name '*.so.*' \) 2>/dev/null || true)"
if [[ -n "${stray_so}" ]]; then
  fail "Unexpected shared library file(s) in ${DEPS_PREFIX}/lib:\n${stray_so}"
fi

PC_DIR="${DEPS_PREFIX}/lib/pkgconfig"
if [[ ! -d "${PC_DIR}" ]]; then
  fail "Missing pkg-config directory: ${PC_DIR}"
fi

REQUIRED_PCS=(
  "zlib"
  "libffi"
  "libpcre2-8"
  "glib-2.0"
  "gthread-2.0"
  "gmodule-no-export-2.0"
  "gobject-2.0"
  "gio-2.0"
  "pixman-1"
  "libcrypto"
)

for pc in "${REQUIRED_PCS[@]}"; do
  if ! PKG_CONFIG_PATH="" PKG_CONFIG_LIBDIR="${PC_DIR}" pkg-config --exists "${pc}"; then
    fail "pkg-config cannot find '${pc}' in ${PC_DIR}"
  else
    ver="$(PKG_CONFIG_PATH="" PKG_CONFIG_LIBDIR="${PC_DIR}" pkg-config --modversion "${pc}")"
    cflags="$(PKG_CONFIG_PATH="" PKG_CONFIG_LIBDIR="${PC_DIR}" pkg-config --cflags "${pc}")"
    if [[ "${cflags}" == *"/usr/include"* ]]; then
      fail "pkg-config --cflags ${pc} leaked host /usr/include: ${cflags}"
    fi
    echo "OK: pkg-config ${pc} (${ver})"
  fi
done

if [[ ! -f "${MESON_CROSS_FILE}" ]]; then
  fail "Missing meson cross-file: ${MESON_CROSS_FILE}"
elif ! grep -q "${PC_DIR}" "${MESON_CROSS_FILE}"; then
  fail "Meson cross-file ${MESON_CROSS_FILE} does not reference ${PC_DIR}"
else
  echo "OK: meson cross-file ${MESON_CROSS_FILE}"
fi

if [[ "${failures}" -ne 0 ]]; then
  echo "FAILED: ${failures} verification error(s)" >&2
  exit 1
fi

echo "PASS: all arm64-v8a static dependencies verified in ${DEPS_PREFIX}"
