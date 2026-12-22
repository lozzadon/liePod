#ifndef LIEPOD_QEMU_BACKEND_INTERNAL_H
#define LIEPOD_QEMU_BACKEND_INTERNAL_H

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

#include "ipod_core.h"

#ifdef __cplusplus
extern "C" {
#endif

/* ============================================================================
 * Verified QEMU 8.2.0 / libqemu-ipod.so ABI declarations
 *
 * Verified against:
 *   - native/build/qemu-src/include/ui/console.h
 *   - native/build/qemu-src/include/ui/surface.h
 *   - native/build/qemu-src/include/hw/arm/ipod_classic/ipod_classic_wheel.h
 *   - native/build/qemu-arm64-build/qapi/qapi-types-run-state.h
 *   - native/build/qemu-arm64-build/config-host.h (#undef CONFIG_OPENGL)
 *   - llvm-dwarfdump on native/build/qemu-arm64-build/libqemu-ipod.so
 * ============================================================================ */

typedef struct QemuConsole QemuConsole;
typedef struct DisplayState DisplayState;
typedef struct DisplayChangeListener DisplayChangeListener;
typedef struct QEMUCursor QEMUCursor;
typedef struct QemuDmaBuf QemuDmaBuf;
typedef struct AioContext AioContext;
typedef struct BlockBackend BlockBackend;
typedef struct BlockDriverState BlockDriverState;
typedef struct BdrvChild BdrvChild;
typedef uint32_t pixman_format_code_t;
typedef void QEMUBHFunc(void *opaque);

/* From pixman.h: PIXMAN_FORMAT(16, PIXMAN_TYPE_ARGB, 0, 5, 6, 5) */
#define LIEPOD_PIXMAN_r5g6b5 0x10020565u

/* From include/ui/surface.h (#undef CONFIG_OPENGL, non-WIN32) */
typedef struct DisplaySurface {
    void *image; /* pixman_image_t * */
    uint8_t flags;
} DisplaySurface;

/* From include/ui/console.h */
typedef struct DisplayChangeListenerOps {
    const char *dpy_name;

    void (*dpy_refresh)(DisplayChangeListener *dcl);

    void (*dpy_gfx_update)(DisplayChangeListener *dcl,
                           int x, int y, int w, int h);
    void (*dpy_gfx_switch)(DisplayChangeListener *dcl,
                           DisplaySurface *new_surface);
    bool (*dpy_gfx_check_format)(DisplayChangeListener *dcl,
                                 pixman_format_code_t format);

    void (*dpy_text_cursor)(DisplayChangeListener *dcl, int x, int y);
    void (*dpy_text_resize)(DisplayChangeListener *dcl, int w, int h);
    void (*dpy_text_update)(DisplayChangeListener *dcl,
                            int x, int y, int w, int h);

    void (*dpy_mouse_set)(DisplayChangeListener *dcl, int x, int y, int on);
    void (*dpy_cursor_define)(DisplayChangeListener *dcl, QEMUCursor *cursor);

    void (*dpy_gl_scanout_disable)(DisplayChangeListener *dcl);
    void (*dpy_gl_scanout_texture)(DisplayChangeListener *dcl,
                                   uint32_t backing_id,
                                   bool backing_y_0_top,
                                   uint32_t backing_width,
                                   uint32_t backing_height,
                                   uint32_t x, uint32_t y,
                                   uint32_t w, uint32_t h,
                                   void *d3d_tex2d);
    bool (*dpy_has_dmabuf)(DisplayChangeListener *dcl);
    void (*dpy_gl_scanout_dmabuf)(DisplayChangeListener *dcl,
                                  QemuDmaBuf *dmabuf);
    void (*dpy_gl_cursor_dmabuf)(DisplayChangeListener *dcl,
                                 QemuDmaBuf *dmabuf, bool have_hot,
                                 uint32_t hot_x, uint32_t hot_y);
    void (*dpy_gl_cursor_position)(DisplayChangeListener *dcl,
                                   uint32_t pos_x, uint32_t pos_y);
    void (*dpy_gl_release_dmabuf)(DisplayChangeListener *dcl,
                                  QemuDmaBuf *dmabuf);
    void (*dpy_gl_update)(DisplayChangeListener *dcl,
                          uint32_t x, uint32_t y, uint32_t w, uint32_t h);
} DisplayChangeListenerOps;

struct DisplayChangeListener {
    uint64_t update_interval;
    const DisplayChangeListenerOps *ops;
    DisplayState *ds;
    QemuConsole *con;
    struct {
        DisplayChangeListener *le_next;
        DisplayChangeListener **le_prev;
    } next;
};

_Static_assert(sizeof(DisplaySurface) == 0x10, "DisplaySurface ABI mismatch");
_Static_assert(sizeof(DisplayChangeListenerOps) == 0x90, "DisplayChangeListenerOps ABI mismatch");
_Static_assert(sizeof(DisplayChangeListener) == 0x30, "DisplayChangeListener ABI mismatch");

/* From qemu-arm64-build/qapi/qapi-types-run-state.h */
typedef enum RunState {
    RUN_STATE_DEBUG = 0,
    RUN_STATE_INMIGRATE = 1,
    RUN_STATE_INTERNAL_ERROR = 2,
    RUN_STATE_IO_ERROR = 3,
    RUN_STATE_PAUSED = 4,
    RUN_STATE_POSTMIGRATE = 5,
    RUN_STATE_PRELAUNCH = 6,
    RUN_STATE_FINISH_MIGRATE = 7,
    RUN_STATE_RESTORE_VM = 8,
    RUN_STATE_RUNNING = 9,
    RUN_STATE_SAVE_VM = 10,
    RUN_STATE_SHUTDOWN = 11,
    RUN_STATE_SUSPENDED = 12,
    RUN_STATE_WATCHDOG = 13,
    RUN_STATE_GUEST_PANICKED = 14,
    RUN_STATE_COLO = 15,
    RUN_STATE__MAX = 16,
} RunState;

typedef enum ShutdownCause {
    SHUTDOWN_CAUSE_NONE = 0,
    SHUTDOWN_CAUSE_HOST_ERROR = 1,
    SHUTDOWN_CAUSE_HOST_QMP_QUIT = 2,
    SHUTDOWN_CAUSE_HOST_QMP_SYSTEM_RESET = 3,
    SHUTDOWN_CAUSE_HOST_SIGNAL = 4,
    SHUTDOWN_CAUSE_HOST_UI = 5,
    SHUTDOWN_CAUSE_GUEST_SHUTDOWN = 6,
    SHUTDOWN_CAUSE_GUEST_RESET = 7,
    SHUTDOWN_CAUSE_GUEST_PANIC = 8,
    SHUTDOWN_CAUSE_SUBSYSTEM_RESET = 9,
    SHUTDOWN_CAUSE_SNAPSHOT_LOAD = 10,
    SHUTDOWN_CAUSE__MAX = 11,
} ShutdownCause;

/* From include/hw/arm/ipod_classic/ipod_classic_wheel.h */
#define LIEPOD_WHEEL_BTN_SELECT 0x01u
#define LIEPOD_WHEEL_BTN_RIGHT  0x02u
#define LIEPOD_WHEEL_BTN_LEFT   0x04u
#define LIEPOD_WHEEL_BTN_PLAY   0x08u
#define LIEPOD_WHEEL_BTN_MENU   0x10u

/* From include/hw/arm/ipod_classic/ipod_classic_lcd.h */
#define IPOD_PANEL_WIDTH  320
#define IPOD_PANEL_HEIGHT 240

/* Exact IDE drive name generated by blockdev.c for IF_IDE, bus=0, unit=0 */
#define IPOD_IDE_DRIVE_NAME "ide0-hd0"

/* QEMU lifecycle & runstate */
void qemu_init(int argc, char **argv);
int qemu_main_loop(void);
void qemu_cleanup(int status);
void vm_start(void);
int vm_stop(RunState state);
bool runstate_is_running(void);
void qemu_system_shutdown_request(ShutdownCause reason);

/* Main loop & BH scheduling */
AioContext *qemu_get_aio_context(void);
void aio_bh_schedule_oneshot_full(AioContext *ctx, QEMUBHFunc *cb,
                                  void *opaque, const char *name);

/* Display & pixman */
QemuConsole *qemu_console_lookup_by_index(unsigned int index);
DisplaySurface *qemu_console_surface(QemuConsole *con);
void register_displaychangelistener(DisplayChangeListener *dcl);
void unregister_displaychangelistener(DisplayChangeListener *dcl);
void graphic_hw_update(QemuConsole *con);

void *pixman_image_get_data(void *image);
int pixman_image_get_width(void *image);
int pixman_image_get_height(void *image);
int pixman_image_get_stride(void *image);
pixman_format_code_t pixman_image_get_format(void *image);

/* Block layer */
int bdrv_flush_all(void);
int blk_pread(BlockBackend *blk, int64_t offset, int64_t bytes,
              void *buf, int flags);
BlockBackend *blk_by_name(const char *name);
BlockDriverState *blk_bs(BlockBackend *blk);

/* iPod Classic patched hooks (Task 3) */
void ipod_classic_wheel_inject_scroll(int delta_ticks);
void ipod_classic_wheel_inject_button(uint32_t btn_mask, bool pressed);
void ipod_classic_pmu_set_hold(bool locked);
void ipod_classic_i2s_set_pcm_sink(void (*cb)(const int16_t *pcm,
                                              size_t frames,
                                              uint32_t rate,
                                              void *opaque),
                                   void *opaque);

typedef bool (*ipod_hle_probe_cb)(const char *path, const char *key,
                                  char *out, size_t n, void *opaque);
typedef uint8_t *(*ipod_hle_decode_cb)(const char *path, size_t *out_bytes,
                                       void *opaque);
typedef void (*ipod_hle_free_cb)(uint8_t *ptr, void *opaque);

void ipod_classic_hle_audio_set_decoder_cbs(ipod_hle_probe_cb probe,
                                            ipod_hle_decode_cb decode,
                                            ipod_hle_free_cb free_cb,
                                            void *opaque);
void ipod_classic_hle_audio_set_cache_dir(const char *dir);
void ipod_classic_hle_audio_set_blk_reader(
    int (*read_cb)(uint64_t off, uint32_t len, void *buf, void *opaque),
    void *opaque);

/* ============================================================================
 * Internal backend module interfaces
 * ============================================================================ */

/* qemu_backend.c helpers */
bool qemu_backend_is_running(void);
int qemu_backend_post_bh(QEMUBHFunc *cb, void *opaque, const char *name);
int qemu_backend_run_on_main_loop_sync(void (*fn)(void *ctx), void *ctx);

/* qemu_display.c */
void qemu_display_set_window(void *native_window);
void qemu_display_attach(void);
void qemu_display_detach(void);
void qemu_display_destroy(void);

/* qemu_audio_aaudio.c */
int qemu_audio_init(void);
void qemu_audio_pcm_sink(const int16_t *pcm, size_t frames,
                         uint32_t rate, void *opaque);
void qemu_audio_pause(void);
void qemu_audio_resume(void);
void qemu_audio_destroy(void);

/* qemu_log.c */
int qemu_log_start(void);
void qemu_log_stop(void);
void qemu_log_set_cb(ipod_log_cb_t cb, void *user);
void qemu_log_msg(int level, const char *msg);
size_t qemu_log_drain(char *out, size_t max_bytes);

/* qemu_hle_audio_bridge.c */
void qemu_hle_audio_bridge_set_cbs(const ipod_audio_decoder_cbs_t *cbs);
void qemu_hle_audio_bridge_register(void);
void qemu_hle_audio_bridge_unregister(void);

/* qemu_overlay.c */
void qemu_overlay_register_blk_reader(const char *base_disk_path);
void qemu_overlay_unregister_blk_reader(void);
void qemu_overlay_set_vm_active(bool active);
int qemu_overlay_reset(const char *base_path,
                       const char *overlay_path,
                       bool sha1_off,
                       char *report_buf,
                       size_t report_buf_size);

#ifdef __cplusplus
}
#endif

#endif /* LIEPOD_QEMU_BACKEND_INTERNAL_H */
