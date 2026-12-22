#include "qemu_backend_internal.h"

#include <stdlib.h>

typedef struct wheel_event {
    bool is_button;
    int delta_ticks;
    uint32_t btn_mask;
    bool pressed;
} wheel_event_t;

static void wheel_event_bh(void *opaque) {
    wheel_event_t *ev = (wheel_event_t *)opaque;
    if (!ev) {
        return;
    }
    if (qemu_backend_is_running()) {
        if (ev->is_button) {
            ipod_classic_wheel_inject_button(ev->btn_mask, ev->pressed);
        } else {
            ipod_classic_wheel_inject_scroll(ev->delta_ticks);
        }
    }
    free(ev);
}

static uint32_t map_button_mask(ipod_button_t btn) {
    switch (btn) {
    case IPOD_BTN_MENU:
        return LIEPOD_WHEEL_BTN_MENU;
    case IPOD_BTN_PLAY_PAUSE:
        return LIEPOD_WHEEL_BTN_PLAY;
    case IPOD_BTN_PREV:
        return LIEPOD_WHEEL_BTN_LEFT;
    case IPOD_BTN_NEXT:
        return LIEPOD_WHEEL_BTN_RIGHT;
    case IPOD_BTN_SELECT:
        return LIEPOD_WHEEL_BTN_SELECT;
    default:
        return 0;
    }
}

void ipod_core_wheel_scroll(int delta_ticks) {
    if (delta_ticks == 0) {
        return;
    }
    wheel_event_t *ev = (wheel_event_t *)malloc(sizeof(*ev));
    if (!ev) {
        return;
    }
    ev->is_button = false;
    ev->delta_ticks = delta_ticks;
    ev->btn_mask = 0;
    ev->pressed = false;
    if (qemu_backend_post_bh(wheel_event_bh, ev, "liepod-wheel-scroll") < 0) {
        free(ev);
    }
}

void ipod_core_button(ipod_button_t btn, bool pressed) {
    uint32_t mask = map_button_mask(btn);
    if (mask == 0) {
        return;
    }
    wheel_event_t *ev = (wheel_event_t *)malloc(sizeof(*ev));
    if (!ev) {
        return;
    }
    ev->is_button = true;
    ev->delta_ticks = 0;
    ev->btn_mask = mask;
    ev->pressed = pressed;
    if (qemu_backend_post_bh(wheel_event_bh, ev, "liepod-wheel-button") < 0) {
        free(ev);
    }
}

void ipod_core_set_hold(bool locked) {
    ipod_classic_pmu_set_hold(locked);
}
