#include "fat_patch.h"

#include <ctype.h>
#include <errno.h>
#include <stdbool.h>
#include <stdlib.h>
#include <string.h>

#define FAT_PATCH_DEV_BS 4096u
#define FAT_PATCH_MBR_SIZE 512u
#define FAT_PATCH_VBR_MARKER_OFF 0x34u
#define FAT_PATCH_VBR_MARKER_LEN 3u
#define FAT_PATCH_DIR_ENT_SIZE 32u
#define FAT_PATCH_MHBD_SIZE 0x6cu
#define FAT_PATCH_MHBD_OVERLAP (FAT_PATCH_MHBD_SIZE - 1u)
#define FAT_PATCH_HASH58_OFF 0x58u
#define FAT_PATCH_HASH58_LEN 20u
#define FAT_PATCH_EOC 0x0ffffff8u
#define FAT_PATCH_BAD_CLUS 0x0ffffff7u
#define FAT_PATCH_CLUS_MASK 0x0fffffffu
#define FAT_PATCH_MAX_DIR_CLUSTERS 4096u
#define FAT_PATCH_MAX_FILE_CLUSTERS 65536u
#define FAT_PATCH_MAX_MATCHES 64u
#define FAT_PATCH_MAX_ITUNESDB_BYTES (256u * 1024u * 1024u)

typedef struct fat32_bpb {
    uint64_t part_off;
    uint64_t part_len;
    uint32_t bps;
    uint32_t spc;
    uint32_t cluster_size;
    uint64_t fat_off;
    uint64_t fat_bytes;
    uint64_t data_off;
    uint32_t max_clusters_in_fat;
    uint32_t data_clusters;
    uint32_t root_cluster;
} fat32_bpb_t;

typedef struct clus_set {
    uint32_t *slots;
    size_t cap;
    size_t count;
} clus_set_t;

typedef struct dir_match {
    uint32_t first_cluster;
    uint32_t file_size;
} dir_match_t;

typedef struct dir_match_list {
    dir_match_t items[FAT_PATCH_MAX_MATCHES];
    size_t count;
} dir_match_list_t;

typedef struct lfn_state {
    bool valid;
    uint8_t expected_seq;
    uint8_t max_seq;
    uint8_t cksum;
    uint16_t chars[260];
} lfn_state_t;

typedef bool (*name_match_fn)(bool is_dir,
                              bool has_lfn,
                              const char *lfn_name,
                              const char *short_name);

static uint16_t read_u16le(const uint8_t *p) {
    return (uint16_t)p[0] | ((uint16_t)p[1] << 8);
}

static uint32_t read_u32le(const uint8_t *p) {
    return (uint32_t)p[0] |
           ((uint32_t)p[1] << 8) |
           ((uint32_t)p[2] << 16) |
           ((uint32_t)p[3] << 24);
}

static bool is_power_of_two(uint32_t v) {
    return v != 0 && (v & (v - 1u)) == 0;
}

static bool eq_ci(const char *a, const char *b) {
    while (*a && *b) {
        if (tolower((unsigned char)*a) != tolower((unsigned char)*b)) {
            return false;
        }
        a++;
        b++;
    }
    return *a == '\0' && *b == '\0';
}

static bool starts_with_ci(const char *s, const char *prefix) {
    while (*prefix) {
        if (*s == '\0' ||
            tolower((unsigned char)*s) != tolower((unsigned char)*prefix)) {
            return false;
        }
        s++;
        prefix++;
    }
    return true;
}

static bool clus_set_init(clus_set_t *set, size_t initial_cap) {
    memset(set, 0, sizeof(*set));
    set->slots = (uint32_t *)calloc(initial_cap, sizeof(uint32_t));
    if (!set->slots) {
        return false;
    }
    set->cap = initial_cap;
    return true;
}

static void clus_set_free(clus_set_t *set) {
    free(set->slots);
    set->slots = NULL;
    set->cap = 0;
    set->count = 0;
}

