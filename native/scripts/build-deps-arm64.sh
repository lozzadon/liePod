#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=env.sh
source "${SCRIPT_DIR}/env.sh"

# Pinned upstream source archives (verified SHA-256 checksums)
ZLIB_VER="1.3.1"
ZLIB_URL="https://zlib.net/fossils/zlib-${ZLIB_VER}.tar.gz"
ZLIB_SHA256="9a93b2b7dfdac77ceba5a558a580e74667dd6fede4585b91eefb60f03b72df23"

LIBFFI_VER="3.4.6"
LIBFFI_URL="https://github.com/libffi/libffi/releases/download/v${LIBFFI_VER}/libffi-${LIBFFI_VER}.tar.gz"
LIBFFI_SHA256="b0dea9df23c863a7a50e825440f3ebffabd65df1497108e5d437747843895a4e"

PCRE2_VER="10.44"
PCRE2_URL="https://github.com/PCRE2Project/pcre2/releases/download/pcre2-${PCRE2_VER}/pcre2-${PCRE2_VER}.tar.gz"
PCRE2_SHA256="86b9cb0aa3bcb7994faa88018292bc704cdbb708e785f7c74352ff6ea7d3175b"

GLIB_MAJOR_MINOR="2.80"
GLIB_VER="2.80.5"
GLIB_URL="https://download.gnome.org/sources/glib/${GLIB_MAJOR_MINOR}/glib-${GLIB_VER}.tar.xz"
GLIB_SHA256="9f23a9de803c695bbfde7e37d6626b18b9a83869689dd79019bf3ae66c3e6771"

PIXMAN_VER="0.43.4"
PIXMAN_URL="https://www.cairographics.org/releases/pixman-${PIXMAN_VER}.tar.gz"
PIXMAN_SHA256="a0624db90180c7ddb79fc7a9151093dc37c646d8c38d3f232f767cf64b85a226"

OPENSSL_VER="3.3.7"
OPENSSL_URL="https://github.com/openssl/openssl/releases/download/openssl-${OPENSSL_VER}/openssl-${OPENSSL_VER}.tar.gz"
OPENSSL_SHA256="4900be54e81c4dfe00bb1a10dad33fd8414833573c40d0e9e3274d4ed32e53a2"

FORCE_REBUILD="${FORCE_REBUILD:-0}"

mkdir -p "${DEPS_PREFIX}/lib/pkgconfig" "${DEPS_PREFIX}/include" \
         "${TARBALL_DIR}" "${SRC_DIR}" "${STAMP_DIR}"

fetch_and_verify() {
  local filename="$1"
  local url="$2"
  local expected_sha="$3"
  local dest="${TARBALL_DIR}/${filename}"

  if [[ -f "${dest}" ]]; then
    local actual_sha
    actual_sha="$(sha256sum "${dest}" | awk '{print $1}')"
    if [[ "${actual_sha}" == "${expected_sha}" ]]; then
      echo "CACHE OK: ${filename}"
      return 0
    fi
    echo "WARN: SHA-256 mismatch for cached ${filename}, re-downloading..." >&2
    rm -f "${dest}"
  fi

  echo "DOWNLOAD: ${url}"
  curl -fsSL --retry 3 --retry-delay 2 -o "${dest}.tmp" "${url}"
  local actual_sha
  actual_sha="$(sha256sum "${dest}.tmp" | awk '{print $1}')"
  if [[ "${actual_sha}" != "${expected_sha}" ]]; then
    rm -f "${dest}.tmp"
    echo "ERROR: SHA-256 mismatch for ${filename}: expected ${expected_sha}, got ${actual_sha}" >&2
    exit 1
  fi
  mv "${dest}.tmp" "${dest}"
  echo "VERIFIED: ${filename} (${expected_sha})"
}

is_built() {
  local name="$1"
  local key="$2"
  local stamp="${STAMP_DIR}/${name}.stamp"
  if [[ "${FORCE_REBUILD}" == "1" ]]; then
    return 1
  fi
  [[ -f "${stamp}" && "$(cat "${stamp}")" == "${key}" ]]
}

