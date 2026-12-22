#ifndef LIEPOD_FAT_PATCH_H
#define LIEPOD_FAT_PATCH_H

#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

/* Returns 0 on success, negative errno-style code on failure. */
typedef int (*fat_io_read_fn)(void *ctx, uint64_t offset, void *buf, size_t len);
typedef int (*fat_io_write_fn)(void *ctx, uint64_t offset, const void *buf, size_t len);

typedef struct fat_patch_report {
    uint64_t part_offset;     /* byte offset of FAT32 partition start */
    uint64_t part_length;     /* byte length of FAT32 partition */
    int patched_fat;          /* 1 if primary and/or backup VBR received "FAT", else 0 */
    int patched_hash58;       /* count of valid mhbd headers whose hash58 was zeroed */
    int skipped_fake_mhbd;    /* count of "mhbd" hits rejected by hdrlen check */
    uint64_t bytes_written;   /* total bytes written via write callback */
} fat_patch_report_t;

/* Patches a 4K-unit-MBR iPod Classic 6G disk image via IO callbacks:
 * 1) Writes "FAT" at BPB+0x34 in primary and backup VBR when absent.
 * 2) Walks the FAT32 directory tree to locate iPod_Control/iTunes/iTunesDB
 *    and iTunesCDB (plus .ext copies) and zeroes non-zero 20-byte hash58
 *    (mhbd+0x58) on valid mhbd headers inside those files only.
 *
 * Returns 0 on success, or negative errno (< 0) on invalid MBR, missing FAT32
 * partition, out-of-bounds geometry, or IO failure. */
int fat_patch_apply(fat_io_read_fn read_fn,
                    fat_io_write_fn write_fn,
                    void *ctx,
                    uint64_t disk_size,
                    fat_patch_report_t *out);

#ifdef __cplusplus
}
#endif

#endif /* LIEPOD_FAT_PATCH_H */