static int clus_set_grow(clus_set_t *set) {
    if (set->cap > SIZE_MAX / 2u) {
        return -ENOMEM;
    }
    size_t new_cap = set->cap * 2u;
    uint32_t *new_slots = (uint32_t *)calloc(new_cap, sizeof(uint32_t));
    if (!new_slots) {
        return -ENOMEM;
    }
    size_t mask = new_cap - 1u;
    for (size_t i = 0; i < set->cap; i++) {
        uint32_t v = set->slots[i];
        if (v == 0) {
            continue;
        }
        size_t idx = ((size_t)v * 2654435761u) & mask;
        while (new_slots[idx] != 0) {
            idx = (idx + 1u) & mask;
        }
        new_slots[idx] = v;
    }
    free(set->slots);
    set->slots = new_slots;
    set->cap = new_cap;
    return 0;
}

/* Returns 1 if inserted (first visit), 0 if already seen (cycle), < 0 on OOM. */
static int clus_set_insert(clus_set_t *set, uint32_t cluster) {
    if (set->count * 2u >= set->cap) {
        int rc = clus_set_grow(set);
        if (rc != 0) {
            return rc;
        }
    }
    size_t mask = set->cap - 1u;
    size_t idx = ((size_t)cluster * 2654435761u) & mask;
    while (set->slots[idx] != 0) {
        if (set->slots[idx] == cluster) {
            return 0;
        }
        idx = (idx + 1u) & mask;
    }
    set->slots[idx] = cluster;
    set->count++;
    return 1;
}

static uint8_t fat_lfn_checksum(const uint8_t short_name[11]) {
    uint8_t sum = 0;
    for (int i = 0; i < 11; i++) {
        sum = (uint8_t)(((sum & 1u) ? 0x80u : 0u) + (sum >> 1) + short_name[i]);
    }
    return sum;
}

static void decode_short_name(const uint8_t ent[FAT_PATCH_DIR_ENT_SIZE], char out[13]) {
    int n = 0;
    int base_end = 8;
    while (base_end > 0 && ent[base_end - 1] == ' ') {
        base_end--;
    }
    for (int i = 0; i < base_end; i++) {
        uint8_t c = ent[i];
        if (i == 0 && c == 0x05u) {
            c = 0xe5u;
        }
        out[n++] = (c < 0x80u) ? (char)c : '?';
    }
    int ext_end = 3;
    while (ext_end > 0 && ent[8 + ext_end - 1] == ' ') {
        ext_end--;
    }
    if (ext_end > 0) {
        out[n++] = '.';
        for (int i = 0; i < ext_end; i++) {
            uint8_t c = ent[8 + i];
            out[n++] = (c < 0x80u) ? (char)c : '?';
        }
    }
    out[n] = '\0';
}

static void lfn_feed(lfn_state_t *lfn, const uint8_t ent[FAT_PATCH_DIR_ENT_SIZE]) {
    uint8_t ord = ent[0];
    bool is_last = (ord & 0x40u) != 0;
    uint8_t seq = (uint8_t)(ord & 0x1fu);

    if (seq < 1u || seq > 20u || ent[12] != 0u || read_u16le(ent + 26) != 0u) {
        lfn->valid = false;
        return;
    }

    uint8_t cksum = ent[13];
    if (is_last) {
        memset(lfn, 0, sizeof(*lfn));
        lfn->valid = true;
        lfn->expected_seq = seq;
        lfn->max_seq = seq;
        lfn->cksum = cksum;
    } else if (!lfn->valid || seq != lfn->expected_seq || cksum != lfn->cksum) {
        lfn->valid = false;
        return;
    }

    static const uint8_t offsets[13] = {
        1, 3, 5, 7, 9,
        14, 16, 18, 20, 22, 24,
        28, 30
    };
    size_t base = (size_t)(seq - 1u) * 13u;
    for (size_t i = 0; i < 13u; i++) {
        lfn->chars[base + i] = read_u16le(ent + offsets[i]);
    }
    lfn->expected_seq = (uint8_t)(seq - 1u);
}

static void lfn_to_ascii(const lfn_state_t *lfn, char out[261]) {
    size_t limit = (size_t)lfn->max_seq * 13u;
    if (limit > 260u) {
        limit = 260u;
    }
    size_t n = 0;
    for (size_t i = 0; i < limit; i++) {
        uint16_t ch = lfn->chars[i];
        if (ch == 0x0000u || ch == 0xffffu) {
            break;
        }
        out[n++] = (ch < 0x80u) ? (char)ch : '?';
    }
    out[n] = '\0';
}