mark_built() {
  local name="$1"
  local key="$2"
  printf '%s\n' "${key}" > "${STAMP_DIR}/${name}.stamp"
}

extract_tarball() {
  local filename="$1"
  local dirname="$2"
  rm -rf "${SRC_DIR}/${dirname}"
  tar -xf "${TARBALL_DIR}/${filename}" -C "${SRC_DIR}"
}

write_meson_cross_file() {
  local pkg_config_bin
  pkg_config_bin="$(command -v pkg-config)"
  local cmake_bin
  cmake_bin="$(command -v cmake)"

  cat > "${MESON_CROSS_FILE}" <<EOF
[binaries]
c = '${CC}'
cpp = '${CXX}'
ar = '${AR}'
strip = '${STRIP}'
ranlib = '${RANLIB}'
pkg-config = '${pkg_config_bin}'
cmake = '${cmake_bin}'

[built-in options]
c_args = ['-fPIC', '-O2', '-I${DEPS_PREFIX}/include']
cpp_args = ['-fPIC', '-O2', '-I${DEPS_PREFIX}/include']
c_link_args = ['-L${DEPS_PREFIX}/lib', '-Wl,-z,max-page-size=16384']
cpp_link_args = ['-L${DEPS_PREFIX}/lib', '-Wl,-z,max-page-size=16384']

[properties]
needs_exe_wrapper = true
pkg_config_libdir = '${DEPS_PKG_CONFIG_LIBDIR}'

[host_machine]
system = 'android'
cpu_family = 'aarch64'
cpu = 'aarch64'
endian = 'little'
EOF
  echo "WROTE: ${MESON_CROSS_FILE}"
}

build_zlib() {
  local key="zlib-${ZLIB_VER}-${ZLIB_SHA256}-api${API_LEVEL}"
  if is_built zlib "${key}" && [[ -f "${DEPS_PREFIX}/lib/libz.a" ]]; then
    echo "SKIP: zlib ${ZLIB_VER} (up to date)"
    return 0
  fi
  echo "=== Building zlib ${ZLIB_VER} ==="
  extract_tarball "zlib-${ZLIB_VER}.tar.gz" "zlib-${ZLIB_VER}"
  (
    builtin cd "${SRC_DIR}/zlib-${ZLIB_VER}"
    CHOST="${ANDROID_TRIPLE}" \
    CC="${CC}" \
    AR="${AR}" \
    RANLIB="${RANLIB}" \
    CFLAGS="${COMMON_CFLAGS}" \
    LDFLAGS="${COMMON_LDFLAGS}" \
    ./configure --static --prefix="${DEPS_PREFIX}"
    make -j"${NPROC}"
    make install
  )
  mark_built zlib "${key}"
}

build_libffi() {
  local key="libffi-${LIBFFI_VER}-${LIBFFI_SHA256}-api${API_LEVEL}"
  if is_built libffi "${key}" && [[ -f "${DEPS_PREFIX}/lib/libffi.a" ]]; then
    echo "SKIP: libffi ${LIBFFI_VER} (up to date)"
    return 0
  fi
  echo "=== Building libffi ${LIBFFI_VER} ==="
  extract_tarball "libffi-${LIBFFI_VER}.tar.gz" "libffi-${LIBFFI_VER}"
  (
    builtin cd "${SRC_DIR}/libffi-${LIBFFI_VER}"
    CC="${CC}" \
    CXX="${CXX}" \
    AR="${AR}" \
    RANLIB="${RANLIB}" \
    STRIP="${STRIP}" \
    CFLAGS="${COMMON_CFLAGS}" \
    CXXFLAGS="${COMMON_CFLAGS}" \
    LDFLAGS="${COMMON_LDFLAGS}" \
    ./configure \
      --host="${ANDROID_TRIPLE}" \
      --prefix="${DEPS_PREFIX}" \
      --enable-static \
      --disable-shared \
      --disable-docs \
      --disable-multi-os-directory
    make -j"${NPROC}"
    make install
  )
  mark_built libffi "${key}"
}

