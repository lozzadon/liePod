#include "qemu_backend_internal.h"

#include <android/native_window.h>
#include <pthread.h>
#include <stdio.h>
#include <string.h>

static pthread_mutex_t g_display_lock = PTHREAD_MUTEX_INITIALIZER;
static ANativeWindow *g_window = NULL;
static uint16_t g_shadow_fb[IPOD_PANEL_WIDTH * IPOD_PANEL_HEIGHT];
static bool g_has_frame = false;
static bool g_logged_unexpected_fmt = false;
static bool g_logged_unexpected_win_fmt = false;

static DisplayChangeListener g_dcl;
static DisplaySurface *g_cur_surface = NULL;
static bool g_dcl_registered = false;

static void blit_shadow_locked(void) {
    if (!g_window || !g_has_frame) {
        return;
    }

    ANativeWindow_Buffer out;
    memset(&out, 0, sizeof(out));
    if (ANativeWindow_lock(g_window, &out, NULL) != 0) {
        return;
    }

    if (out.bits && out.width > 0 && out.height > 0 && out.stride > 0) {
        int copy_w = (out.width < IPOD_PANEL_WIDTH) ? out.width : IPOD_PANEL_WIDTH;
        int copy_h = (out.height < IPOD_PANEL_HEIGHT) ? out.height : IPOD_PANEL_HEIGHT;
        if (copy_w > out.stride) {
            copy_w = out.stride;
        }

        if (out.format == WINDOW_FORMAT_RGB_565) {
            size_t row_bytes = (size_t)copy_w * sizeof(uint16_t);
            size_t dst_stride_bytes = (size_t)out.stride * sizeof(uint16_t);
            uint8_t *dst = (uint8_t *)out.bits;
            const uint8_t *src = (const uint8_t *)g_shadow_fb;

            for (int y = 0; y < copy_h; y++) {
                memcpy(dst + (size_t)y * dst_stride_bytes,
                       src + (size_t)y * IPOD_PANEL_WIDTH * sizeof(uint16_t),
                       row_bytes);
            }
        } else {
            if (!g_logged_unexpected_win_fmt) {
                char msg[128];
                g_logged_unexpected_win_fmt = true;
                snprintf(msg, sizeof(msg),
                         "display: unexpected ANativeWindow format %d (expected RGB_565=%d)",
                         out.format, WINDOW_FORMAT_RGB_565);
                qemu_log_msg(5, msg);
            }
            if (out.format == WINDOW_FORMAT_RGBA_8888 ||
                out.format == WINDOW_FORMAT_RGBX_8888) {
                uint32_t *dst = (uint32_t *)out.bits;
                size_t dst_stride_px = (size_t)out.stride;
                for (int y = 0; y < copy_h; y++) {
                    const uint16_t *src_row = g_shadow_fb + (size_t)y * IPOD_PANEL_WIDTH;
                    uint32_t *dst_row = dst + (size_t)y * dst_stride_px;
                    for (int x = 0; x < copy_w; x++) {
                        uint16_t p = src_row[x];
                        uint32_t r = ((uint32_t)((p >> 11) & 0x1fu) * 255u + 15u) / 31u;
                        uint32_t g = ((uint32_t)((p >> 5) & 0x3fu) * 255u + 31u) / 63u;
                        uint32_t b = ((uint32_t)(p & 0x1fu) * 255u + 15u) / 31u;
                        dst_row[x] = r | (g << 8) | (b << 16) | 0xff000000u;
                    }
                }
            }
        }
    }

    (void)ANativeWindow_unlockAndPost(g_window);
}