static bool match_ipod_control(bool is_dir, bool has_lfn, const char *lfn_name, const char *short_name) {
    if (!is_dir) {
        return false;
    }
    if (has_lfn) {
        return eq_ci(lfn_name, "iPod_Control");
    }
    return eq_ci(short_name, "IPOD_C~1") || eq_ci(short_name, "IPOD_CON");
}

static bool match_itunes_dir(bool is_dir, bool has_lfn, const char *lfn_name, const char *short_name) {
    if (!is_dir) {
        return false;
    }
    if (has_lfn) {
        return eq_ci(lfn_name, "iTunes");
    }
    return eq_ci(short_name, "ITUNES");
}

static bool match_itunes_db_file(bool is_dir, bool has_lfn, const char *lfn_name, const char *short_name) {
    if (is_dir) {
        return false;
    }
    if (has_lfn) {
        return eq_ci(lfn_name, "iTunesDB") ||
               eq_ci(lfn_name, "iTunesCDB") ||
               starts_with_ci(lfn_name, "iTunesDB.") ||
               starts_with_ci(lfn_name, "iTunesCDB.");
    }
    return eq_ci(short_name, "ITUNESDB") ||
           eq_ci(short_name, "ITUNECDB") ||
           eq_ci(short_name, "ITUNES~1") ||
           eq_ci(short_name, "ITUNES~2");
}

static bool cluster_is_valid(const fat32_bpb_t *bpb, uint32_t cluster) {
    return cluster >= 2u &&
           cluster < bpb->max_clusters_in_fat &&
           (cluster - 2u) < bpb->data_clusters;
}

static uint64_t cluster_disk_offset(const fat32_bpb_t *bpb, uint32_t cluster) {
    return bpb->part_off + bpb->data_off + (uint64_t)(cluster - 2u) * (uint64_t)bpb->cluster_size;
}

static bool parse_fat32_bpb(const uint8_t vbr[FAT_PATCH_MBR_SIZE],
                            uint64_t part_off,
                            uint64_t part_len,
                            fat32_bpb_t *out) {
    memset(out, 0, sizeof(*out));

    uint32_t bps = read_u16le(vbr + 0x0bu);
    uint32_t spc = vbr[0x0du];
    uint32_t rsvd = read_u16le(vbr + 0x0eu);
    uint32_t num_fats = vbr[0x10u];
    uint32_t root_ent_cnt = read_u16le(vbr + 0x11u);
    uint32_t fat_sz16 = read_u16le(vbr + 0x16u);
    uint32_t fat_sz32 = read_u32le(vbr + 0x24u);
    uint32_t root_clus = read_u32le(vbr + 0x2cu) & FAT_PATCH_CLUS_MASK;

    if (bps < 512u || bps > 4096u || !is_power_of_two(bps)) {
        return false;
    }
    if (spc == 0u || spc > 128u || !is_power_of_two(spc)) {
        return false;
    }
    if (rsvd == 0u || num_fats == 0u || root_ent_cnt != 0u || fat_sz16 != 0u || fat_sz32 == 0u) {
        return false;
    }

    uint64_t cluster_size = (uint64_t)bps * (uint64_t)spc;
    uint64_t fat_off = (uint64_t)rsvd * (uint64_t)bps;
    if (fat_off >= part_len) {
        return false;
    }
    if (fat_sz32 > UINT64_MAX / bps) {
        return false;
    }
    uint64_t fat_bytes = (uint64_t)fat_sz32 * (uint64_t)bps;
    if (fat_bytes == 0u || num_fats > UINT64_MAX / fat_bytes) {
        return false;
    }
    uint64_t all_fats_bytes = (uint64_t)num_fats * fat_bytes;
    if (all_fats_bytes > part_len - fat_off) {
        return false;
    }

    uint64_t data_off = fat_off + all_fats_bytes;
    uint64_t data_bytes = part_len - data_off;
    uint64_t max_clusters_in_fat_u64 = fat_bytes / 4u;
    uint64_t data_clusters_u64 = data_bytes / cluster_size;

    out->part_off = part_off;
    out->part_len = part_len;
    out->bps = bps;
    out->spc = spc;
    out->cluster_size = (uint32_t)cluster_size;
    out->fat_off = fat_off;
    out->fat_bytes = fat_bytes;
    out->data_off = data_off;
    out->max_clusters_in_fat = (max_clusters_in_fat_u64 > UINT32_MAX)
                                   ? UINT32_MAX
                                   : (uint32_t)max_clusters_in_fat_u64;
    out->data_clusters = (data_clusters_u64 > UINT32_MAX)
                             ? UINT32_MAX
                             : (uint32_t)data_clusters_u64;
    out->root_cluster = root_clus;

    return cluster_is_valid(out, root_clus);
}

