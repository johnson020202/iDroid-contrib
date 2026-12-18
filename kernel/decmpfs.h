// SPDX-License-Identifier: GPL-3.0-or-later

#pragma once

#include <sys/stat.h>
#include <sys/types.h>

#include <cstddef>
#include <cstdint>
#include <cstring>

namespace idroid::decmpfs {

// AppleFSCompression (decmpfs) header magic ("cmpf", little-endian) and chunk size.
inline constexpr uint32_t kMagic = 0x636d7066u;
inline constexpr size_t kChunkSize = 65536;

// True when a Darwin extended attribute name is stored in the per-boot fork store rather than
// as a size-limited Linux user.* extended attribute.
inline bool is_resource_fork(const char* name) {
  return name && strcmp(name, "com.apple.ResourceFork") == 0;
}

inline bool is_decmpfs_attr(const char* name) {
  return name && strcmp(name, "com.apple.decmpfs") == 0;
}

// Low-level block decoders for AppleFSCompression codecs:
//   zlib (types 3/4), LZVN (types 7/8), LZFSE (types 11/12), LZBITMAP (types 13/14).
bool decode_zlib(const uint8_t* src, size_t src_len, uint8_t* dst, size_t dst_len);
bool decode_lzvn(const uint8_t* src, size_t src_len, uint8_t* dst, size_t dst_len);
bool decode_lzfse(const uint8_t* src, size_t src_len, uint8_t* dst, size_t dst_len);
bool decode_lzbitmap(const uint8_t* src, size_t src_len, uint8_t* dst, size_t dst_len);

// Decodes a single decmpfs block (inline attribute payload or one resource-fork chunk) of
// compression type `kind` into exactly `dst_len` bytes.
bool decode_block(uint32_t kind, const uint8_t* src, size_t src_len, uint8_t* dst, size_t dst_len);

// Decodes a complete decmpfs file (from its com.apple.decmpfs attribute bytes and, for
// resource-fork types, its staged resource-fork descriptor `rsrc_fd`) into `out_fd`,
// overwriting from offset 0 and truncating to the uncompressed length. Returns 0 or a
// Darwin errno.
int decode_to_fd(const uint8_t* attr, size_t attr_len, int rsrc_fd, int out_fd);

// Positioned ResourceFork and decmpfs extended attribute operations on a held O_PATH (or
// regular) descriptor. Caller holds the inode AttrHold stripe. Returns 0 or a Darwin errno.
int get_attr(int held_fd, bool is_decmpfs, void* buf, size_t size, uint32_t pos, ssize_t* out_len);
int set_attr(int held_fd, bool is_decmpfs, const void* buf, size_t size, uint32_t pos,
             int darwin_opts);
int remove_attr(int held_fd, bool is_decmpfs);
void list_attrs(int held_fd, int darwin_opts, bool* has_rsrc, bool* has_decmpfs);

// Called under AttrHold when chflags/fchflags/FSIOC_CAS_BSDFLAGS sets UF_COMPRESSED on a
// regular file. If a staged com.apple.decmpfs attribute is present, decompresses the file into
// its regular data fork, removes the staged decmpfs/ResourceFork backing files, and sets
// `*materialized = true` so the caller clears UF_COMPRESSED. When no staged decmpfs attribute
// is present, sets `*materialized = false` and returns 0.
int materialize_on_compress(int held_fd, const struct stat& st, bool* materialized);

// Removes any staged ResourceFork / decmpfs backing files for a regular file about to be
// unlinked when it is the final link (st_nlink <= 1).
void cleanup_on_unlink(const char* host_path);

}  // namespace idroid::decmpfs