static void copy_surface_and_present(DisplaySurface *surface) {
    if (!surface || !surface->image) {
        return;
    }

    pixman_format_code_t fmt = pixman_image_get_format(surface->image);
    if (fmt != LIEPOD_PIXMAN_r5g6b5) {
        if (!g_logged_unexpected_fmt) {
            g_logged_unexpected_fmt = true;
            qemu_log_msg(5, "display: ignoring non-RGB565 surface format");
        }
        return;
    }

    int src_w = pixman_image_get_width(surface->image);
    int src_h = pixman_image_get_height(surface->image);
    int src_stride = pixman_image_get_stride(surface->image);
    const uint8_t *src = (const uint8_t *)pixman_image_get_data(surface->image);
    if (!src || src_w <= 0 || src_h <= 0 || src_stride <= 0) {
        return;
    }

    int copy_w = (src_w < IPOD_PANEL_WIDTH) ? src_w : IPOD_PANEL_WIDTH;
    int copy_h = (src_h < IPOD_PANEL_HEIGHT) ? src_h : IPOD_PANEL_HEIGHT;
    size_t row_bytes = (size_t)copy_w * sizeof(uint16_t);
    if ((size_t)src_stride < row_bytes) {
        return;
    }

    pthread_mutex_lock(&g_display_lock);
    if (copy_w < IPOD_PANEL_WIDTH || copy_h < IPOD_PANEL_HEIGHT) {
        memset(g_shadow_fb, 0, sizeof(g_shadow_fb));
    }
    for (int y = 0; y < copy_h; y++) {
        memcpy((uint8_t *)g_shadow_fb + (size_t)y * IPOD_PANEL_WIDTH * sizeof(uint16_t),
               src + (size_t)y * (size_t)src_stride,
               row_bytes);
    }
    g_has_frame = true;
    blit_shadow_locked();
    pthread_mutex_unlock(&g_display_lock);
}

static void liepod_dpy_refresh(DisplayChangeListener *dcl) {
    if (dcl && dcl->con) {
        graphic_hw_update(dcl->con);
    }
}

static void liepod_dpy_gfx_update(DisplayChangeListener *dcl,
                                  int x, int y, int w, int h) {
    (void)x;
    (void)y;
    (void)w;
    (void)h;
    DisplaySurface *surface = g_cur_surface;
    if (!surface && dcl && dcl->con) {
        surface = qemu_console_surface(dcl->con);
    }
    copy_surface_and_present(surface);
}

static void liepod_dpy_gfx_switch(DisplayChangeListener *dcl,
                                  DisplaySurface *new_surface) {
    (void)dcl;
    g_cur_surface = new_surface;
    copy_surface_and_present(new_surface);
}

static bool liepod_dpy_gfx_check_format(DisplayChangeListener *dcl,
                                        pixman_format_code_t format) {
    (void)dcl;
    return format == LIEPOD_PIXMAN_r5g6b5;
}

static const DisplayChangeListenerOps g_dcl_ops = {
    .dpy_name = "liepod-android",
    .dpy_refresh = liepod_dpy_refresh,
    .dpy_gfx_update = liepod_dpy_gfx_update,
    .dpy_gfx_switch = liepod_dpy_gfx_switch,
    .dpy_gfx_check_format = liepod_dpy_gfx_check_format,
};

void qemu_display_set_window(void *native_window) {
    ANativeWindow *next = (ANativeWindow *)native_window;
    if (next) {
        ANativeWindow_acquire(next);
        (void)ANativeWindow_setBuffersGeometry(next,
                                               IPOD_PANEL_WIDTH,
                                               IPOD_PANEL_HEIGHT,
                                               WINDOW_FORMAT_RGB_565);
    }

    pthread_mutex_lock(&g_display_lock);
    ANativeWindow *prev = g_window;
    g_window = next;
    if (g_window && g_has_frame) {
        blit_shadow_locked();
    }
    pthread_mutex_unlock(&g_display_lock);

    if (prev) {
        ANativeWindow_release(prev);
    }
}

/* Must be called on the QEMU main loop thread after qemu_init(). */
void qemu_display_attach(void) {
    if (g_dcl_registered) {
        return;
    }

    QemuConsole *con = qemu_console_lookup_by_index(0);
    if (!con) {
        qemu_log_msg(5, "display: console 0 not found");
        return;
    }

    memset(&g_dcl, 0, sizeof(g_dcl));
    g_dcl.update_interval = 30; /* matches GUI_REFRESH_INTERVAL_DEFAULT */
    g_dcl.ops = &g_dcl_ops;
    g_dcl.con = con;
    register_displaychangelistener(&g_dcl);
    g_dcl_registered = true;
}

/* Must be called on the QEMU main loop thread before qemu_cleanup(). */
void qemu_display_detach(void) {
    if (!g_dcl_registered) {
        return;
    }
    unregister_displaychangelistener(&g_dcl);
    g_dcl_registered = false;
    g_cur_surface = NULL;
}

void qemu_display_destroy(void) {
    pthread_mutex_lock(&g_display_lock);
    ANativeWindow *prev = g_window;
    g_window = NULL;
    g_has_frame = false;
    g_logged_unexpected_win_fmt = false;
    memset(g_shadow_fb, 0, sizeof(g_shadow_fb));
    pthread_mutex_unlock(&g_display_lock);

    if (prev) {
        ANativeWindow_release(prev);
    }
}