static int fat_next_cluster(fat_io_read_fn read_fn,
                            void *ctx,
                            const fat32_bpb_t *bpb,
                            uint32_t cluster,
                            uint32_t *out_next) {
    *out_next = 0;
    if (cluster >= bpb->max_clusters_in_fat) {
        return 0;
    }
    uint8_t entry[4];
    uint64_t off = bpb->part_off + bpb->fat_off + (uint64_t)cluster * 4u;
    int rc = read_fn(ctx, off, entry, sizeof(entry));
    if (rc != 0) {
        return rc;
    }
    uint32_t val = read_u32le(entry) & FAT_PATCH_CLUS_MASK;
    if (val >= FAT_PATCH_EOC || val == FAT_PATCH_BAD_CLUS || !cluster_is_valid(bpb, val)) {
        *out_next = 0;
        return 0;
    }
    *out_next = val;
    return 0;
}

static int find_fat32_partition(const uint8_t mbr[FAT_PATCH_MBR_SIZE],
                                uint64_t disk_size,
                                uint64_t *out_off,
                                uint64_t *out_len) {
    if (mbr[0x1fe] != 0x55 || mbr[0x1ff] != 0xaa) {
        return -EINVAL;
    }

    for (int i = 0; i < 4; i++) {
        const uint8_t *ent = mbr + 0x1be + 16 * i;
        uint8_t ptype = ent[4];
        if (ptype != 0x0b && ptype != 0x0c) {
            continue;
        }
        uint32_t lba = read_u32le(ent + 8);
        uint32_t cnt = read_u32le(ent + 12);
        if (lba == 0 || cnt == 0) {
            return -EINVAL;
        }
        _Static_assert((uint64_t)UINT32_MAX <= UINT64_MAX / FAT_PATCH_DEV_BS,
                       "4K block multiplication overflow");
        uint64_t part_off = (uint64_t)lba * FAT_PATCH_DEV_BS;
        uint64_t part_len = (uint64_t)cnt * FAT_PATCH_DEV_BS;
        if (part_off > disk_size || part_len > disk_size - part_off) {
            return -EINVAL;
        }
        *out_off = part_off;
        *out_len = part_len;
        return 0;
    }

    return -ENOENT;
}

