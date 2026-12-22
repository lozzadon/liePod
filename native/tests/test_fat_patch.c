#include "fat_patch.h"

#include <assert.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#define DEV_BS 4096u
#define SECTOR_SZ 512u
#define EOC 0x0ffffff8u

typedef struct mem_disk {
    uint8_t *data;
    size_t size;
    size_t read_calls;
    size_t write_calls;
    uint64_t bytes_written;
    uint64_t guard_lo; /* inclusive allowed write start */
    uint64_t guard_hi; /* exclusive allowed write end */
    int guard_enabled;
} mem_disk_t;

typedef struct fat_geom {
    uint64_t fat_base;
    uint32_t bps;
    uint32_t spc;
    uint32_t cluster_size;
    uint64_t fat_off;
    uint64_t data_off;
} fat_geom_t;

static int mem_read(void *ctx, uint64_t offset, void *buf, size_t len) {
    mem_disk_t *d = (mem_disk_t *)ctx;
    if (offset > d->size || len > d->size - offset) {
        return -1;
    }
    memcpy(buf, d->data + offset, len);
    d->read_calls++;
    return 0;
}

static int mem_write(void *ctx, uint64_t offset, const void *buf, size_t len) {
    mem_disk_t *d = (mem_disk_t *)ctx;
    if (offset > d->size || len > d->size - offset) {
        return -1;
    }
    if (d->guard_enabled) {
        assert(offset >= d->guard_lo);
        assert(offset + len <= d->guard_hi);
    }
    memcpy(d->data + offset, buf, len);
    d->write_calls++;
    d->bytes_written += len;
    return 0;
}

static void put_u16le(uint8_t *p, uint16_t v) {
    p[0] = (uint8_t)(v & 0xffu);
    p[1] = (uint8_t)((v >> 8) & 0xffu);
}

static void put_u32le(uint8_t *p, uint32_t v) {
    p[0] = (uint8_t)(v & 0xffu);
    p[1] = (uint8_t)((v >> 8) & 0xffu);
    p[2] = (uint8_t)((v >> 16) & 0xffu);
    p[3] = (uint8_t)((v >> 24) & 0xffu);
}

static void write_mbr_entry(uint8_t *mbr, int idx, uint8_t ptype, uint32_t lba, uint32_t cnt) {
    uint8_t *e = mbr + 0x1be + 16 * idx;
    e[4] = ptype;
    put_u32le(e + 8, lba);
    put_u32le(e + 12, cnt);
}

static mem_disk_t make_synthetic_disk(uint32_t fw_start, uint32_t fw_blocks,
                                      uint32_t fat_start, uint32_t fat_blocks,
                                      uint8_t fat_type) {
    mem_disk_t d;
    memset(&d, 0, sizeof(d));
    d.size = (size_t)(fat_start + fat_blocks) * DEV_BS;
    d.data = (uint8_t *)calloc(1, d.size);
    assert(d.data != NULL);

    write_mbr_entry(d.data, 0, 0x00, fw_start, fw_blocks);
    write_mbr_entry(d.data, 1, fat_type, fat_start, fat_blocks);
    d.data[0x1fe] = 0x55;
    d.data[0x1ff] = 0xaa;

    uint8_t *vbr = d.data + (size_t)fat_start * DEV_BS;
    put_u16le(vbr + 0x0b, SECTOR_SZ);
    put_u16le(vbr + 0x32, 6);
    vbr[0x1fe] = 0x55;
    vbr[0x1ff] = 0xaa;

    uint8_t *bk_vbr = vbr + 6u * SECTOR_SZ;
    memcpy(bk_vbr, vbr, SECTOR_SZ);

    d.guard_lo = (uint64_t)fat_start * DEV_BS;
    d.guard_hi = (uint64_t)(fat_start + fat_blocks) * DEV_BS;
    d.guard_enabled = 1;
    return d;
}

