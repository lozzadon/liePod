#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/../.." && pwd)"

if [[ -f "${SCRIPT_DIR}/env.sh" ]]; then
  # shellcheck source=env.sh
  source "${SCRIPT_DIR}/env.sh"
fi

ANDROID_NDK_HOME="${ANDROID_NDK_HOME:-/opt/android-sdk/ndk/27.2.12479018}"
TOOLCHAIN_BIN="${TOOLCHAIN_BIN:-${ANDROID_NDK_HOME}/toolchains/llvm/prebuilt/linux-x86_64/bin}"
READELF="${READELF:-${TOOLCHAIN_BIN}/llvm-readelf}"
NM="${NM:-${TOOLCHAIN_BIN}/llvm-nm}"
OUT_DIR="${OUT_DIR:-${REPO_ROOT}/native/build/out/arm64-v8a}"
SO_PATH="${1:-${OUT_DIR}/libqemu-ipod.so}"

failures=0
fail() {
  echo "FAIL: $*" >&2
  failures=$((failures + 1))
}

if [[ ! -f "${SO_PATH}" ]]; then
  echo "FAIL: Missing shared library: ${SO_PATH}" >&2
  exit 1
fi

if [[ ! -s "${SO_PATH}" ]]; then
  echo "FAIL: Empty shared library: ${SO_PATH}" >&2
  exit 1
fi

for tool in "${READELF}" "${NM}"; do
  if [[ ! -x "${tool}" ]]; then
    echo "FAIL: Tool not found or not executable: ${tool}" >&2
    exit 1
  fi
done

echo "Checking ${SO_PATH} ($(stat -c%s "${SO_PATH}") bytes)..."

# 1. ELF header: ELF64, DYN, AArch64
elf_header="$("${READELF}" -h "${SO_PATH}")"
elf_class="$(printf '%s\n' "${elf_header}" | awk '/^[[:space:]]*Class:/{print $2}')"
elf_type="$(printf '%s\n' "${elf_header}" | awk '/^[[:space:]]*Type:/{print $2}')"
elf_machine="$(printf '%s\n' "${elf_header}" | awk '/^[[:space:]]*Machine:/{print $2}')"

if [[ "${elf_class}" != "ELF64" ]]; then
  fail "Expected ELF64, got '${elf_class}'"
fi
if [[ "${elf_type}" != "DYN" ]]; then
  fail "Expected ELF type DYN (shared object), got '${elf_type}'"
fi
if [[ "${elf_machine}" != "AArch64" ]]; then
  fail "Expected Machine AArch64, got '${elf_machine}'"
fi
if [[ "${elf_class}" == "ELF64" && "${elf_type}" == "DYN" && "${elf_machine}" == "AArch64" ]]; then
  echo "OK: ELF header (${elf_class}, ${elf_type}, ${elf_machine})"
fi

# 2. Program headers: LOAD segment Align >= 0x4000 (16KB page compatibility)
ph_out="$("${READELF}" -lW "${SO_PATH}")"
load_count=0
while read -r align_hex; do
  [[ -z "${align_hex}" ]] && continue
  load_count=$((load_count + 1))
  align_dec=$((align_hex))
  if (( align_dec < 0x4000 )); then
    fail "LOAD segment #${load_count} has Align ${align_hex} (< 0x4000)"
  fi
done < <(printf '%s\n' "${ph_out}" | awk '$1 == "LOAD" {print $NF}')

if (( load_count == 0 )); then
  fail "No LOAD segments found in ${SO_PATH}"
else
  echo "OK: ${load_count} LOAD segment(s) checked for Align >= 0x4000"
fi

# 3. Dynamic section: SONAME and DT_NEEDED allowlist
dyn_out="$("${READELF}" -d "${SO_PATH}")"
soname="$(printf '%s\n' "${dyn_out}" | sed -n 's/.*(SONAME).*\[//p' | sed 's/\].*//')"
if [[ "${soname}" != "libqemu-ipod.so" ]]; then
  fail "Expected SONAME 'libqemu-ipod.so', got '${soname}'"
else
  echo "OK: SONAME is ${soname}"
fi

ALLOWED_NEEDED_RE='^(libc\.so|libm\.so|libdl\.so|liblog\.so)$'
FORBIDDEN_NEEDED_RE='(libpulse|libSDL2|libglib-2\.0\.so|libcrypto\.so|libz\.so|libpixman|libffi|libpcre2|libssl\.so|libc\.so\.6)'

needed_libs=()
while read -r lib; do
  [[ -z "${lib}" ]] && continue
  needed_libs+=("${lib}")
  if [[ "${lib}" =~ ${FORBIDDEN_NEEDED_RE} ]] || ! [[ "${lib}" =~ ${ALLOWED_NEEDED_RE} ]]; then
    fail "Unexpected DT_NEEDED entry: ${lib} (allowed: libc.so, libm.so, libdl.so, liblog.so)"
  fi
done < <(printf '%s\n' "${dyn_out}" | sed -n 's/.*(NEEDED).*\[//p' | sed 's/\].*//')

if (( ${#needed_libs[@]} == 0 )); then
  fail "No DT_NEEDED entries found in ${SO_PATH}"
else
  echo "OK: DT_NEEDED entries: ${needed_libs[*]}"
fi

# 4. Exported dynamic symbols
sym_out="$("${NM}" -D --defined-only "${SO_PATH}" | awk '{print $3}')"

REQUIRED_SYMS=(
  # Lifecycle / control
  "qemu_init"
  "qemu_main_loop"
  "qemu_cleanup"
  "vm_stop"
  "vm_start"
  # Block overlay / runtime block reader
  "bdrv_img_create"
  "bdrv_open"
  "bdrv_pread"
  "bdrv_pwrite"
  "bdrv_flush_all"
  "bdrv_unref"
  "blk_by_name"
  # Display / console
  "graphic_console_init"
  "register_displaychangelistener"
  "unregister_displaychangelistener"
  # iPod Classic patches
  "ipod_classic_wheel_inject_scroll"
  "ipod_classic_wheel_inject_button"
  "ipod_classic_pmu_set_hold"
  "ipod_classic_i2s_set_pcm_sink"
  "ipod_classic_hle_audio_set_decoder_cbs"
  "ipod_classic_hle_audio_set_cache_dir"
  "ipod_classic_hle_audio_set_blk_reader"
)

missing_syms=()
for sym in "${REQUIRED_SYMS[@]}"; do
  if ! grep -Fxq "${sym}" <<< "${sym_out}"; then
    fail "Missing exported symbol: ${sym}"
    missing_syms+=("${sym}")
  fi
done

if (( ${#missing_syms[@]} == 0 )); then
  echo "OK: All ${#REQUIRED_SYMS[@]} required dynamic symbols exported"
fi

if grep -Fxq "main" <<< "${sym_out}"; then
  fail "Unexpected exported symbol 'main' (system/main.c must be omitted)"
else
  echo "OK: 'main' is not exported"
fi

if (( failures != 0 )); then
  echo "FAILED: ${failures} verification error(s)" >&2
  exit 1
fi

echo "PASS: ${SO_PATH} verified for Android arm64-v8a"