static int patch_vbr_marker(fat_io_read_fn read_fn,
                            fat_io_write_fn write_fn,
                            void *ctx,
                            uint64_t part_off,
                            uint64_t part_len,
                            uint8_t out_vbr[FAT_PATCH_MBR_SIZE],
                            fat_patch_report_t *report) {
    if (part_len < FAT_PATCH_MBR_SIZE) {
        return -EINVAL;
    }

    int rc = read_fn(ctx, part_off, out_vbr, FAT_PATCH_MBR_SIZE);
    if (rc != 0) {
        return rc;
    }
    if (out_vbr[0x1fe] != 0x55 || out_vbr[0x1ff] != 0xaa) {
        return -EINVAL;
    }

    uint16_t bps = read_u16le(out_vbr + 0x0b);
    if (bps == 0) {
        bps = 512u;
    }
    if (bps < 512u || (bps & (bps - 1u)) != 0 || bps > 4096u) {
        return -EINVAL;
    }

    static const uint8_t fat_marker[FAT_PATCH_VBR_MARKER_LEN] = {'F', 'A', 'T'};
    bool any_patched = false;

    if (memcmp(out_vbr + FAT_PATCH_VBR_MARKER_OFF, fat_marker, sizeof(fat_marker)) != 0) {
        rc = write_fn(ctx, part_off + FAT_PATCH_VBR_MARKER_OFF, fat_marker, sizeof(fat_marker));
        if (rc != 0) {
            return rc;
        }
        report->bytes_written += sizeof(fat_marker);
        any_patched = true;
    }

    uint16_t bk = read_u16le(out_vbr + 0x32);
    if (bk != 0) {
        uint64_t bk_off = (uint64_t)bk * (uint64_t)bps;
        if (bk_off <= part_len && FAT_PATCH_MBR_SIZE <= part_len - bk_off) {
            uint8_t bk_vbr[FAT_PATCH_MBR_SIZE];
            rc = read_fn(ctx, part_off + bk_off, bk_vbr, sizeof(bk_vbr));
            if (rc != 0) {
                return rc;
            }
            if (bk_vbr[0x1fe] == 0x55 && bk_vbr[0x1ff] == 0xaa &&
                memcmp(bk_vbr + FAT_PATCH_VBR_MARKER_OFF, fat_marker, sizeof(fat_marker)) != 0) {
                rc = write_fn(ctx,
                              part_off + bk_off + FAT_PATCH_VBR_MARKER_OFF,
                              fat_marker,
                              sizeof(fat_marker));
                if (rc != 0) {
                    return rc;
                }
                report->bytes_written += sizeof(fat_marker);
                any_patched = true;
            }
        }
    }

    report->patched_fat = any_patched ? 1 : 0;
    return 0;
}

static int collect_dir_matches(fat_io_read_fn read_fn,
                               void *ctx,
                               const fat32_bpb_t *bpb,
                               uint32_t start_cluster,
                               name_match_fn matcher,
                               dir_match_list_t *matches) {
    matches->count = 0;
    if (!cluster_is_valid(bpb, start_cluster)) {
        return 0;
    }

    uint8_t *buf = (uint8_t *)malloc(bpb->cluster_size);
    if (!buf) {
        return -ENOMEM;
    }
    clus_set_t visited;
    if (!clus_set_init(&visited, 64u)) {
        free(buf);
        return -ENOMEM;
    }

    lfn_state_t lfn;
    memset(&lfn, 0, sizeof(lfn));

    uint32_t cur = start_cluster;
    bool end_of_dir = false;
    int rc = 0;

    while (cur != 0 && !end_of_dir && visited.count < FAT_PATCH_MAX_DIR_CLUSTERS) {
        int ins = clus_set_insert(&visited, cur);
        if (ins < 0) {
            rc = ins;
            break;
        }
        if (ins == 0) {
            break;
        }

        rc = read_fn(ctx, cluster_disk_offset(bpb, cur), buf, bpb->cluster_size);
        if (rc != 0) {
            break;
        }

        for (size_t off = 0; off + FAT_PATCH_DIR_ENT_SIZE <= bpb->cluster_size;
             off += FAT_PATCH_DIR_ENT_SIZE) {
            const uint8_t *ent = buf + off;
            if (ent[0] == 0x00u) {
                end_of_dir = true;
                break;
            }
            if (ent[0] == 0xe5u) {
                lfn.valid = false;
                continue;
            }

            uint8_t attr = ent[11];
            if (attr == 0x0fu) {
                lfn_feed(&lfn, ent);
                continue;
            }

            bool has_lfn = lfn.valid && lfn.expected_seq == 0u &&
                           lfn.cksum == fat_lfn_checksum(ent);
            char lfn_name[261];
            if (has_lfn) {
                lfn_to_ascii(&lfn, lfn_name);
            } else {
                lfn_name[0] = '\0';
            }
            lfn.valid = false;

            if ((attr & 0x08u) != 0u) {
                continue;
            }

            char short_name[13];
            decode_short_name(ent, short_name);
            if (strcmp(short_name, ".") == 0 || strcmp(short_name, "..") == 0) {
                continue;
            }

            bool is_dir = (attr & 0x10u) != 0u;
            if (matcher(is_dir, has_lfn, lfn_name, short_name)) {
                uint32_t first_clus = (((uint32_t)read_u16le(ent + 20) << 16) |
                                       (uint32_t)read_u16le(ent + 26)) &
                                      FAT_PATCH_CLUS_MASK;
                uint32_t file_size = read_u32le(ent + 28);
                if (cluster_is_valid(bpb, first_clus) &&
                    matches->count < FAT_PATCH_MAX_MATCHES) {
                    matches->items[matches->count].first_cluster = first_clus;
                    matches->items[matches->count].file_size = file_size;
                    matches->count++;
                }
            }
        }

        if (end_of_dir) {
            break;
        }
        uint32_t next = 0;
        rc = fat_next_cluster(read_fn, ctx, bpb, cur, &next);
        if (rc != 0) {
            break;
        }
        cur = next;
    }

    clus_set_free(&visited);
    free(buf);
    return rc;
}

