#include "spsc_ring.h"

#include <stdlib.h>
#include <string.h>

static bool is_power_of_two(size_t v) {
    return v != 0 && (v & (v - 1u)) == 0;
}

bool spsc_ring_init(spsc_ring_t *r, size_t capacity) {
    if (!r || !is_power_of_two(capacity)) {
        return false;
    }

    uint8_t *buf = (uint8_t *)calloc(1, capacity);
    if (!buf) {
        return false;
    }

    r->buf = buf;
    r->capacity = capacity;
    r->mask = capacity - 1u;
    atomic_init(&r->head, 0);
    atomic_init(&r->tail, 0);
    atomic_init(&r->dropped_bytes, 0);
    return true;
}

void spsc_ring_free(spsc_ring_t *r) {
    if (!r) {
        return;
    }
    free(r->buf);
    r->buf = NULL;
    r->capacity = 0;
    r->mask = 0;
    atomic_init(&r->head, 0);
    atomic_init(&r->tail, 0);
    atomic_init(&r->dropped_bytes, 0);
}

size_t spsc_ring_write(spsc_ring_t *r, const uint8_t *data, size_t len) {
    if (!r || !r->buf || !data || len == 0) {
        return 0;
    }

    size_t head = atomic_load_explicit(&r->head, memory_order_relaxed);
    size_t tail = atomic_load_explicit(&r->tail, memory_order_acquire);
    size_t used = head - tail;
    size_t space = (used <= r->capacity) ? (r->capacity - used) : 0;
    size_t to_write = (len <= space) ? len : space;

    if (to_write > 0) {
        size_t idx = head & r->mask;
        size_t first = r->capacity - idx;
        if (first > to_write) {
            first = to_write;
        }
        memcpy(r->buf + idx, data, first);
        size_t second = to_write - first;
        if (second > 0) {
            memcpy(r->buf, data + first, second);
        }
        atomic_store_explicit(&r->head, head + to_write, memory_order_release);
    }

    if (to_write < len) {
        uint64_t dropped = (uint64_t)(len - to_write);
        atomic_fetch_add_explicit(&r->dropped_bytes, dropped, memory_order_relaxed);
    }

    return to_write;
}

size_t spsc_ring_read(spsc_ring_t *r, uint8_t *out, size_t len) {
    if (!r || !r->buf || !out || len == 0) {
        return 0;
    }

    size_t tail = atomic_load_explicit(&r->tail, memory_order_relaxed);
    size_t head = atomic_load_explicit(&r->head, memory_order_acquire);
    size_t avail = head - tail;
    size_t to_read = (len <= avail) ? len : avail;

    if (to_read > 0) {
        size_t idx = tail & r->mask;
        size_t first = r->capacity - idx;
        if (first > to_read) {
            first = to_read;
        }
        memcpy(out, r->buf + idx, first);
        size_t second = to_read - first;
        if (second > 0) {
            memcpy(out + first, r->buf, second);
        }
        atomic_store_explicit(&r->tail, tail + to_read, memory_order_release);
    }

    return to_read;
}

size_t spsc_ring_available(const spsc_ring_t *r) {
    if (!r || !r->buf) {
        return 0;
    }
    /* Load tail before head so concurrent monotonic advances cannot underflow head - tail. */
    size_t tail = atomic_load_explicit(&r->tail, memory_order_acquire);
    size_t head = atomic_load_explicit(&r->head, memory_order_acquire);
    size_t avail = head - tail;
    return (avail <= r->capacity) ? avail : r->capacity;
}

void spsc_ring_clear(spsc_ring_t *r) {
    if (!r) {
        return;
    }
    atomic_store_explicit(&r->head, 0, memory_order_release);
    atomic_store_explicit(&r->tail, 0, memory_order_release);
    atomic_store_explicit(&r->dropped_bytes, 0, memory_order_release);
}

uint64_t spsc_ring_dropped_bytes(const spsc_ring_t *r) {
    if (!r) {
        return 0;
    }
    return (uint64_t)atomic_load_explicit(&r->dropped_bytes, memory_order_relaxed);
}