static fat_geom_t init_fat32_fs(mem_disk_t *d, uint32_t fat_start, uint32_t spc, int patched_marker) {
    fat_geom_t g;
    g.fat_base = (uint64_t)fat_start * DEV_BS;
    g.bps = SECTOR_SZ;
    g.spc = spc;
    g.cluster_size = g.bps * g.spc;
    uint32_t rsvd = 16;
    uint32_t nfats = 2;
    uint32_t fatsz32 = 2;
    g.fat_off = (uint64_t)rsvd * g.bps;
    g.data_off = g.fat_off + (uint64_t)nfats * fatsz32 * g.bps;

    uint8_t *vbr = d->data + g.fat_base;
    put_u16le(vbr + 0x0b, (uint16_t)g.bps);
    vbr[0x0d] = (uint8_t)g.spc;
    put_u16le(vbr + 0x0e, (uint16_t)rsvd);
    vbr[0x10] = (uint8_t)nfats;
    put_u16le(vbr + 0x11, 0); /* FAT32 root_ent_cnt */
    put_u16le(vbr + 0x16, 0); /* FAT32 fat_sz16 */
    put_u32le(vbr + 0x24, fatsz32);
    put_u32le(vbr + 0x2c, 2); /* root cluster */
    put_u16le(vbr + 0x32, 6);
    if (patched_marker) {
        memcpy(vbr + 0x34, "FAT", 3);
    }
    vbr[0x1fe] = 0x55;
    vbr[0x1ff] = 0xaa;
    memcpy(vbr + 6u * SECTOR_SZ, vbr, SECTOR_SZ);

    /* Reserved media descriptors in FAT0[0], FAT0[1]. */
    uint8_t *fat = d->data + g.fat_base + g.fat_off;
    put_u32le(fat + 0, 0x0ffffff8u);
    put_u32le(fat + 4, 0x0fffffffu);
    return g;
}

static void fat_set_next(mem_disk_t *d, const fat_geom_t *g, uint32_t clus, uint32_t val) {
    put_u32le(d->data + g->fat_base + g->fat_off + (uint64_t)clus * 4u, val);
}

static uint8_t *cluster_ptr(mem_disk_t *d, const fat_geom_t *g, uint32_t clus) {
    return d->data + g->fat_base + g->data_off + (uint64_t)(clus - 2u) * g->cluster_size;
}

static uint8_t lfn_checksum(const uint8_t short11[11]) {
    uint8_t sum = 0;
    for (int i = 0; i < 11; i++) {
        sum = (uint8_t)(((sum & 1u) ? 0x80u : 0u) + (sum >> 1) + short11[i]);
    }
    return sum;
}

static void write_lfn_entries(uint8_t **ent_pp, const char *long_name, const uint8_t short11[11]) {
    size_t len = strlen(long_name);
    size_t n_ents = (len + 12u) / 13u;
    uint8_t cksum = lfn_checksum(short11);
    static const uint8_t offsets[13] = {1, 3, 5, 7, 9, 14, 16, 18, 20, 22, 24, 28, 30};

    for (size_t seq = n_ents; seq >= 1; seq--) {
        uint8_t *e = *ent_pp;
        memset(e, 0, 32);
        e[0] = (uint8_t)(seq | (seq == n_ents ? 0x40u : 0u));
        e[11] = 0x0fu;
        e[12] = 0x00u;
        e[13] = cksum;
        put_u16le(e + 26, 0);

        size_t base = (seq - 1u) * 13u;
        for (size_t k = 0; k < 13u; k++) {
            size_t idx = base + k;
            uint16_t ch = 0xffffu;
            if (idx < len) {
                ch = (uint16_t)(unsigned char)long_name[idx];
            } else if (idx == len) {
                ch = 0x0000u;
            }
            put_u16le(e + offsets[k], ch);
        }
        *ent_pp += 32;
    }
}

static void write_short_entry(uint8_t **ent_pp,
                              const char short11[11],
                              uint8_t attr,
                              uint32_t first_clus,
                              uint32_t file_size) {
    uint8_t *e = *ent_pp;
    memset(e, 0, 32);
    memcpy(e, short11, 11);
    e[11] = attr;
    put_u16le(e + 20, (uint16_t)(first_clus >> 16));
    put_u16le(e + 26, (uint16_t)(first_clus & 0xffffu));
    put_u32le(e + 28, file_size);
    *ent_pp += 32;
}

static void write_mhbd(uint8_t *p, uint32_t hdrlen, uint8_t hash_fill) {
    memcpy(p, "mhbd", 4);
    put_u32le(p + 4, hdrlen);
    memset(p + 0x58, hash_fill, 20);
}