build_pcre2() {
  local key="pcre2-${PCRE2_VER}-${PCRE2_SHA256}-api${API_LEVEL}"
  if is_built pcre2 "${key}" && [[ -f "${DEPS_PREFIX}/lib/libpcre2-8.a" ]]; then
    echo "SKIP: pcre2 ${PCRE2_VER} (up to date)"
    return 0
  fi
  echo "=== Building pcre2 ${PCRE2_VER} ==="
  extract_tarball "pcre2-${PCRE2_VER}.tar.gz" "pcre2-${PCRE2_VER}"
  (
    builtin cd "${SRC_DIR}/pcre2-${PCRE2_VER}"
    CC="${CC}" \
    CXX="${CXX}" \
    AR="${AR}" \
    RANLIB="${RANLIB}" \
    STRIP="${STRIP}" \
    CFLAGS="${COMMON_CFLAGS}" \
    LDFLAGS="${COMMON_LDFLAGS}" \
    ./configure \
      --host="${ANDROID_TRIPLE}" \
      --prefix="${DEPS_PREFIX}" \
      --enable-static \
      --disable-shared \
      --enable-pcre2-8 \
      --disable-pcre2-16 \
      --disable-pcre2-32 \
      --disable-pcre2grep-libz \
      --disable-pcre2grep-libbz2 \
      --disable-pcre2test-libreadline \
      --disable-jit
    make -j"${NPROC}"
    make install
  )
  mark_built pcre2 "${key}"
}

build_intl_stub() {
  # Android bionic API 28 does not ship libintl.h or libintl; GLib 2.80.x still
  # probes dependency('intl') and falls back to proxy-libintl even with -Dnls=disabled.
  local key="intl-stub-2-api${API_LEVEL}"
  if is_built intl-stub "${key}" && [[ -f "${DEPS_PREFIX}/lib/libintl.a" ]]; then
    echo "SKIP: libintl stub (up to date)"
    return 0
  fi
  echo "=== Building minimal proxy-libintl stub ==="
  local stub_dir="${SRC_DIR}/intl-stub"
  rm -rf "${stub_dir}"
  mkdir -p "${stub_dir}"

  cat > "${stub_dir}/libintl.h" <<'EOF'
#ifndef LIEPOD_PROXY_LIBINTL_H
#define LIEPOD_PROXY_LIBINTL_H

#if defined(__GNUC__) || defined(__clang__)
#define LIEPOD_FORMAT_ARG(idx) __attribute__((__format_arg__(idx)))
#else
#define LIEPOD_FORMAT_ARG(idx)
#endif

#ifdef __cplusplus
extern "C" {
#endif

char *gettext(const char *msgid) LIEPOD_FORMAT_ARG(1);
char *dgettext(const char *domainname, const char *msgid) LIEPOD_FORMAT_ARG(2);
char *dcgettext(const char *domainname, const char *msgid, int category) LIEPOD_FORMAT_ARG(2);
char *ngettext(const char *msgid1, const char *msgid2, unsigned long int n) LIEPOD_FORMAT_ARG(1) LIEPOD_FORMAT_ARG(2);
char *dngettext(const char *domainname, const char *msgid1, const char *msgid2, unsigned long int n) LIEPOD_FORMAT_ARG(2) LIEPOD_FORMAT_ARG(3);
char *dcngettext(const char *domainname, const char *msgid1, const char *msgid2, unsigned long int n, int category) LIEPOD_FORMAT_ARG(2) LIEPOD_FORMAT_ARG(3);
char *textdomain(const char *domainname);
char *bindtextdomain(const char *domainname, const char *dirname);
char *bind_textdomain_codeset(const char *domainname, const char *codeset);

#ifdef __cplusplus
}
#endif

#endif /* LIEPOD_PROXY_LIBINTL_H */
EOF

  cat > "${stub_dir}/libintl.c" <<'EOF'
#include "libintl.h"

char *gettext(const char *msgid) {
  return (char *)msgid;
}

char *dgettext(const char *domainname, const char *msgid) {
  (void)domainname;
  return (char *)msgid;
}

char *dcgettext(const char *domainname, const char *msgid, int category) {
  (void)domainname;
  (void)category;
  return (char *)msgid;
}

char *ngettext(const char *msgid1, const char *msgid2, unsigned long int n) {
  return (char *)(n == 1 ? msgid1 : msgid2);
}

char *dngettext(const char *domainname, const char *msgid1, const char *msgid2, unsigned long int n) {
  (void)domainname;
  return (char *)(n == 1 ? msgid1 : msgid2);
}

char *dcngettext(const char *domainname, const char *msgid1, const char *msgid2, unsigned long int n, int category) {
  (void)domainname;
  (void)category;
  return (char *)(n == 1 ? msgid1 : msgid2);
}

char *textdomain(const char *domainname) {
  return (char *)(domainname ? domainname : "messages");
}

char *bindtextdomain(const char *domainname, const char *dirname) {
  (void)domainname;
  return (char *)(dirname ? dirname : "/");
}

char *bind_textdomain_codeset(const char *domainname, const char *codeset) {
  (void)domainname;
  return (char *)(codeset ? codeset : "UTF-8");
}
EOF

  "${CC}" ${COMMON_CFLAGS} -c "${stub_dir}/libintl.c" -o "${stub_dir}/libintl.o"
  "${AR}" rcs "${DEPS_PREFIX}/lib/libintl.a" "${stub_dir}/libintl.o"
  cp "${stub_dir}/libintl.h" "${DEPS_PREFIX}/include/libintl.h"

  cat > "${DEPS_PKG_CONFIG_LIBDIR}/intl.pc" <<EOF
prefix=${DEPS_PREFIX}
exec_prefix=\${prefix}
libdir=\${exec_prefix}/lib
includedir=\${prefix}/include

Name: intl
Description: Minimal no-op proxy-libintl stub for Android bionic
Version: 0.4
Libs: -L\${libdir} -lintl
Cflags: -I\${includedir}
EOF
  mark_built intl-stub "${key}"
}

