#ifndef LIEPOD_IPOD_CORE_H
#define LIEPOD_IPOD_CORE_H

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

typedef enum {
    IPOD_BTN_MENU = 0,
    IPOD_BTN_PLAY_PAUSE = 1,
    IPOD_BTN_PREV = 2,
    IPOD_BTN_NEXT = 3,
    IPOD_BTN_SELECT = 4,
} ipod_button_t;

typedef enum {
    IPOD_PMU_ADAPTER = 0,
    IPOD_PMU_USB = 1,
    IPOD_PMU_BATTERY = 2,
} ipod_pmu_charger_t;

typedef enum {
    IPOD_TRACE_DISP = 1u << 0,     /* DISPTRACE */
    IPOD_TRACE_WHEEL = 1u << 1,    /* WHEELTRACE */
    IPOD_TRACE_SM1 = 1u << 2,      /* SM1TRACE */
    IPOD_TRACE_PMU = 1u << 3,      /* PMUTRACE */
    IPOD_TRACE_ATA = 1u << 4,      /* ATATRACE */
    IPOD_TRACE_LCD = 1u << 5,      /* LCDTRACE */
    IPOD_TRACE_I2SCOUNT = 1u << 6, /* I2SCOUNT */
    IPOD_TRACE_DMA = 1u << 7,      /* DMATRACE */
} ipod_trace_flag_t;

typedef struct {
    uint32_t slot_desc;
    uint32_t slot_array;
    uint32_t slot_pcm;
} ipod_sm1_profile_t;

/* Core-agnostic C11 ABI for liePod emulation backends.
 *
 * Return-code convention: int-returning functions return 0 on success and a
 * negative errno value (e.g., -EINVAL, -EBUSY, -EIO) on failure.
 *
 * Lifecycle order:
 *   1. Register callbacks (ipod_core_set_audio_decoder, ipod_core_set_log_cb)
 *      before ipod_core_start() (recommended before ipod_core_create()).
 *   2. ipod_core_create() -> ipod_core_start() ->
 *      (ipod_core_pause() <-> ipod_core_resume())* ->
 *      ipod_core_stop() -> ipod_core_destroy().
 *   3. ipod_core_reset_overlay() must only be called while stopped (or before
 *      ipod_core_start()).
 */

typedef struct {
    /* Non-owning NUL-terminated strings; backends copy needed values during
     * ipod_core_create(), and callers should keep them valid at least until
     * ipod_core_create() returns (or until stop/destroy if uncopied). */
    const char *machine_id;
    const char *kernel_path;
    const char *base_disk_path;
    const char *disk_overlay_path;
    const char *cache_dir;
    uint32_t iram_spill;
    bool sha1_off;
    bool sm1_irq;
    bool sm1_slots;
    bool sm1_decode;
    bool sm1_feed_off;
    bool disp_alpha;
    bool hle_audio_datapath;
    bool hle_audio_sustain;
    int sm1_nslots;
    ipod_pmu_charger_t pmu_charger;
    ipod_sm1_profile_t sm1;
    uint32_t trace_mask;
} ipod_core_config_t;

typedef struct {
    /* Writes a NUL-terminated UTF-8 metadata value into out (at most n bytes
     * including the trailing '\0'). Returns true if found and written. */
    bool (*probe_tag)(const char *path, const char *key, char *out, size_t n, void *user);

    /* Decodes path to 44100 Hz, 16-bit signed little-endian stereo PCM
     * (matching ipod_classic_i2s.c). On success, sets *out_bytes to the buffer
     * length in bytes and returns a buffer freed later via free_pcm(ptr, user);
     * returns NULL on failure. */
    uint8_t *(*decode_pcm)(const char *path, size_t *out_bytes, void *user);

    /* Releases a buffer previously returned by decode_pcm. */
    void (*free_pcm)(uint8_t *ptr, void *user);

    /* Opaque caller context; must stay valid until callbacks are cleared or
     * ipod_core_stop()/ipod_core_destroy() completes. */
    void *user;
} ipod_audio_decoder_cbs_t;

/* Log sink callback. level follows Android log priority semantics
 * (2=verbose, 3=debug, 4=info, 5=warn, 6=error, 7=fatal). msg is a borrowed
 * NUL-terminated line valid only for the duration of the call. May be invoked
 * from a background thread, so implementations must be thread-safe. */
typedef void (*ipod_log_cb_t)(int level, const char *msg, void *user);

/* Copies the callback struct by value (NULL clears callbacks). Must be called
 * before ipod_core_start(); targets and cbs->user must remain valid until
 * cleared or ipod_core_stop()/ipod_core_destroy() returns. */
void ipod_core_set_audio_decoder(const ipod_audio_decoder_cbs_t *cbs);

/* Sets or clears (cb == NULL) the log callback. user must stay valid until
 * cleared or ipod_core_destroy() returns. */
void ipod_core_set_log_cb(ipod_log_cb_t cb, void *user);

/* Attaches or detaches (native_window == NULL) the platform render surface
 * (e.g., ANativeWindow * on Android). Thread-safe with respect to the emulator
 * render loop; callers should detach with NULL before destroying the window. */
void ipod_core_set_surface(void *native_window);

/* Configures the core with cfg. Returns 0 on success or negative errno. */
int ipod_core_create(const ipod_core_config_t *cfg);

/* Starts emulation on a background thread. Returns 0 or negative errno. */
int ipod_core_start(void);

/* Pauses emulation and audio output, flushing storage. Returns 0 or negative errno. */
int ipod_core_pause(void);

/* Resumes paused emulation and audio output. Returns 0 or negative errno. */
int ipod_core_resume(void);

/* Requests clean shutdown and joins the emulation thread. Returns 0 or negative errno. */
int ipod_core_stop(void);

/* Releases all core resources. Safe after ipod_core_stop() or on an uncreated core. */
void ipod_core_destroy(void);

/* Sends click-wheel scroll ticks: positive (+) = clockwise, negative (-) =
 * anticlockwise, 0 = no-op. Safe to call from the UI thread while running;
 * ignored when stopped. */
void ipod_core_wheel_scroll(int delta_ticks);

/* Sends a button press (pressed == true) or release (pressed == false).
 * Safe to call from the UI thread while running; ignored when stopped. */
void ipod_core_button(ipod_button_t btn, bool pressed);

/* Sets the Hold switch state (true = locked). Safe from the UI thread while running. */
void ipod_core_set_hold(bool locked);

/* Recreates overlay_path backed by read-only base_path and optionally applies
 * FAT32/"FAT" + hash58 patching when sha1_off is true. Call only while stopped
 * (or before ipod_core_start()). report_buf may be NULL (or report_buf_size == 0)
 * to omit the report; otherwise receives a NUL-terminated JSON/text summary
 * truncated to fit report_buf_size. Returns 0 on success or negative errno. */
int ipod_core_reset_overlay(const char *base_path,
                            const char *overlay_path,
                            bool sha1_off,
                            char *report_buf,
                            size_t report_buf_size);

#ifdef __cplusplus
}
#endif

#endif /* LIEPOD_IPOD_CORE_H */