static void test_patches_bpb_primary_and_backup(void) {
    mem_disk_t d = make_synthetic_disk(8, 4, 12, 16, 0x0b);
    uint64_t fat_base = 12u * DEV_BS;

    fat_patch_report_t rep;
    int rc = fat_patch_apply(mem_read, mem_write, &d, d.size, &rep);
    assert(rc == 0);
    assert(rep.part_offset == fat_base);
    assert(rep.part_length == 16u * DEV_BS);
    assert(rep.patched_fat == 1);
    assert(rep.patched_hash58 == 0);
    assert(memcmp(d.data + fat_base + 0x34, "FAT", 3) == 0);
    assert(memcmp(d.data + fat_base + 6u * SECTOR_SZ + 0x34, "FAT", 3) == 0);
    assert(d.write_calls == 2);
    assert(rep.bytes_written == d.bytes_written);

    free(d.data);
}

static void test_skips_already_patched_bpb(void) {
    mem_disk_t d = make_synthetic_disk(8, 4, 12, 16, 0x0c);
    uint64_t fat_base = 12u * DEV_BS;
    memcpy(d.data + fat_base + 0x34, "FAT", 3);
    memcpy(d.data + fat_base + 6u * SECTOR_SZ + 0x34, "FAT", 3);

    fat_patch_report_t rep;
    int rc = fat_patch_apply(mem_read, mem_write, &d, d.size, &rep);
    assert(rc == 0);
    assert(rep.patched_fat == 0);
    assert(rep.patched_hash58 == 0);
    assert(d.write_calls == 0);
    assert(rep.bytes_written == 0);

    free(d.data);
}