build_glib() {
  local key="glib-${GLIB_VER}-${GLIB_SHA256}-api${API_LEVEL}"
  if is_built glib "${key}" && [[ -f "${DEPS_PREFIX}/lib/libglib-2.0.a" && -f "${DEPS_PREFIX}/lib/libgio-2.0.a" ]]; then
    echo "SKIP: glib ${GLIB_VER} (up to date)"
    return 0
  fi
  echo "=== Building glib ${GLIB_VER} ==="
  extract_tarball "glib-${GLIB_VER}.tar.xz" "glib-${GLIB_VER}"
  local bdir="${SRC_DIR}/glib-${GLIB_VER}-build"
  rm -rf "${bdir}"
  PKG_CONFIG_PATH="" \
  PKG_CONFIG_LIBDIR="${DEPS_PKG_CONFIG_LIBDIR}" \
  meson setup "${bdir}" "${SRC_DIR}/glib-${GLIB_VER}" \
    --cross-file="${MESON_CROSS_FILE}" \
    --prefix="${DEPS_PREFIX}" \
    --libdir=lib \
    --default-library=static \
    --buildtype=release \
    --wrap-mode=nodownload \
    -Dtests=false \
    -Dinstalled_tests=false \
    -Dselinux=disabled \
    -Dlibmount=disabled \
    -Dxattr=false \
    -Dnls=disabled \
    -Dintrospection=disabled \
    -Dman-pages=disabled \
    -Ddocumentation=false \
    -Dlibelf=disabled \
    -Dsysprof=disabled \
    -Dglib_debug=disabled \
    -Dglib_assert=false \
    -Dglib_checks=false
  PKG_CONFIG_PATH="" \
  PKG_CONFIG_LIBDIR="${DEPS_PKG_CONFIG_LIBDIR}" \
  ninja -C "${bdir}" -j"${NPROC}"
  PKG_CONFIG_PATH="" \
  PKG_CONFIG_LIBDIR="${DEPS_PKG_CONFIG_LIBDIR}" \
  ninja -C "${bdir}" install
  mark_built glib "${key}"
}