static int write_file_span(fat_io_write_fn write_fn,
                           void *ctx,
                           uint64_t prev_off,
                           size_t carry,
                           uint64_t cur_off,
                           size_t buf_pos,
                           const uint8_t *data,
                           size_t len,
                           fat_patch_report_t *report) {
    size_t done = 0;
    if (buf_pos < carry) {
        size_t part1 = carry - buf_pos;
        if (part1 > len) {
            part1 = len;
        }
        int rc = write_fn(ctx, prev_off + (uint64_t)buf_pos, data, part1);
        if (rc != 0) {
            return rc;
        }
        report->bytes_written += part1;
        done = part1;
    }
    if (done < len) {
        size_t cur_pos = (buf_pos + done) - carry;
        size_t part2 = len - done;
        int rc = write_fn(ctx, cur_off + (uint64_t)cur_pos, data + done, part2);
        if (rc != 0) {
            return rc;
        }
        report->bytes_written += part2;
    }
    return 0;
}

static int scan_file_hash58(fat_io_read_fn read_fn,
                            fat_io_write_fn write_fn,
                            void *ctx,
                            const fat32_bpb_t *bpb,
                            uint32_t first_cluster,
                            uint32_t file_size,
                            fat_patch_report_t *report) {
    static const uint8_t zeros[FAT_PATCH_HASH58_LEN] = {0};

    if (file_size < FAT_PATCH_MHBD_SIZE || !cluster_is_valid(bpb, first_cluster)) {
        return 0;
    }

    uint8_t *buf = (uint8_t *)malloc((size_t)bpb->cluster_size + FAT_PATCH_MHBD_OVERLAP);
    if (!buf) {
        return -ENOMEM;
    }
    clus_set_t visited;
    if (!clus_set_init(&visited, 64u)) {
        free(buf);
        return -ENOMEM;
    }

    uint64_t remaining = (file_size > FAT_PATCH_MAX_ITUNESDB_BYTES)
                             ? FAT_PATCH_MAX_ITUNESDB_BYTES
                             : file_size;
    uint32_t cur = first_cluster;
    uint64_t prev_off = 0;
    size_t carry = 0;
    int rc = 0;

    while (cur != 0 && remaining > 0 && visited.count < FAT_PATCH_MAX_FILE_CLUSTERS) {
        int ins = clus_set_insert(&visited, cur);
        if (ins < 0) {
            rc = ins;
            break;
        }
        if (ins == 0) {
            break;
        }

        uint64_t cur_off = cluster_disk_offset(bpb, cur);
        size_t cur_len = (remaining < bpb->cluster_size) ? (size_t)remaining : (size_t)bpb->cluster_size;
        rc = read_fn(ctx, cur_off, buf + carry, cur_len);
        if (rc != 0) {
            break;
        }
        remaining -= cur_len;

        size_t buf_len = carry + cur_len;
        size_t i = 0;
        while (i + FAT_PATCH_MHBD_SIZE <= buf_len) {
            size_t search_len = (buf_len - FAT_PATCH_MHBD_SIZE + 1u) - i;
            const uint8_t *hit = (const uint8_t *)memchr(buf + i, 'm', search_len);
            if (!hit) {
                break;
            }
            i = (size_t)(hit - buf);
            if (memcmp(hit, "mhbd", 4) != 0) {
                i += 1u;
                continue;
            }

            uint32_t hdrlen = read_u32le(hit + 4);
            if (hdrlen < 0x40u || hdrlen > 0x400u) {
                report->skipped_fake_mhbd++;
                i += 4u;
                continue;
            }

            if (memcmp(hit + FAT_PATCH_HASH58_OFF, zeros, sizeof(zeros)) != 0) {
                rc = write_file_span(write_fn, ctx, prev_off, carry, cur_off,
                                     i + FAT_PATCH_HASH58_OFF, zeros, sizeof(zeros), report);
                if (rc != 0) {
                    goto out;
                }
                memset(buf + i + FAT_PATCH_HASH58_OFF, 0, sizeof(zeros));
                report->patched_hash58++;
            }

            i += 4u;
        }

        if (remaining == 0) {
            break;
        }

        uint32_t next = 0;
        rc = fat_next_cluster(read_fn, ctx, bpb, cur, &next);
        if (rc != 0) {
            break;
        }
        if (next == 0) {
            break;
        }

        /* Since bpb->cluster_size >= 512 > FAT_PATCH_MHBD_OVERLAP and remaining > 0,
         * cur_len == bpb->cluster_size, so the kept overlap lies strictly in cur_cluster. */
        size_t keep = FAT_PATCH_MHBD_OVERLAP;
        prev_off = cur_off + (uint64_t)(cur_len - keep);
        memmove(buf, buf + carry + (cur_len - keep), keep);
        carry = keep;
        cur = next;
    }

out:
    clus_set_free(&visited);
    free(buf);
    return rc;
}