static void test_fat32_tree_lfn_fragmented_chain_and_unrelated_mhbd(void) {
    /* spc=1 (512-byte clusters) makes multi-cluster dir & fragmented mhbd easy to build. */
    mem_disk_t d = make_synthetic_disk(8, 4, 12, 32, 0x0b);
    fat_geom_t g = init_fat32_fs(&d, 12, 1, 1);

    /* Cluster layout:
     *  2 -> 3: root dir (multi-cluster; iPod_Control LFN lives in cluster 3)
     *  4: /Music dir (unrelated!)
     *  5: /Music/song.mp3 containing a fake-location valid-looking mhbd (MUST NOT be touched!)
     *  6 -> 7: /iPod_Control dir
     *  8 -> 9: /iPod_Control/iTunes dir (multi-cluster)
     *  10 -> 12 -> 14: iTunesDB (fragmented non-contiguous chain!)
     *  11: unrelated iTunesPrefs with short alias ITUNES~1 (LFN must reject!)
     *  13: iTunesCDB (LFN) with valid mhbd
     */
    fat_set_next(&d, &g, 2, 3);
    fat_set_next(&d, &g, 3, EOC);
    fat_set_next(&d, &g, 4, EOC);
    fat_set_next(&d, &g, 5, EOC);
    fat_set_next(&d, &g, 6, 7);
    fat_set_next(&d, &g, 7, EOC);
    fat_set_next(&d, &g, 8, 9);
    fat_set_next(&d, &g, 9, EOC);
    fat_set_next(&d, &g, 10, 12);
    fat_set_next(&d, &g, 12, 14);
    fat_set_next(&d, &g, 14, EOC);
    fat_set_next(&d, &g, 11, EOC);
    fat_set_next(&d, &g, 13, EOC);

    /* Root cluster 2: fill with deleted entries + volume label + Music dir. */
    uint8_t *rp2 = cluster_ptr(&d, &g, 2);
    const char vol[11] = "IPOD       ";
    write_short_entry(&rp2, vol, 0x08, 0, 0);
    const char music_short[11] = "MUSIC      ";
    write_short_entry(&rp2, music_short, 0x10, 4, 0);
    /* Fill remaining slots in cluster 2 with 0xE5 deleted markers so traversal continues to cluster 3. */
    uint8_t *rp2_end = cluster_ptr(&d, &g, 2) + g.cluster_size;
    while (rp2 < rp2_end) {
        rp2[0] = 0xe5;
        rp2 += 32;
    }

    /* Root cluster 3: LFN iPod_Control -> cluster 6. */
    uint8_t *rp3 = cluster_ptr(&d, &g, 3);
    const uint8_t ipod_ctrl_short[11] = "IPOD_C~1   ";
    write_lfn_entries(&rp3, "iPod_Control", ipod_ctrl_short);
    write_short_entry(&rp3, (const char *)ipod_ctrl_short, 0x10, 6, 0);

    /* /Music/song.mp3 -> cluster 5 containing valid-looking mhbd (MUST NOT be touched). */
    uint8_t *mp = cluster_ptr(&d, &g, 4);
    const char song_short[11] = "SONG    MP3";
    write_short_entry(&mp, song_short, 0x20, 5, 256);
    uint8_t *song_data = cluster_ptr(&d, &g, 5);
    write_mhbd(song_data, 0x68, 0xbb);

    /* /iPod_Control cluster 6: filler, cluster 7: iTunes dir -> cluster 8. */
    uint8_t *cp6 = cluster_ptr(&d, &g, 6);
    uint8_t *cp6_end = cp6 + g.cluster_size;
    while (cp6 < cp6_end) {
        cp6[0] = 0xe5;
        cp6 += 32;
    }
    uint8_t *cp7 = cluster_ptr(&d, &g, 7);
    const char itunes_short[11] = "ITUNES     ";
    write_short_entry(&cp7, itunes_short, 0x10, 8, 0);

    /* /iPod_Control/iTunes cluster 8: iTunesPrefs (short alias ITUNES~1, MUST NOT match!). */
    uint8_t *ip8 = cluster_ptr(&d, &g, 8);
    const uint8_t prefs_short[11] = "ITUNES~1   ";
    write_lfn_entries(&ip8, "iTunesPrefs", prefs_short);
    write_short_entry(&ip8, (const char *)prefs_short, 0x20, 11, 256);
    uint8_t *ip8_end = cluster_ptr(&d, &g, 8) + g.cluster_size;
    while (ip8 < ip8_end) {
        ip8[0] = 0xe5;
        ip8 += 32;
    }
    uint8_t *prefs_data = cluster_ptr(&d, &g, 11);
    write_mhbd(prefs_data, 0x68, 0xcc);

    /* /iPod_Control/iTunes cluster 9: iTunesDB (clusters 10->12->14) and iTunesCDB (cluster 13). */
    uint8_t *ip9 = cluster_ptr(&d, &g, 9);
    const uint8_t db_short[11] = "ITUNESDB   ";
    write_lfn_entries(&ip9, "iTunesDB", db_short);
    write_short_entry(&ip9, (const char *)db_short, 0x20, 10, 1280);
    const uint8_t cdb_short[11] = "ITUNES~2   ";
    write_lfn_entries(&ip9, "iTunesCDB", cdb_short);
    write_short_entry(&ip9, (const char *)cdb_short, 0x20, 13, 256);

    /* Populate fragmented iTunesDB:
     * - cluster 10 offset 0: real mhbd #1 (MUST patch)
     * - cluster 10 offset 256: fake mhbd with hdrlen=0xdeadbeef (MUST skip)
     * - cluster 10..12 boundary: real mhbd #2 starting at 512 - 0x5c so hash58 straddles cluster 10 & 12!
     * - cluster 14 offset 0: real mhbd #3 (inside 3rd cluster)
     */
    uint8_t *c10 = cluster_ptr(&d, &g, 10);
    uint8_t *c12 = cluster_ptr(&d, &g, 12);
    uint8_t *c14 = cluster_ptr(&d, &g, 14);
    write_mhbd(c10, 0x68, 0xa1);
    write_mhbd(c10 + 256, 0xdeadbeefu, 0x55);

    uint8_t split_mhbd[0x6c];
    memset(split_mhbd, 0, sizeof(split_mhbd));
    write_mhbd(split_mhbd, 0x70, 0x99);
    /* Start at offset 512 - 0x5e so hash58 (+0x58..+0x6b) splits 6 bytes in c10 and 14 bytes in c12! */
    memcpy(c10 + 512 - 0x5e, split_mhbd, 0x5e);
    memcpy(c12, split_mhbd + 0x5e, 0x6c - 0x5e);

    write_mhbd(c14, 0x68, 0x77);

    /* Populate iTunesCDB cluster 13: real mhbd #4. */
    uint8_t *c13 = cluster_ptr(&d, &g, 13);
    write_mhbd(c13, 0x6c, 0x66);

    fat_patch_report_t rep;
    int rc = fat_patch_apply(mem_read, mem_write, &d, d.size, &rep);
    assert(rc == 0);
    assert(rep.patched_fat == 0);
    assert(rep.patched_hash58 == 4);
    assert(rep.skipped_fake_mhbd == 1);

    uint8_t zeros[20] = {0};
    assert(memcmp(c10 + 0x58, zeros, 20) == 0);
    for (int i = 0; i < 20; i++) {
        assert(c10[256 + 0x58 + i] == 0x55);
    }
    assert(memcmp(c10 + 512 - 6, zeros, 6) == 0);
    assert(memcmp(c12, zeros, 14) == 0);
    assert(memcmp(c14 + 0x58, zeros, 20) == 0);
    assert(memcmp(c13 + 0x58, zeros, 20) == 0);

    /* Unrelated files MUST remain untouched! */
    for (int i = 0; i < 20; i++) {
        assert(song_data[0x58 + i] == 0xbb);
        assert(prefs_data[0x58 + i] == 0xcc);
    }

    /* Second pass is idempotent: zero writes. */
    d.write_calls = 0;
    d.bytes_written = 0;
    rc = fat_patch_apply(mem_read, mem_write, &d, d.size, &rep);
    assert(rc == 0);
    assert(rep.patched_hash58 == 0);
    assert(d.write_calls == 0);

    free(d.data);
}

