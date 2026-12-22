#ifndef LIEPOD_SPSC_RING_H
#define LIEPOD_SPSC_RING_H

#include <stdatomic.h>
#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

typedef struct spsc_ring {
    uint8_t *buf;
    size_t capacity;
    size_t mask;
    atomic_size_t head;
    atomic_size_t tail;
    atomic_uint_fast64_t dropped_bytes;
} spsc_ring_t;

/* Initializes a power-of-two byte ring buffer. Returns false on invalid args or OOM. */
bool spsc_ring_init(spsc_ring_t *r, size_t capacity);

/* Releases internal storage and zeroes ring metadata. Safe on NULL or zeroed struct. */
void spsc_ring_free(spsc_ring_t *r);

/* Single-producer write. Stores as many bytes as fit without overwriting unread
 * data; any remainder is counted in dropped_bytes. Returns bytes written. */
size_t spsc_ring_write(spsc_ring_t *r, const uint8_t *data, size_t len);

/* Single-consumer read. Copies up to len available bytes without modifying
 * trailing bytes of out on underrun. Returns bytes read. */
size_t spsc_ring_read(spsc_ring_t *r, uint8_t *out, size_t len);

/* Returns unread bytes currently buffered. */
size_t spsc_ring_available(const spsc_ring_t *r);

/* Resets indices and dropped_bytes to 0. Caller must ensure producer and consumer
 * are quiescent (or externally synchronized). */
void spsc_ring_clear(spsc_ring_t *r);

/* Returns cumulative bytes dropped on overflow since init or last clear. */
uint64_t spsc_ring_dropped_bytes(const spsc_ring_t *r);

#ifdef __cplusplus
}
#endif

#endif /* LIEPOD_SPSC_RING_H */