build_pixman() {
  local key="pixman-${PIXMAN_VER}-${PIXMAN_SHA256}-api${API_LEVEL}"
  if is_built pixman "${key}" && [[ -f "${DEPS_PREFIX}/lib/libpixman-1.a" ]]; then
    echo "SKIP: pixman ${PIXMAN_VER} (up to date)"
    return 0
  fi
  echo "=== Building pixman ${PIXMAN_VER} ==="
  extract_tarball "pixman-${PIXMAN_VER}.tar.gz" "pixman-${PIXMAN_VER}"
  local bdir="${SRC_DIR}/pixman-${PIXMAN_VER}-build"
  rm -rf "${bdir}"
  PKG_CONFIG_PATH="" \
  PKG_CONFIG_LIBDIR="${DEPS_PKG_CONFIG_LIBDIR}" \
  meson setup "${bdir}" "${SRC_DIR}/pixman-${PIXMAN_VER}" \
    --cross-file="${MESON_CROSS_FILE}" \
    --prefix="${DEPS_PREFIX}" \
    --libdir=lib \
    --default-library=static \
    --buildtype=release \
    --wrap-mode=nodownload \
    -Dtests=disabled \
    -Ddemos=disabled \
    -Darm-simd=disabled \
    -Da64-neon=disabled \
    -Dneon=disabled \
    -Dlibpng=disabled \
    -Dgtk=disabled \
    -Dopenmp=disabled
  PKG_CONFIG_PATH="" \
  PKG_CONFIG_LIBDIR="${DEPS_PKG_CONFIG_LIBDIR}" \
  ninja -C "${bdir}" -j"${NPROC}"
  PKG_CONFIG_PATH="" \
  PKG_CONFIG_LIBDIR="${DEPS_PKG_CONFIG_LIBDIR}" \
  ninja -C "${bdir}" install
  mark_built pixman "${key}"
}

build_openssl() {
  local key="openssl-${OPENSSL_VER}-${OPENSSL_SHA256}-api${API_LEVEL}"
  if is_built openssl "${key}" && [[ -f "${DEPS_PREFIX}/lib/libcrypto.a" ]]; then
    echo "SKIP: openssl ${OPENSSL_VER} (up to date)"
    return 0
  fi
  echo "=== Building OpenSSL ${OPENSSL_VER} ==="
  extract_tarball "openssl-${OPENSSL_VER}.tar.gz" "openssl-${OPENSSL_VER}"
  (
    builtin cd "${SRC_DIR}/openssl-${OPENSSL_VER}"
    export ANDROID_NDK_ROOT="${ANDROID_NDK_HOME}"
    export PATH="${TOOLCHAIN_BIN}:${PATH}"
    ./Configure android-arm64 \
      -D__ANDROID_API__="${API_LEVEL}" \
      ${COMMON_CFLAGS} \
      ${COMMON_LDFLAGS} \
      no-shared \
      no-tests \
      no-ui-console \
      no-docs \
      no-dso \
      --prefix="${DEPS_PREFIX}" \
      --openssldir="${DEPS_PREFIX}/ssl" \
      --libdir=lib
    make -j"${NPROC}" build_libs
    make install_dev
  )
  mark_built openssl "${key}"
}

fetch_and_verify "zlib-${ZLIB_VER}.tar.gz" "${ZLIB_URL}" "${ZLIB_SHA256}"
fetch_and_verify "libffi-${LIBFFI_VER}.tar.gz" "${LIBFFI_URL}" "${LIBFFI_SHA256}"
fetch_and_verify "pcre2-${PCRE2_VER}.tar.gz" "${PCRE2_URL}" "${PCRE2_SHA256}"
fetch_and_verify "glib-${GLIB_VER}.tar.xz" "${GLIB_URL}" "${GLIB_SHA256}"
fetch_and_verify "pixman-${PIXMAN_VER}.tar.gz" "${PIXMAN_URL}" "${PIXMAN_SHA256}"
fetch_and_verify "openssl-${OPENSSL_VER}.tar.gz" "${OPENSSL_URL}" "${OPENSSL_SHA256}"

write_meson_cross_file

build_zlib
build_libffi
build_pcre2
build_intl_stub
build_glib
build_pixman
build_openssl

echo "DONE: arm64-v8a static dependencies installed in ${DEPS_PREFIX}"