static void test_short_alias_fallback_and_fat_cycles_terminate(void) {
    mem_disk_t d = make_synthetic_disk(8, 4, 12, 24, 0x0b);
    fat_geom_t g = init_fat32_fs(&d, 12, 1, 1);

    /* Directory cycle: root 2 -> 3 -> 2; iPod_Control (short-only IPOD_C~1) -> 4 -> 4;
     * iTunes -> 5 -> EOC; iTunesDB (short-only) -> 6 -> 7 -> 6 (file cycle!). */
    fat_set_next(&d, &g, 2, 3);
    fat_set_next(&d, &g, 3, 2); /* cycle! */
    fat_set_next(&d, &g, 4, 4); /* self-cycle! */
    fat_set_next(&d, &g, 5, EOC);
    fat_set_next(&d, &g, 6, 7);
    fat_set_next(&d, &g, 7, 6); /* cycle! */

    uint8_t *rp = cluster_ptr(&d, &g, 2);
    const char ctrl_short[11] = "IPOD_C~1   ";
    write_short_entry(&rp, ctrl_short, 0x10, 4, 0);
    uint8_t *rp_end = cluster_ptr(&d, &g, 2) + g.cluster_size;
    while (rp < rp_end) {
        rp[0] = 0xe5;
        rp += 32;
    }
    uint8_t *rp3 = cluster_ptr(&d, &g, 3);
    uint8_t *rp3_end = rp3 + g.cluster_size;
    while (rp3 < rp3_end) {
        rp3[0] = 0xe5;
        rp3 += 32;
    }

    uint8_t *cp = cluster_ptr(&d, &g, 4);
    const char itunes_short[11] = "ITUNES     ";
    write_short_entry(&cp, itunes_short, 0x10, 5, 0);
    uint8_t *cp_end = cluster_ptr(&d, &g, 4) + g.cluster_size;
    while (cp < cp_end) {
        cp[0] = 0xe5;
        cp += 32;
    }

    uint8_t *ip = cluster_ptr(&d, &g, 5);
    const char db_short[11] = "ITUNESDB   ";
    write_short_entry(&ip, db_short, 0x20, 6, 4096); /* larger than 2 clusters, forces cycle hit */

    uint8_t *c6 = cluster_ptr(&d, &g, 6);
    write_mhbd(c6, 0x68, 0x33);

    fat_patch_report_t rep;
    int rc = fat_patch_apply(mem_read, mem_write, &d, d.size, &rep);
    assert(rc == 0);
    assert(rep.patched_hash58 == 1);
    uint8_t zeros[20] = {0};
    assert(memcmp(c6 + 0x58, zeros, 20) == 0);

    free(d.data);
}

