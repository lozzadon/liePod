#include "spsc_ring.h"

#include <assert.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

static void test_write_read_wraparound(void) {
    spsc_ring_t ring;
    assert(spsc_ring_init(&ring, 16));
    assert(spsc_ring_available(&ring) == 0);
    assert(spsc_ring_dropped_bytes(&ring) == 0);

    const uint8_t first[10] = {0, 1, 2, 3, 4, 5, 6, 7, 8, 9};
    assert(spsc_ring_write(&ring, first, sizeof(first)) == sizeof(first));
    assert(spsc_ring_available(&ring) == 10);

    uint8_t out[16];
    memset(out, 0xaa, sizeof(out));
    assert(spsc_ring_read(&ring, out, 6) == 6);
    assert(memcmp(out, first, 6) == 0);
    assert(spsc_ring_available(&ring) == 4);

    /* Write 12 bytes to wrap across the 16-byte boundary (indices 10..15, 0..5). */
    const uint8_t second[12] = {10, 11, 12, 13, 14, 15, 16, 17, 18, 19, 20, 21};
    assert(spsc_ring_write(&ring, second, sizeof(second)) == sizeof(second));
    assert(spsc_ring_available(&ring) == 16);

    memset(out, 0xaa, sizeof(out));
    assert(spsc_ring_read(&ring, out, 16) == 16);
    for (uint8_t i = 0; i < 16; i++) {
        assert(out[i] == (uint8_t)(6 + i));
    }
    assert(spsc_ring_available(&ring) == 0);
    assert(spsc_ring_dropped_bytes(&ring) == 0);

    /* Repeated wraparound cycles to verify head/tail progression. */
    for (uint32_t round = 0; round < 50; round++) {
        uint8_t in[11];
        for (size_t i = 0; i < sizeof(in); i++) {
            in[i] = (uint8_t)((round * 13u + i) & 0xffu);
        }
        assert(spsc_ring_write(&ring, in, sizeof(in)) == sizeof(in));
        assert(spsc_ring_read(&ring, out, sizeof(in)) == sizeof(in));
        assert(memcmp(in, out, sizeof(in)) == 0);
        assert(spsc_ring_available(&ring) == 0);
    }

    spsc_ring_free(&ring);
}

static void test_overflow_drops_cleanly(void) {
    spsc_ring_t ring;
    assert(spsc_ring_init(&ring, 8));

    const uint8_t a[5] = {'A', 'B', 'C', 'D', 'E'};
    assert(spsc_ring_write(&ring, a, sizeof(a)) == 5);

    /* Only 3 bytes remain; writing 7 must store 3 and drop 4 without corrupting a[]. */
    const uint8_t b[7] = {'1', '2', '3', '4', '5', '6', '7'};
    assert(spsc_ring_write(&ring, b, sizeof(b)) == 3);
    assert(spsc_ring_available(&ring) == 8);
    assert(spsc_ring_dropped_bytes(&ring) == 4);

    /* Writing while completely full drops the entire write. */
    const uint8_t c[3] = {'X', 'Y', 'Z'};
    assert(spsc_ring_write(&ring, c, sizeof(c)) == 0);
    assert(spsc_ring_dropped_bytes(&ring) == 7);

    uint8_t out[8] = {0};
    assert(spsc_ring_read(&ring, out, sizeof(out)) == 8);
    assert(memcmp(out, "ABCDE123", 8) == 0);
    assert(spsc_ring_available(&ring) == 0);
    assert(spsc_ring_dropped_bytes(&ring) == 7);

    spsc_ring_free(&ring);
}

static void test_underrun_returns_partial(void) {
    spsc_ring_t ring;
    assert(spsc_ring_init(&ring, 16));

    const uint8_t payload[5] = {10, 20, 30, 40, 50};
    assert(spsc_ring_write(&ring, payload, sizeof(payload)) == 5);

    uint8_t out[12];
    memset(out, 0x55, sizeof(out));
    size_t got = spsc_ring_read(&ring, out, sizeof(out));
    assert(got == 5);
    assert(memcmp(out, payload, 5) == 0);
    /* Caller-side remainder bytes must remain untouched so audio callback can zero-pad. */
    for (size_t i = 5; i < sizeof(out); i++) {
        assert(out[i] == 0x55);
    }
    assert(spsc_ring_available(&ring) == 0);
    assert(spsc_ring_read(&ring, out, sizeof(out)) == 0);

    spsc_ring_free(&ring);
}

static void test_clear_resets_counters(void) {
    spsc_ring_t ring;
    assert(spsc_ring_init(&ring, 8));

    const uint8_t data[12] = {1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12};
    assert(spsc_ring_write(&ring, data, sizeof(data)) == 8);
    assert(spsc_ring_available(&ring) == 8);
    assert(spsc_ring_dropped_bytes(&ring) == 4);

    spsc_ring_clear(&ring);
    assert(spsc_ring_available(&ring) == 0);
    assert(spsc_ring_dropped_bytes(&ring) == 0);

    uint8_t out[8] = {0};
    assert(spsc_ring_read(&ring, out, sizeof(out)) == 0);

    /* Confirm ring remains usable after clear. */
    assert(spsc_ring_write(&ring, data, 4) == 4);
    assert(spsc_ring_available(&ring) == 4);
    assert(spsc_ring_read(&ring, out, 4) == 4);
    assert(memcmp(out, data, 4) == 0);

    spsc_ring_free(&ring);
}

static void test_init_rejects_invalid_capacity(void) {
    spsc_ring_t ring;
    memset(&ring, 0, sizeof(ring));
    assert(!spsc_ring_init(NULL, 16));
    assert(!spsc_ring_init(&ring, 0));
    assert(!spsc_ring_init(&ring, 3));
    assert(!spsc_ring_init(&ring, 12));
    spsc_ring_free(&ring);
    spsc_ring_free(NULL);
}

int main(void) {
    test_write_read_wraparound();
    test_overflow_drops_cleanly();
    test_underrun_returns_partial();
    test_clear_resets_counters();
    test_init_rejects_invalid_capacity();
    printf("test_spsc_ring: all tests passed\n");
    return 0;
}