static int scan_itunesdb_hash58(fat_io_read_fn read_fn,
                                fat_io_write_fn write_fn,
                                void *ctx,
                                const fat32_bpb_t *bpb,
                                fat_patch_report_t *report) {
    dir_match_list_t ctrl_dirs;
    int rc = collect_dir_matches(read_fn, ctx, bpb, bpb->root_cluster,
                                 match_ipod_control, &ctrl_dirs);
    if (rc != 0) {
        return rc;
    }

    for (size_t i = 0; i < ctrl_dirs.count; i++) {
        dir_match_list_t itunes_dirs;
        rc = collect_dir_matches(read_fn, ctx, bpb, ctrl_dirs.items[i].first_cluster,
                                 match_itunes_dir, &itunes_dirs);
        if (rc != 0) {
            return rc;
        }

        for (size_t j = 0; j < itunes_dirs.count; j++) {
            dir_match_list_t db_files;
            rc = collect_dir_matches(read_fn, ctx, bpb, itunes_dirs.items[j].first_cluster,
                                     match_itunes_db_file, &db_files);
            if (rc != 0) {
                return rc;
            }

            for (size_t k = 0; k < db_files.count; k++) {
                rc = scan_file_hash58(read_fn, write_fn, ctx, bpb,
                                      db_files.items[k].first_cluster,
                                      db_files.items[k].file_size,
                                      report);
                if (rc != 0) {
                    return rc;
                }
            }
        }
    }

    return 0;
}

int fat_patch_apply(fat_io_read_fn read_fn,
                    fat_io_write_fn write_fn,
                    void *ctx,
                    uint64_t disk_size,
                    fat_patch_report_t *out) {
    fat_patch_report_t report;
    memset(&report, 0, sizeof(report));
    if (out) {
        *out = report;
    }

    if (!read_fn || !write_fn || disk_size < FAT_PATCH_DEV_BS) {
        return -EINVAL;
    }

    uint8_t mbr[FAT_PATCH_MBR_SIZE];
    int rc = read_fn(ctx, 0, mbr, sizeof(mbr));
    if (rc != 0) {
        return rc;
    }

    uint64_t part_off = 0;
    uint64_t part_len = 0;
    rc = find_fat32_partition(mbr, disk_size, &part_off, &part_len);
    if (rc != 0) {
        return rc;
    }

    report.part_offset = part_off;
    report.part_length = part_len;

    uint8_t vbr[FAT_PATCH_MBR_SIZE];
    rc = patch_vbr_marker(read_fn, write_fn, ctx, part_off, part_len, vbr, &report);
    if (rc != 0) {
        return rc;
    }

    fat32_bpb_t bpb;
    if (parse_fat32_bpb(vbr, part_off, part_len, &bpb)) {
        rc = scan_itunesdb_hash58(read_fn, write_fn, ctx, &bpb, &report);
        if (rc != 0) {
            return rc;
        }
    }

    if (out) {
        *out = report;
    }
    return 0;
}