static void test_vbr_edge_cases(void) {
    /* bps == 0 defaults to 512 and patches backup VBR at bk * 512. */
    mem_disk_t d = make_synthetic_disk(8, 4, 12, 16, 0x0b);
    uint64_t fat_base = 12u * DEV_BS;
    put_u16le(d.data + fat_base + 0x0b, 0);
    fat_patch_report_t rep;
    assert(fat_patch_apply(mem_read, mem_write, &d, d.size, &rep) == 0);
    assert(rep.patched_fat == 1);
    assert(memcmp(d.data + fat_base + 0x34, "FAT", 3) == 0);
    assert(memcmp(d.data + fat_base + 6u * SECTOR_SZ + 0x34, "FAT", 3) == 0);
    assert(d.write_calls == 2);
    free(d.data);

    /* Primary already marked "FAT", only backup missing -> patched_fat == 1, 1 write. */
    d = make_synthetic_disk(8, 4, 12, 16, 0x0b);
    fat_base = 12u * DEV_BS;
    memcpy(d.data + fat_base + 0x34, "FAT", 3);
    assert(fat_patch_apply(mem_read, mem_write, &d, d.size, &rep) == 0);
    assert(rep.patched_fat == 1);
    assert(memcmp(d.data + fat_base + 6u * SECTOR_SZ + 0x34, "FAT", 3) == 0);
    assert(d.write_calls == 1);
    free(d.data);

    /* Backup sector (bk = 6) lacking 0x55 0xaa signature is skipped untouched; primary patched. */
    d = make_synthetic_disk(8, 4, 12, 16, 0x0b);
    fat_base = 12u * DEV_BS;
    uint8_t *bad_bk = d.data + fat_base + 6u * SECTOR_SZ;
    bad_bk[0x34] = 'X';
    bad_bk[0x35] = 'Y';
    bad_bk[0x36] = 'Z';
    bad_bk[0x1ff] = 0x00;
    assert(fat_patch_apply(mem_read, mem_write, &d, d.size, &rep) == 0);
    assert(rep.patched_fat == 1);
    assert(memcmp(d.data + fat_base + 0x34, "FAT", 3) == 0);
    assert(memcmp(bad_bk + 0x34, "XYZ", 3) == 0);
    assert(d.write_calls == 1);
    free(d.data);

    /* Out-of-partition bk sector is safely skipped while primary is still patched. */
    d = make_synthetic_disk(8, 4, 12, 16, 0x0b);
    fat_base = 12u * DEV_BS;
    put_u16le(d.data + fat_base + 0x32, 200);
    assert(fat_patch_apply(mem_read, mem_write, &d, d.size, &rep) == 0);
    assert(rep.patched_fat == 1);
    assert(d.write_calls == 1);
    free(d.data);

    /* Invalid VBR signature returns error with zero writes. */
    d = make_synthetic_disk(8, 4, 12, 16, 0x0b);
    fat_base = 12u * DEV_BS;
    d.data[fat_base + 0x1ff] = 0x00;
    assert(fat_patch_apply(mem_read, mem_write, &d, d.size, &rep) < 0);
    assert(d.write_calls == 0);
    free(d.data);
}

static void test_never_writes_outside_partition_or_when_disabled(void) {
    /* Invalid MBR signature. */
    mem_disk_t d = make_synthetic_disk(8, 4, 12, 16, 0x0b);
    d.data[0x1ff] = 0x00;
    fat_patch_report_t rep;
    assert(fat_patch_apply(mem_read, mem_write, &d, d.size, &rep) < 0);
    assert(d.write_calls == 0);
    free(d.data);

    /* Missing FAT32 entry (only firmware entry 0). */
    d = make_synthetic_disk(8, 4, 12, 16, 0x00);
    assert(fat_patch_apply(mem_read, mem_write, &d, d.size, &rep) < 0);
    assert(d.write_calls == 0);
    free(d.data);

    /* Out-of-bounds FAT32 partition extending past disk_size. */
    d = make_synthetic_disk(8, 4, 12, 16, 0x0b);
    write_mbr_entry(d.data, 1, 0x0b, 12, 100);
    assert(fat_patch_apply(mem_read, mem_write, &d, d.size, &rep) < 0);
    assert(d.write_calls == 0);
    free(d.data);

    /* Firmware partition containing "mhbd" must never be touched. */
    d = make_synthetic_disk(8, 4, 12, 16, 0x0b);
    uint8_t *fw_mhbd = d.data + 8u * DEV_BS + 0x100;
    write_mhbd(fw_mhbd, 0x68, 0x77);
    assert(fat_patch_apply(mem_read, mem_write, &d, d.size, &rep) == 0);
    for (int i = 0; i < 20; i++) {
        assert(fw_mhbd[0x58 + i] == 0x77);
    }
    free(d.data);

    /* NULL callbacks return error cleanly. */
    assert(fat_patch_apply(NULL, mem_write, NULL, 4096, &rep) < 0);
    assert(fat_patch_apply(mem_read, NULL, NULL, 4096, &rep) < 0);
}

int main(void) {
    test_patches_bpb_primary_and_backup();
    test_skips_already_patched_bpb();
    test_fat32_tree_lfn_fragmented_chain_and_unrelated_mhbd();
    test_short_alias_fallback_and_fat_cycles_terminate();
    test_vbr_edge_cases();
    test_never_writes_outside_partition_or_when_disabled();
    printf("test_fat_patch: all tests passed\n");
    return 0;
}
