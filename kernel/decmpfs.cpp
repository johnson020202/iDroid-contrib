// SPDX-License-Identifier: GPL-3.0-or-later

// Apple File System Compression (decmpfs) and positioned com.apple.ResourceFork backing store.
//
// AppleArchive (AAAssetExtractor / STAEAExtractionPlugin) extracts AFSC-compressed MobileAsset
// payloads (such as UAF_Siri_TextToSpeech .aea archives) by writing compressed chunks via
// positioned fsetxattr("com.apple.ResourceFork", ..., position) and/or an inline
// "com.apple.decmpfs" attribute, truncating the data fork to 0, and committing with
// fchflags(fd, UF_COMPRESSED). Linux extended attributes have neither Darwin's position
// semantics nor capacity for multi-megabyte resource forks, and Linux filesystems do not
// transparently decompress decmpfs on read.
//
// We stage com.apple.ResourceFork and com.apple.decmpfs in per-boot files under
// <path::shm_dir()>/fork/, referenced by 8-byte inode xattrs (user.idroid.rsrc_id and
// user.idroid.decmpfs_id), and transparently materialize the uncompressed payload into the
// regular file's data fork when UF_COMPRESSED is committed.
#include "decmpfs.h"

#include <fcntl.h>
#include <sys/stat.h>
#include <sys/xattr.h>
#include <unistd.h>

#include <algorithm>
#include <atomic>
#include <cerrno>
#include <cstdio>
#include <cstring>
#include <ctime>
#include <vector>

#include "darwin.h"
#include "path.h"

namespace idroid::decmpfs {

namespace {

namespace d = idroid::darwin;

constexpr char kRsrcIdAttr[] = "user.idroid.rsrc_id";
constexpr char kDecmpfsIdAttr[] = "user.idroid.decmpfs_id";

constexpr uint64_t kMaxInlineSize = 64ull << 20;
constexpr uint64_t kMaxUncompressedSize = 512ull << 20;
constexpr size_t kMaxAttrSize = 64u << 20;

// Darwin sys/xattr.h options.
constexpr int kXattrCreate = 0x2;
constexpr int kXattrReplace = 0x4;
constexpr int kXattrShowCompression = 0x20;

inline uint16_t rd_le16(const uint8_t* p) {
  uint16_t v;
  memcpy(&v, p, sizeof v);
  return v;
}

inline uint32_t rd_le24(const uint8_t* p) {
  return static_cast<uint32_t>(p[0]) | (static_cast<uint32_t>(p[1]) << 8) |
         (static_cast<uint32_t>(p[2]) << 16);
}

inline uint32_t rd_le32(const uint8_t* p) {
  uint32_t v;
  memcpy(&v, p, sizeof v);
  return v;
}

inline uint64_t rd_le64(const uint8_t* p) {
  uint64_t v;
  memcpy(&v, p, sizeof v);
  return v;
}

inline uint32_t rd_be32(const uint8_t* p) {
  return (static_cast<uint32_t>(p[0]) << 24) | (static_cast<uint32_t>(p[1]) << 16) |
         (static_cast<uint32_t>(p[2]) << 8) | static_cast<uint32_t>(p[3]);
}

bool in_resource_fork(uint32_t kind) {
  return kind == 4 || kind == 8 || kind == 10 || kind == 12 || kind == 14;
}

bool pread_exact(int fd, void* buf, size_t n, off_t off) {
  auto* p = static_cast<uint8_t*>(buf);
  size_t done = 0;
  while (done < n) {
    ssize_t r = pread(fd, p + done, n - done, off + static_cast<off_t>(done));
    if (r < 0) {
      if (errno == EINTR) continue;
      return false;
    }
    if (r == 0) return false;
    done += static_cast<size_t>(r);
  }
  return true;
}

int pwrite_exact(int fd, const void* buf, size_t n, off_t off) {
  const auto* p = static_cast<const uint8_t*>(buf);
  size_t done = 0;
  while (done < n) {
    ssize_t r = pwrite(fd, p + done, n - done, off + static_cast<off_t>(done));
    if (r < 0) {
      if (errno == EINTR) continue;
      return d::err(errno);
    }
    if (r == 0) return d::EIO_;
    done += static_cast<size_t>(r);
  }
  return 0;
}

// ---- LZBITMAP decoder (decmpfs types 13 and 14) ----------------------------------------

constexpr uint32_t kZbmMagic = 0x094d425au;  // "ZBM\t"
constexpr uint32_t kZbmMaxChunkOut = 0x8000u;
constexpr int kZbmBitmapBase = 3;
constexpr int kZbmBitmapCount = 12;  // indices 3..14
constexpr size_t kZbmBitmapTailBytes = 17;
constexpr size_t kZbmChunkHdrSize = 6;
constexpr size_t kZbmCmpHdrSize = 15;

struct ZbmBitmap {
  uint8_t mask;
  uint8_t period_bytes;
};

struct ZbmNibbleReader {
  const uint8_t* ptr;
  const uint8_t* end;
  bool high;

  bool next(uint8_t* out) {
    if (ptr >= end) return false;
    if (!high) {
      *out = *ptr & 0x0fu;
      high = true;
    } else {
      *out = static_cast<uint8_t>((*ptr >> 4) & 0x0fu);
      high = false;
      ++ptr;
    }
    return true;
  }

  void rewind() {
    if (!high) {
      high = true;
      --ptr;
    } else {
      high = false;
    }
  }
};

// ---- LZVN decoder (decmpfs types 7/8 and LZFSE bvxn blocks) ----------------------------

// Decodes an LZVN byte stream from [src, src+src_len) into dst.
// When `d_prev_io` is non-null, carries the match distance across blocks (for LZFSE).
// Returns true iff end-of-stream (opcode 0x06) was reached with valid bounds.
bool decode_lzvn_stream(const uint8_t* src, size_t src_len, uint8_t* dst_begin, uint8_t* dst,
                        size_t dst_cap, size_t* src_consumed, size_t* dst_produced,
                        size_t* d_prev_io) {
  size_t si = 0;
  size_t di = 0;
  size_t D = d_prev_io ? *d_prev_io : 0;

  auto copy_lit = [&](size_t L) -> bool {
    if (si + L > src_len || di + L > dst_cap) return false;
    if (L) memcpy(dst + di, src + si, L);
    si += L;
    di += L;
    return true;
  };
  auto copy_match = [&](size_t M) -> bool {
    size_t produced_total = static_cast<size_t>((dst - dst_begin)) + di;
    if (D == 0 || D > produced_total || di + M > dst_cap) return false;
    for (size_t i = 0; i < M; ++i) dst[di + i] = dst[di + i - D];
    di += M;
    return true;
  };

  while (si < src_len) {
    uint8_t opc = src[si];

    if (opc == 0x06) {  // eos: 8-byte terminator
      if (src_len - si < 8) return false;
      si += 8;
      if (src_consumed) *src_consumed = si;
      if (dst_produced) *dst_produced = di;
      if (d_prev_io) *d_prev_io = D;
      return true;
    }
    if (opc == 0x0e || opc == 0x16) {  // nop
      ++si;
      continue;
    }
    if (opc >= 0xf1) {  // sml_m: 1111MMMM
      size_t M = opc & 0x0fu;
      ++si;
      if (!copy_match(M)) return false;
      continue;
    }
    if (opc == 0xf0) {  // lrg_m: 11110000 MMMMMMMM
      if (src_len - si < 2) return false;
      size_t M = static_cast<size_t>(src[si + 1]) + 16;
      si += 2;
      if (!copy_match(M)) return false;
      continue;
    }
    if (opc >= 0xe1) {  // sml_l: 1110LLLL LITERAL
      size_t L = opc & 0x0fu;
      ++si;
      if (!copy_lit(L)) return false;
      continue;
    }
    if (opc == 0xe0) {  // lrg_l: 11100000 LLLLLLLL LITERAL
      if (src_len - si < 2) return false;
      size_t L = static_cast<size_t>(src[si + 1]) + 16;
      si += 2;
      if (!copy_lit(L)) return false;
      continue;
    }
    if (opc >= 0xa0 && opc <= 0xbf) {  // med_d: 101LLMMM DDDDDDMM DDDDDDDD LITERAL
      if (src_len - si < 3) return false;
      size_t L = (opc >> 3) & 0x03u;
      uint16_t w = rd_le16(src + si + 1);
      size_t M = (((opc & 0x07u) << 2) | (w & 0x03u)) + 3;
      D = static_cast<size_t>(w >> 2);
      si += 3;
      if (!copy_lit(L) || !copy_match(M)) return false;
      continue;
    }
    // Undefined ranges: 0x70..0x7f, 0xd0..0xdf, and (0x1e, 0x26, 0x2e, 0x36, 0x3e).
    if ((opc >= 0x70 && opc <= 0x7f) || (opc >= 0xd0 && opc <= 0xdf)) return false;
    uint8_t low3 = opc & 0x07u;
    if (low3 == 0x06) {
      if (opc < 0x40) return false;  // 0x1e, 0x26, 0x2e, 0x36, 0x3e are undefined
      // pre_d: LLMMM110 LITERAL
      size_t L = (opc >> 6) & 0x03u;
      size_t M = ((opc >> 3) & 0x07u) + 3;
      ++si;
      if (!copy_lit(L) || !copy_match(M)) return false;
      continue;
    }
    if (low3 == 0x07) {  // lrg_d: LLMMM111 DDDDDDDD DDDDDDDD LITERAL
      if (src_len - si < 3) return false;
      size_t L = (opc >> 6) & 0x03u;
      size_t M = ((opc >> 3) & 0x07u) + 3;
      D = rd_le16(src + si + 1);
      si += 3;
      if (!copy_lit(L) || !copy_match(M)) return false;
      continue;
    }
    // sml_d: LLMMMDDD DDDDDDDD LITERAL
    if (src_len - si < 2) return false;
    size_t L = (opc >> 6) & 0x03u;
    size_t M = ((opc >> 3) & 0x07u) + 3;
    D = (static_cast<size_t>(low3) << 8) | src[si + 1];
    si += 2;
    if (!copy_lit(L) || !copy_match(M)) return false;
  }
  return false;
}

// ---- LZFSE decoder (decmpfs types 11 and 12) -------------------------------------------

constexpr uint32_t kLzfseMagicEos = 0x24787662u;   // "bvx$"
constexpr uint32_t kLzfseMagicRaw = 0x2d787662u;   // "bvx-"
constexpr uint32_t kLzfseMagicV1 = 0x31787662u;    // "bvx1"
constexpr uint32_t kLzfseMagicV2 = 0x32787662u;    // "bvx2"
constexpr uint32_t kLzfseMagicLzvn = 0x6e787662u;  // "bvxn"

constexpr int kLzfseLSyms = 20;
constexpr int kLzfseMSyms = 20;
constexpr int kLzfseDSyms = 64;
constexpr int kLzfseLitSyms = 256;
constexpr int kLzfseLStates = 64;
constexpr int kLzfseMStates = 64;
constexpr int kLzfseDStates = 256;
constexpr int kLzfseLitStates = 1024;
constexpr uint32_t kLzfseMaxMatches = 10000;
constexpr uint32_t kLzfseMaxLiterals = 4 * kLzfseMaxMatches;

constexpr uint8_t kLExtraBits[kLzfseLSyms] = {
    0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 2, 3, 5, 8};
constexpr int32_t kLBaseValue[kLzfseLSyms] = {
    0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 20, 28, 60};
constexpr uint8_t kMExtraBits[kLzfseMSyms] = {
    0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 3, 5, 8, 11};
constexpr int32_t kMBaseValue[kLzfseMSyms] = {
    0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 24, 56, 312};
constexpr uint8_t kDExtraBits[kLzfseDSyms] = {
    0,  0,  0,  0,  1,  1,  1,  1,  2,  2,  2,  2,  3,  3,  3,  3,
    4,  4,  4,  4,  5,  5,  5,  5,  6,  6,  6,  6,  7,  7,  7,  7,
    8,  8,  8,  8,  9,  9,  9,  9,  10, 10, 10, 10, 11, 11, 11, 11,
    12, 12, 12, 12, 13, 13, 13, 13, 14, 14, 14, 14, 15, 15, 15, 15};
constexpr int32_t kDBaseValue[kLzfseDSyms] = {
    0,      1,      2,      3,      4,      6,      8,      10,     12,     16,
    20,     24,     28,     36,     44,     52,     60,     76,     92,     108,
    124,    156,    188,    220,    252,    316,    380,    444,    508,    636,
    764,    892,    1020,   1276,   1532,   1788,   2044,   2556,   3068,   3580,
    4092,   5116,   6140,   7164,   8188,   10236,  12284,  14332,  16380,  20476,
    24572,  28668,  32764,  40956,  49148,  57340,  65532,  81916,  98300,  114684,
    131068, 163836, 196604, 229372};

struct FseLitEntry {
  uint8_t k;
  uint8_t symbol;
  int16_t delta;
};

struct FseValEntry {
  uint8_t total_bits;
  uint8_t value_bits;
  int16_t delta;
  int32_t vbase;
};

struct FseBitStream {
  uint64_t accum = 0;
  int nbits = 0;
  const uint8_t* ptr = nullptr;
  const uint8_t* start = nullptr;

  static uint64_t mask_lsb(uint64_t x, int n) {
    if (n <= 0) return 0;
    if (n >= 64) return x;
    return x & ((1ull << n) - 1);
  }

  static uint64_t load_le_bytes(const uint8_t* p, int count) {
    uint64_t v = 0;
    for (int i = 0; i < count; ++i) v |= static_cast<uint64_t>(p[i]) << (i * 8);
    return v;
  }

  bool init(int init_bits, const uint8_t* buf_end, const uint8_t* buf_start) {
    start = buf_start;
    if (init_bits < -7 || init_bits > 0) return false;
    if (init_bits != 0) {
      if (buf_end < buf_start + 8) return false;
      ptr = buf_end - 8;
      accum = load_le_bytes(ptr, 8);
      nbits = init_bits + 64;
    } else {
      if (buf_end < buf_start + 7) return false;
      ptr = buf_end - 7;
      accum = load_le_bytes(ptr, 7);
      nbits = 56;
    }
    if (nbits < 56 || nbits >= 64) return false;
    if ((accum >> nbits) != 0) return false;
    return true;
  }

  bool flush() {
    int add = (63 - nbits) & ~7;
    if (add <= 0) return true;
    int bytes = add >> 3;
    if (ptr < start + bytes) return false;
    ptr -= bytes;
    uint64_t incoming = load_le_bytes(ptr, bytes);
    accum = (accum << add) | incoming;
    nbits += add;
    return nbits >= 56 && nbits < 64;
  }

  bool pull(int n, uint64_t* out) {
    if (n < 0 || n > nbits) return false;
    nbits -= n;
    *out = accum >> nbits;
    accum = mask_lsb(accum, nbits);
    return true;
  }
};

struct LzfseV1Header {
  uint32_t n_raw_bytes;
  uint32_t n_literals;
  uint32_t n_matches;
  uint32_t n_literal_payload_bytes;
  uint32_t n_lmd_payload_bytes;
  int32_t literal_bits;
  uint16_t literal_state[4];
  int32_t lmd_bits;
  uint16_t l_state;
  uint16_t m_state;
  uint16_t d_state;
  uint16_t l_freq[kLzfseLSyms];
  uint16_t m_freq[kLzfseMSyms];
  uint16_t d_freq[kLzfseDSyms];
  uint16_t lit_freq[kLzfseLitSyms];
};

bool decode_lzfse_v2_header(const uint8_t* src, size_t src_len, LzfseV1Header* out,
                            size_t* header_size_out) {
  if (src_len < 32) return false;
  memset(out, 0, sizeof *out);
  out->n_raw_bytes = rd_le32(src + 4);
  uint64_t v0 = rd_le64(src + 8);
  uint64_t v1 = rd_le64(src + 16);
  uint64_t v2 = rd_le64(src + 24);

  auto field = [](uint64_t v, int off, int bits) -> uint32_t {
    if (bits == 32) return static_cast<uint32_t>(v >> off);
    return static_cast<uint32_t>((v >> off) & ((1ull << bits) - 1));
  };

  out->n_literals = field(v0, 0, 20);
  out->n_literal_payload_bytes = field(v0, 20, 20);
  out->n_matches = field(v0, 40, 20);
  out->literal_bits = static_cast<int32_t>(field(v0, 60, 3)) - 7;

  out->literal_state[0] = static_cast<uint16_t>(field(v1, 0, 10));
  out->literal_state[1] = static_cast<uint16_t>(field(v1, 10, 10));
  out->literal_state[2] = static_cast<uint16_t>(field(v1, 20, 10));
  out->literal_state[3] = static_cast<uint16_t>(field(v1, 30, 10));
  out->n_lmd_payload_bytes = field(v1, 40, 20);
  out->lmd_bits = static_cast<int32_t>(field(v1, 60, 3)) - 7;

  uint32_t hdr_sz = field(v2, 0, 32);
  if (hdr_sz < 32 || hdr_sz > src_len) return false;
  out->l_state = static_cast<uint16_t>(field(v2, 32, 10));
  out->m_state = static_cast<uint16_t>(field(v2, 42, 10));
  out->d_state = static_cast<uint16_t>(field(v2, 52, 10));
  *header_size_out = hdr_sz;

  const uint8_t* p = src + 32;
  const uint8_t* end = src + hdr_sz;
  if (p == end) return true;

  static constexpr int8_t kFreqBits[32] = {
      2, 3, 2, 5, 2, 3, 2, 8, 2, 3, 2, 5, 2, 3, 2, 14,
      2, 3, 2, 5, 2, 3, 2, 8, 2, 3, 2, 5, 2, 3, 2, 14};
  static constexpr int8_t kFreqVal[32] = {
      0, 2, 1, 4, 0, 3, 1, -1, 0, 2, 1, 5, 0, 3, 1, -1,
      0, 2, 1, 6, 0, 3, 1, -1, 0, 2, 1, 7, 0, 3, 1, -1};

  constexpr int kTotalFreqs = kLzfseLSyms + kLzfseMSyms + kLzfseDSyms + kLzfseLitSyms;
  uint16_t freqs[kTotalFreqs];
  uint32_t accum = 0;
  int accum_bits = 0;
  for (int i = 0; i < kTotalFreqs; ++i) {
    while (p < end && accum_bits + 8 <= 32) {
      accum |= static_cast<uint32_t>(*p++) << accum_bits;
      accum_bits += 8;
    }
    uint32_t b = accum & 31u;
    int n = kFreqBits[b];
    if (n > accum_bits) return false;
    int val = (n == 8) ? (8 + static_cast<int>((accum >> 4) & 0xfu))
                       : (n == 14) ? (24 + static_cast<int>((accum >> 4) & 0x3ffu))
                                   : kFreqVal[b];
    freqs[i] = static_cast<uint16_t>(val);
    accum >>= n;
    accum_bits -= n;
  }
  if (accum_bits >= 8 || p != end) return false;

  int off = 0;
  memcpy(out->l_freq, freqs + off, sizeof out->l_freq);
  off += kLzfseLSyms;
  memcpy(out->m_freq, freqs + off, sizeof out->m_freq);
  off += kLzfseMSyms;
  memcpy(out->d_freq, freqs + off, sizeof out->d_freq);
  off += kLzfseDSyms;
  memcpy(out->lit_freq, freqs + off, sizeof out->lit_freq);
  return true;
}

bool decode_lzfse_v1_header(const uint8_t* src, size_t src_len, LzfseV1Header* out,
                            size_t* header_size_out) {
  // Uncompressed v1 block header: 7*u32 + s32 + 4*u16 + s32 + 3*u16 + (20+20+64+256)*u16 = 770B
  // (2-byte trailing padding in C struct -> 772 bytes). Check exact layout:
  // magic(0), n_raw(4), n_payload(8), n_literals(12), n_matches(16), n_lit_payload(20),
  // n_lmd_payload(24), literal_bits(28), literal_state[4](32..39), lmd_bits(40),
  // l_state(44), m_state(46), d_state(48), l_freq[20](50), m_freq[20](90),
  // d_freq[64](130), lit_freq[256](258..770), struct sizeof = 772.
  constexpr size_t kV1Size = 772;
  if (src_len < kV1Size) return false;
  memset(out, 0, sizeof *out);
  out->n_raw_bytes = rd_le32(src + 4);
  out->n_literals = rd_le32(src + 12);
  out->n_matches = rd_le32(src + 16);
  out->n_literal_payload_bytes = rd_le32(src + 20);
  out->n_lmd_payload_bytes = rd_le32(src + 24);
  out->literal_bits = static_cast<int32_t>(rd_le32(src + 28));
  for (int i = 0; i < 4; ++i) out->literal_state[i] = rd_le16(src + 32 + i * 2);
  out->lmd_bits = static_cast<int32_t>(rd_le32(src + 40));
  out->l_state = rd_le16(src + 44);
  out->m_state = rd_le16(src + 46);
  out->d_state = rd_le16(src + 48);
  for (int i = 0; i < kLzfseLSyms; ++i) out->l_freq[i] = rd_le16(src + 50 + i * 2);
  for (int i = 0; i < kLzfseMSyms; ++i) out->m_freq[i] = rd_le16(src + 90 + i * 2);
  for (int i = 0; i < kLzfseDSyms; ++i) out->d_freq[i] = rd_le16(src + 130 + i * 2);
  for (int i = 0; i < kLzfseLitSyms; ++i) out->lit_freq[i] = rd_le16(src + 258 + i * 2);
  *header_size_out = kV1Size;
  return true;
}

bool build_lit_table(int nstates, int nsyms, const uint16_t* freq, FseLitEntry* table,
                     bool require_full) {
  memset(table, 0, static_cast<size_t>(nstates) * sizeof(FseLitEntry));
  int n_clz = __builtin_clz(static_cast<unsigned>(nstates));
  int idx = 0;
  for (int i = 0; i < nsyms; ++i) {
    int f = freq[i];
    if (f == 0) continue;
    if (idx + f > nstates) return false;
    int k = __builtin_clz(static_cast<unsigned>(f)) - n_clz;
    int j0 = ((2 * nstates) >> k) - f;
    for (int j = 0; j < f; ++j) {
      FseLitEntry e{};
      e.symbol = static_cast<uint8_t>(i);
      if (j < j0) {
        e.k = static_cast<uint8_t>(k);
        e.delta = static_cast<int16_t>(((f + j) << k) - nstates);
      } else {
        e.k = static_cast<uint8_t>(k - 1);
        e.delta = static_cast<int16_t>((j - j0) << (k - 1));
      }
      table[idx++] = e;
    }
  }
  return !require_full || idx == nstates;
}

bool build_val_table(int nstates, int nsyms, const uint16_t* freq, const uint8_t* vbits,
                     const int32_t* vbase, FseValEntry* table, bool require_full) {
  memset(table, 0, static_cast<size_t>(nstates) * sizeof(FseValEntry));
  int n_clz = __builtin_clz(static_cast<unsigned>(nstates));
  int idx = 0;
  for (int i = 0; i < nsyms; ++i) {
    int f = freq[i];
    if (f == 0) continue;
    if (idx + f > nstates) return false;
    int k = __builtin_clz(static_cast<unsigned>(f)) - n_clz;
    int j0 = ((2 * nstates) >> k) - f;
    for (int j = 0; j < f; ++j) {
      FseValEntry e{};
      e.value_bits = vbits[i];
      e.vbase = vbase[i];
      if (j < j0) {
        e.total_bits = static_cast<uint8_t>(k + e.value_bits);
        e.delta = static_cast<int16_t>(((f + j) << k) - nstates);
      } else {
        e.total_bits = static_cast<uint8_t>((k - 1) + e.value_bits);
        e.delta = static_cast<int16_t>((j - j0) << (k - 1));
      }
      table[idx++] = e;
    }
  }
  return !require_full || idx == nstates;
}

// ---- Per-boot fork backing file store --------------------------------------------------

std::atomic<uint64_t> g_fork_seq{1};

uint64_t next_fork_id() {
  struct timespec ts{};
  clock_gettime(CLOCK_MONOTONIC, &ts);
  uint64_t t = (static_cast<uint64_t>(ts.tv_sec) << 24) ^ static_cast<uint64_t>(ts.tv_nsec);
  uint64_t seq = g_fork_seq.fetch_add(1, std::memory_order_relaxed);
  uint64_t id = (static_cast<uint64_t>(getpid()) << 40) ^ (t & 0xffffffffffull) ^ (seq * 0x9e3779b97f4a7c15ull);
  return id ? id : 1;
}

bool ensure_fork_dir(char* out, size_t cap) {
  const char* shm = path::shm_dir();
  if (!shm || !*shm) return false;
  mkdir(shm, 0700);
  int n = snprintf(out, cap, "%s/fork", shm);
  if (n < 0 || static_cast<size_t>(n) >= cap) return false;
  if (mkdir(out, 0700) != 0 && errno != EEXIST) return false;
  return true;
}

bool format_fork_path(char* out, size_t cap, bool is_decmpfs, uint64_t id) {
  char dir[path::kMax];
  if (!ensure_fork_dir(dir, sizeof dir)) return false;
  int n = snprintf(out, cap, "%s/%c%016llx", dir, is_decmpfs ? 'd' : 'r',
                   static_cast<unsigned long long>(id));
  return n > 0 && static_cast<size_t>(n) < cap;
}

bool read_inode_fork_id(const char* proc_path, bool is_decmpfs, uint64_t* id_out) {
  uint64_t id = 0;
  ssize_t r = getxattr(proc_path, is_decmpfs ? kDecmpfsIdAttr : kRsrcIdAttr, &id, sizeof id);
  if (r != sizeof id || id == 0) return false;
  *id_out = id;
  return true;
}

int write_inode_fork_id(const char* proc_path, bool is_decmpfs, uint64_t id) {
  if (setxattr(proc_path, is_decmpfs ? kDecmpfsIdAttr : kRsrcIdAttr, &id, sizeof id, 0) != 0)
    return d::err(errno);
  return 0;
}

void remove_inode_fork_id(const char* proc_path, bool is_decmpfs) {
  removexattr(proc_path, is_decmpfs ? kDecmpfsIdAttr : kRsrcIdAttr);
}

int open_existing_fork(const char* proc_path, bool is_decmpfs, int oflags, uint64_t* id_out = nullptr) {
  uint64_t id = 0;
  if (!read_inode_fork_id(proc_path, is_decmpfs, &id)) return -1;
  char fpath[path::kMax];
  if (!format_fork_path(fpath, sizeof fpath, is_decmpfs, id)) return -1;
  int fd = open(fpath, oflags | O_CLOEXEC);
  if (fd >= 0 && id_out) *id_out = id;
  return fd;
}

int create_fork_file(bool is_decmpfs, uint64_t* id_out, char* path_out, size_t path_cap) {
  for (int tries = 0; tries < 16; ++tries) {
    uint64_t id = next_fork_id();
    if (!format_fork_path(path_out, path_cap, is_decmpfs, id)) return -1;
    int fd = open(path_out, O_CREAT | O_EXCL | O_RDWR | O_CLOEXEC, 0600);
    if (fd >= 0) {
      *id_out = id;
      return fd;
    }
    if (errno != EEXIST) return -1;
  }
  errno = EEXIST;
  return -1;
}

void unlink_fork_if_present(const char* proc_path, bool is_decmpfs) {
  uint64_t id = 0;
  if (!read_inode_fork_id(proc_path, is_decmpfs, &id)) return;
  char fpath[path::kMax];
  if (format_fork_path(fpath, sizeof fpath, is_decmpfs, id)) unlink(fpath);
  remove_inode_fork_id(proc_path, is_decmpfs);
}

// ---- RFC 1950 / RFC 1951 zlib / DEFLATE inflater (decmpfs types 3 and 4) ---------------

struct DeflateBits {
  const uint8_t* p;
  const uint8_t* end;
  uint64_t buf = 0;
  int n = 0;

  bool ensure(int k) {
    while (n < k) {
      if (p >= end) return false;
      buf |= static_cast<uint64_t>(*p++) << n;
      n += 8;
    }
    return true;
  }

  bool read(int k, uint32_t* out) {
    if (k == 0) {
      *out = 0;
      return true;
    }
    if (!ensure(k)) return false;
    *out = static_cast<uint32_t>(buf & ((1ull << k) - 1));
    buf >>= k;
    n -= k;
    return true;
  }

  void align() {
    int drop = n & 7;
    buf >>= drop;
    n -= drop;
  }

  bool read_bytes(uint8_t* out, size_t cnt) {
    while (cnt > 0 && n >= 8) {
      *out++ = static_cast<uint8_t>(buf & 0xffu);
      buf >>= 8;
      n -= 8;
      --cnt;
    }
    if (cnt > static_cast<size_t>(end - p)) return false;
    if (cnt > 0) {
      memcpy(out, p, cnt);
      p += cnt;
    }
    return true;
  }
};

struct HuffTree {
  uint16_t count[16]{};
  uint16_t sym[288]{};

  bool build(const uint8_t* lens, int num_syms, bool allow_empty) {
    memset(count, 0, sizeof count);
    for (int i = 0; i < num_syms; ++i) {
      if (lens[i] > 15) return false;
      ++count[lens[i]];
    }
    if (count[0] == num_syms) return allow_empty;
    int left = 1;
    for (int len = 1; len <= 15; ++len) {
      left = (left << 1) - count[len];
      if (left < 0) return false;
    }
    uint16_t offs[16]{};
    for (int len = 1; len < 15; ++len) offs[len + 1] = static_cast<uint16_t>(offs[len] + count[len]);
    for (int i = 0; i < num_syms; ++i) {
      if (lens[i] != 0) sym[offs[lens[i]]++] = static_cast<uint16_t>(i);
    }
    return true;
  }

  bool decode(DeflateBits& bs, uint16_t* out) const {
    int code = 0;
    int first = 0;
    int index = 0;
    for (int len = 1; len <= 15; ++len) {
      uint32_t b = 0;
      if (!bs.read(1, &b)) return false;
      code |= static_cast<int>(b);
      int c = count[len];
      if (code - c < first) {
        *out = sym[index + (code - first)];
        return true;
      }
      index += c;
      first = (first + c) << 1;
      code <<= 1;
    }
    return false;
  }
};

uint32_t adler32_calc(const uint8_t* data, size_t len) {
  constexpr uint32_t kMod = 65521u;
  uint32_t s1 = 1;
  uint32_t s2 = 0;
  for (size_t i = 0; i < len; ++i) {
    s1 += data[i];
    if (s1 >= kMod) s1 -= kMod;
    s2 += s1;
    if (s2 >= kMod) s2 -= kMod;
  }
  return (s2 << 16) | s1;
}

}  // namespace

// ---- Public codec decoders -------------------------------------------------------------

bool decode_zlib(const uint8_t* src, size_t src_len, uint8_t* dst, size_t dst_len) {
  if (!src || src_len < 6 || (!dst && dst_len > 0)) return false;
  uint8_t cmf = src[0];
  uint8_t flg = src[1];
  if ((cmf & 0x0fu) != 8u || (cmf >> 4) > 7u) return false;
  if (((static_cast<uint32_t>(cmf) << 8) | flg) % 31u != 0) return false;
  if ((flg & 0x20u) != 0) return false;

  static constexpr uint16_t kLenBase[29] = {
      3,  4,  5,  6,  7,  8,  9,  10, 11,  13,  15,  17,  19,  23, 27,
      31, 35, 43, 51, 59, 67, 83, 99, 115, 131, 163, 195, 227, 258,
  };
  static constexpr uint8_t kLenExtra[29] = {
      0, 0, 0, 0, 0, 0, 0, 0, 1, 1, 1, 1, 2, 2, 2, 2, 3, 3, 3, 3, 4, 4, 4, 4, 5, 5, 5, 5, 0,
  };
  static constexpr uint16_t kDistBase[30] = {
      1,    2,    3,    4,    5,    7,    9,    13,    17,    25,
      33,   49,   65,   97,   129,  193,  257,  385,   513,   769,
      1025, 1537, 2049, 3073, 4097, 6145, 8193, 12289, 16385, 24577,
  };
  static constexpr uint8_t kDistExtra[30] = {
      0, 0, 0, 0, 1, 1, 2, 2, 3, 3, 4, 4, 5, 5, 6, 6, 7, 7, 8, 8, 9, 9, 10, 10, 11, 11, 12, 12, 13, 13,
  };
  static constexpr uint8_t kCodeLenOrder[19] = {
      16, 17, 18, 0, 8, 7, 9, 6, 10, 5, 11, 4, 12, 3, 13, 2, 14, 1, 15,
  };

  DeflateBits bs{src + 2, src + src_len};
  size_t out_pos = 0;
  uint32_t bfinal = 0;

  do {
    uint32_t btype = 0;
    if (!bs.read(1, &bfinal) || !bs.read(2, &btype)) return false;

    if (btype == 0) {
      bs.align();
      uint8_t hdr[4];
      if (!bs.read_bytes(hdr, 4)) return false;
      uint16_t len = rd_le16(hdr);
      uint16_t nlen = rd_le16(hdr + 2);
      if (static_cast<uint16_t>(len ^ 0xffffu) != nlen) return false;
      if (len > dst_len - out_pos) return false;
      if (!bs.read_bytes(dst + out_pos, len)) return false;
      out_pos += len;
      continue;
    }

    if (btype != 1 && btype != 2) return false;

    HuffTree lit_tree{};
    HuffTree dist_tree{};
    if (btype == 1) {
      uint8_t ll[288];
      for (int i = 0; i <= 143; ++i) ll[i] = 8;
      for (int i = 144; i <= 255; ++i) ll[i] = 9;
      for (int i = 256; i <= 279; ++i) ll[i] = 7;
      for (int i = 280; i <= 287; ++i) ll[i] = 8;
      uint8_t dl[32];
      memset(dl, 5, sizeof dl);
      if (!lit_tree.build(ll, 288, false) || !dist_tree.build(dl, 32, false)) return false;
    } else {
      uint32_t hlit_r = 0, hdist_r = 0, hclen_r = 0;
      if (!bs.read(5, &hlit_r) || !bs.read(5, &hdist_r) || !bs.read(4, &hclen_r)) return false;
      int hlit = static_cast<int>(hlit_r) + 257;
      int hdist = static_cast<int>(hdist_r) + 1;
      int hclen = static_cast<int>(hclen_r) + 4;
      if (hlit > 286 || hdist > 30) return false;

      uint8_t cl[19]{};
      for (int i = 0; i < hclen; ++i) {
        uint32_t v = 0;
        if (!bs.read(3, &v)) return false;
        cl[kCodeLenOrder[i]] = static_cast<uint8_t>(v);
      }
      HuffTree cl_tree{};
      if (!cl_tree.build(cl, 19, false)) return false;

      uint8_t lens[286 + 30]{};
      int total = hlit + hdist;
      int idx = 0;
      while (idx < total) {
        uint16_t sym = 0;
        if (!cl_tree.decode(bs, &sym)) return false;
        if (sym < 16) {
          lens[idx++] = static_cast<uint8_t>(sym);
        } else {
          uint8_t rep_val = 0;
          uint32_t extra = 0;
          int rep_cnt = 0;
          if (sym == 16) {
            if (idx == 0 || !bs.read(2, &extra)) return false;
            rep_val = lens[idx - 1];
            rep_cnt = static_cast<int>(extra) + 3;
          } else if (sym == 17) {
            if (!bs.read(3, &extra)) return false;
            rep_cnt = static_cast<int>(extra) + 3;
          } else if (sym == 18) {
            if (!bs.read(7, &extra)) return false;
            rep_cnt = static_cast<int>(extra) + 11;
          } else {
            return false;
          }
          if (idx + rep_cnt > total) return false;
          memset(lens + idx, rep_val, static_cast<size_t>(rep_cnt));
          idx += rep_cnt;
        }
      }
      if (lens[256] == 0) return false;
      if (!lit_tree.build(lens, hlit, false) || !dist_tree.build(lens + hlit, hdist, true))
        return false;
    }

    while (true) {
      uint16_t sym = 0;
      if (!lit_tree.decode(bs, &sym)) return false;
      if (sym < 256) {
        if (out_pos >= dst_len) return false;
        dst[out_pos++] = static_cast<uint8_t>(sym);
      } else if (sym == 256) {
        break;
      } else if (sym <= 285) {
        int li = sym - 257;
        uint32_t lextra = 0;
        if (!bs.read(kLenExtra[li], &lextra)) return false;
        size_t match_len = kLenBase[li] + lextra;

        uint16_t dsym = 0;
        if (!dist_tree.decode(bs, &dsym) || dsym >= 30) return false;
        uint32_t dextra = 0;
        if (!bs.read(kDistExtra[dsym], &dextra)) return false;
        size_t dist = kDistBase[dsym] + dextra;
        if (dist == 0 || dist > out_pos || match_len > dst_len - out_pos) return false;
        for (size_t k = 0; k < match_len; ++k) dst[out_pos + k] = dst[out_pos + k - dist];
        out_pos += match_len;
      } else {
        return false;
      }
    }
  } while (!bfinal);

  if (out_pos != dst_len) return false;
  bs.align();
  uint8_t trailer[4];
  if (!bs.read_bytes(trailer, 4)) return false;
  return rd_be32(trailer) == adler32_calc(dst, dst_len);
}

bool decode_lzvn(const uint8_t* src, size_t src_len, uint8_t* dst, size_t dst_len) {
  if (dst_len == 0) return true;
  if (!src || src_len == 0 || !dst) return false;
  size_t produced = 0;
  if (!decode_lzvn_stream(src, src_len, dst, dst, dst_len, nullptr, &produced, nullptr))
    return false;
  return produced == dst_len;
}

bool decode_lzfse(const uint8_t* src, size_t src_len, uint8_t* dst, size_t dst_len) {
  if (dst_len == 0) return true;
  if (!src || src_len < 4 || !dst) return false;

  size_t si = 0;
  size_t di = 0;

  while (si + 4 <= src_len) {
    uint32_t magic = rd_le32(src + si);
    if (magic == kLzfseMagicEos) {
      return di == dst_len;
    }
    if (magic == kLzfseMagicRaw) {
      if (src_len - si < 8) return false;
      uint32_t n_raw = rd_le32(src + si + 4);
      si += 8;
      if (n_raw > src_len - si || n_raw > dst_len - di) return false;
      if (n_raw) memcpy(dst + di, src + si, n_raw);
      si += n_raw;
      di += n_raw;
      continue;
    }
    if (magic == kLzfseMagicLzvn) {
      if (src_len - si < 12) return false;
      uint32_t n_raw = rd_le32(src + si + 4);
      uint32_t n_payload = rd_le32(src + si + 8);
      si += 12;
      if (n_payload > src_len - si || n_raw > dst_len - di) return false;
      size_t consumed = 0;
      size_t produced = 0;
      size_t d_prev = 0;
      if (!decode_lzvn_stream(src + si, n_payload, dst, dst + di, n_raw, &consumed, &produced,
                              &d_prev))
        return false;
      if (consumed != n_payload || produced != n_raw) return false;
      si += n_payload;
      di += n_raw;
      continue;
    }
    if (magic == kLzfseMagicV1 || magic == kLzfseMagicV2) {
      LzfseV1Header hdr{};
      size_t hdr_sz = 0;
      bool ok = (magic == kLzfseMagicV2)
                    ? decode_lzfse_v2_header(src + si, src_len - si, &hdr, &hdr_sz)
                    : decode_lzfse_v1_header(src + si, src_len - si, &hdr, &hdr_sz);
      if (!ok) return false;
      if (hdr.n_literals > kLzfseMaxLiterals || (hdr.n_literals & 3u) != 0) return false;
      if (hdr.n_matches > kLzfseMaxMatches) return false;
      if (hdr.n_raw_bytes > dst_len - di) return false;
      for (int i = 0; i < 4; ++i)
        if (hdr.literal_state[i] >= kLzfseLitStates) return false;
      if (hdr.l_state >= kLzfseLStates || hdr.m_state >= kLzfseMStates ||
          hdr.d_state >= kLzfseDStates)
        return false;

      uint64_t payload_total = static_cast<uint64_t>(hdr.n_literal_payload_bytes) +
                               static_cast<uint64_t>(hdr.n_lmd_payload_bytes);
      if (hdr_sz + payload_total > src_len - si) return false;
      si += hdr_sz;

      FseLitEntry lit_tbl[kLzfseLitStates];
      FseValEntry l_tbl[kLzfseLStates];
      FseValEntry m_tbl[kLzfseMStates];
      FseValEntry d_tbl[kLzfseDStates];
      bool need_lit = hdr.n_literals > 0;
      bool need_lmd = hdr.n_matches > 0;
      if (!build_lit_table(kLzfseLitStates, kLzfseLitSyms, hdr.lit_freq, lit_tbl, need_lit) ||
          !build_val_table(kLzfseLStates, kLzfseLSyms, hdr.l_freq, kLExtraBits, kLBaseValue,
                           l_tbl, need_lmd) ||
          !build_val_table(kLzfseMStates, kLzfseMSyms, hdr.m_freq, kMExtraBits, kMBaseValue,
                           m_tbl, need_lmd) ||
          !build_val_table(kLzfseDStates, kLzfseDSyms, hdr.d_freq, kDExtraBits, kDBaseValue,
                           d_tbl, need_lmd))
        return false;

      // Decode 4 interleaved literal FSE streams backwards from the end of the literal payload.
      std::vector<uint8_t> literals(hdr.n_literals);
      const uint8_t* lit_start = src + si;
      const uint8_t* lit_end = lit_start + hdr.n_literal_payload_bytes;
      si += hdr.n_literal_payload_bytes;
      if (hdr.n_literals > 0) {
        FseBitStream bs;
        if (!bs.init(hdr.literal_bits, lit_end, src)) return false;
        uint16_t st[4] = {hdr.literal_state[0], hdr.literal_state[1], hdr.literal_state[2],
                          hdr.literal_state[3]};
        for (uint32_t i = 0; i < hdr.n_literals; i += 4) {
          if (!bs.flush()) return false;
          for (int lane = 0; lane < 4; ++lane) {
            FseLitEntry e = lit_tbl[st[lane]];
            uint64_t bits = 0;
            if (!bs.pull(e.k, &bits)) return false;
            int next_st = static_cast<int>(e.delta) + static_cast<int>(bits);
            if (next_st < 0 || next_st >= kLzfseLitStates) return false;
            st[lane] = static_cast<uint16_t>(next_st);
            literals[i + static_cast<uint32_t>(lane)] = e.symbol;
          }
        }
      }

      // Decode L, M, D triplets backwards from the end of the LMD payload.
      const uint8_t* lmd_start = src + si;
      const uint8_t* lmd_end = lmd_start + hdr.n_lmd_payload_bytes;
      si += hdr.n_lmd_payload_bytes;
      size_t lit_pos = 0;
      size_t block_out_start = di;
      if (hdr.n_matches > 0) {
        FseBitStream bs;
        if (!bs.init(hdr.lmd_bits, lmd_end, src)) return false;
        uint16_t ls = hdr.l_state, ms = hdr.m_state, ds = hdr.d_state;
        int32_t D = -1;

        auto decode_val = [&](uint16_t& state, int max_states, const FseValEntry* tbl,
                              int32_t* val_out) -> bool {
          FseValEntry e = tbl[state];
          uint64_t bits = 0;
          if (!bs.pull(e.total_bits, &bits)) return false;
          int next_st = static_cast<int>(e.delta) + static_cast<int>(bits >> e.value_bits);
          if (next_st < 0 || next_st >= max_states) return false;
          state = static_cast<uint16_t>(next_st);
          *val_out = e.vbase + static_cast<int32_t>(FseBitStream::mask_lsb(bits, e.value_bits));
          return true;
        };

        for (uint32_t m = 0; m < hdr.n_matches; ++m) {
          if (!bs.flush()) return false;
          int32_t L = 0, M = 0, new_d = 0;
          if (!decode_val(ls, kLzfseLStates, l_tbl, &L) ||
              !decode_val(ms, kLzfseMStates, m_tbl, &M) ||
              !decode_val(ds, kLzfseDStates, d_tbl, &new_d))
            return false;
          if (L < 0 || M < 0 || new_d < 0) return false;
          if (new_d != 0) D = new_d;

          size_t Lu = static_cast<size_t>(L);
          size_t Mu = static_cast<size_t>(M);
          if (lit_pos + Lu > literals.size() || di + Lu > dst_len) return false;
          if (Lu) memcpy(dst + di, literals.data() + lit_pos, Lu);
          lit_pos += Lu;
          di += Lu;

          if (Mu > 0) {
            if (D <= 0 || static_cast<size_t>(D) > di || di + Mu > dst_len) return false;
            size_t Du = static_cast<size_t>(D);
            for (size_t k = 0; k < Mu; ++k) dst[di + k] = dst[di + k - Du];
            di += Mu;
          }
        }
      }
      if (di - block_out_start != hdr.n_raw_bytes) return false;
      continue;
    }
    return false;
  }
  return false;
}

bool decode_lzbitmap(const uint8_t* src, size_t src_len, uint8_t* dst, size_t dst_len) {
  if (dst_len == 0) return true;
  if (!src || src_len < 4 || !dst) return false;
  if (rd_le32(src) != kZbmMagic) return false;

  const uint8_t* cur = src + 4;
  size_t left = src_len - 4;
  size_t prewritten = 0;

  while (true) {
    if (left < kZbmChunkHdrSize) return false;
    uint32_t chunk_len = rd_le24(cur);
    uint32_t decmp_len = rd_le24(cur + 3);
    if (chunk_len < kZbmChunkHdrSize || chunk_len > left) return false;
    if (decmp_len > kZbmMaxChunkOut) return false;
    if (decmp_len == 0) break;
    if (decmp_len > dst_len - prewritten) return false;

    const uint8_t* chunk_end = cur + chunk_len;
    if (chunk_len == decmp_len + kZbmChunkHdrSize) {
      // Uncompressed chunk.
      memcpy(dst + prewritten, cur + kZbmChunkHdrSize, decmp_len);
    } else {
      if (chunk_len < kZbmCmpHdrSize + kZbmBitmapTailBytes) return false;
      uint32_t off1 = rd_le24(cur + 6);
      uint32_t off2 = rd_le24(cur + 9);
      uint32_t off3 = rd_le24(cur + 12);
      if (off1 >= chunk_len || off2 >= chunk_len || off3 >= chunk_len) return false;

      // Read 12 10-bit bitmap table entries from the final 17 bytes of the chunk.
      ZbmBitmap bitmaps[kZbmBitmapCount];
      const uint8_t* bptr = chunk_end - kZbmBitmapTailBytes;
      int bit_pos = 0;
      auto next_bit = [&]() -> int {
        int b = (*bptr >> bit_pos) & 1;
        if (++bit_pos == 8) {
          bit_pos = 0;
          ++bptr;
        }
        return b;
      };
      for (int i = 0; i < kZbmBitmapCount; ++i) {
        uint8_t mask = 0;
        for (int b = 0; b < 8; ++b) mask |= static_cast<uint8_t>(next_bit() << b);
        uint8_t pbytes = 0;
        for (int b = 0; b < 2; ++b) pbytes |= static_cast<uint8_t>(next_bit() << b);
        if (pbytes > 2) return false;
        bitmaps[i] = {mask, pbytes};
      }

      const uint8_t* data_p = cur + kZbmCmpHdrSize;
      const uint8_t* meta1 = cur + off1;
      const uint8_t* meta2 = cur + off2;
      ZbmNibbleReader meta3{cur + off3, chunk_end, false};

      uint32_t written = 0;
      uint16_t period = 8;
      uint8_t* out = dst + prewritten;

      auto apply_bitmap = [&](ZbmBitmap bm) -> bool {
        if (bm.period_bytes) {
          period = 0;
          for (int i = 0; i < bm.period_bytes; ++i) {
            if (meta1 >= chunk_end) return false;
            period |= static_cast<uint16_t>(*meta1++) << (i * 8);
          }
        }
        if (period == 0) return false;
        for (int i = 0; i < 8; ++i) {
          if (written == decmp_len) break;
          if ((bm.mask >> i) & 1u) {
            if (data_p >= chunk_end) return false;
            out[written] = *data_p++;
          } else {
            if (prewritten + written < period) return false;
            out[written] = out[static_cast<ptrdiff_t>(written) - static_cast<ptrdiff_t>(period)];
          }
          ++written;
        }
        return true;
      };

      while (written < decmp_len) {
        uint8_t bmp_num = 0;
        if (!meta3.next(&bmp_num) || bmp_num == 0x0fu) return false;

        uint16_t repeat = 1;
        if (decmp_len - written > 8) {
          uint8_t nib = 0;
          if (!meta3.next(&nib)) return false;
          if (nib != 0x0fu) {
            meta3.rewind();
          } else {
            uint32_t total = 4;
            while (nib == 0x0fu) {
              if (!meta3.next(&nib)) return false;
              total += nib;
              if (total > 0xffffu) return false;
            }
            repeat = static_cast<uint16_t>(total);
          }
        }

        for (uint16_t r = 0; r < repeat; ++r) {
          ZbmBitmap bm{};
          if (bmp_num >= kZbmBitmapBase) {
            bm = bitmaps[bmp_num - kZbmBitmapBase];
          } else {
            if (meta2 >= chunk_end) return false;
            bm.mask = *meta2++;
            bm.period_bytes = bmp_num;
          }
          if (!apply_bitmap(bm)) return false;
        }
      }
    }

    cur += chunk_len;
    left -= chunk_len;
    prewritten += decmp_len;
  }

  return prewritten == dst_len;
}

bool decode_block(uint32_t kind, const uint8_t* src, size_t src_len, uint8_t* dst, size_t dst_len) {
  if (dst_len == 0) return true;
  if (!src || src_len == 0 || !dst) return false;

  auto copy_stored = [&]() -> bool {
    if (src_len - 1 != dst_len) return false;
    memcpy(dst, src + 1, dst_len);
    return true;
  };

  switch (kind) {
    case 1:
    case 9:
    case 10:
      if (src_len == dst_len) {
        memcpy(dst, src, dst_len);
        return true;
      }
      return copy_stored();
    case 3:
    case 4:
      if ((src[0] & 0x0fu) == 0x0fu) return copy_stored();
      return decode_zlib(src, src_len, dst, dst_len);
    case 7:
    case 8:
      if (src[0] == 0x06) return copy_stored();
      return decode_lzvn(src, src_len, dst, dst_len);
    case 11:
    case 12:
      if (src[0] != 'b') return copy_stored();
      return decode_lzfse(src, src_len, dst, dst_len);
    case 13:
    case 14:
      if (src[0] == 0xff) return copy_stored();
      return decode_lzbitmap(src, src_len, dst, dst_len);
    default:
      return false;
  }
}

int decode_to_fd(const uint8_t* attr, size_t attr_len, int rsrc_fd, int out_fd) {
  if (!attr || attr_len < 16 || rd_le32(attr) != kMagic) return d::EINVAL_;
  uint32_t kind = rd_le32(attr + 4);
  uint64_t uncomp_size = rd_le64(attr + 8);
  if (uncomp_size > kMaxUncompressedSize) return d::EFBIG_;

  if (!in_resource_fork(kind)) {
    if (uncomp_size > kMaxInlineSize) return d::EFBIG_;
    std::vector<uint8_t> out(static_cast<size_t>(uncomp_size));
    if (!decode_block(kind, attr + 16, attr_len - 16, out.data(), out.size())) return d::EINVAL_;
    if (ftruncate(out_fd, 0) != 0) return d::err(errno);
    if (!out.empty()) {
      if (int e = pwrite_exact(out_fd, out.data(), out.size(), 0)) return e;
    }
    return 0;
  }

  if (uncomp_size == 0) {
    return ftruncate(out_fd, 0) == 0 ? 0 : d::err(errno);
  }
  if (rsrc_fd < 0) return d::EINVAL_;

  struct stat rst{};
  if (fstat(rsrc_fd, &rst) != 0) return d::err(errno);
  int64_t rsrc_size = rst.st_size;
  if (rsrc_size < 0) return d::EINVAL_;

  uint64_t count = (uncomp_size + kChunkSize - 1) / kChunkSize;
  if (count == 0 || count > (kMaxUncompressedSize / kChunkSize) + 1) return d::EINVAL_;

  struct Chunk {
    int64_t off;
    int64_t len;
  };
  std::vector<Chunk> chunks(static_cast<size_t>(count));

  if (kind == 4) {
    uint8_t head[16];
    if (rsrc_size < 16 || !pread_exact(rsrc_fd, head, sizeof head, 0)) return d::EINVAL_;
    int64_t data_at = rd_be32(head);
    int64_t data_len = rd_be32(head + 8);
    int64_t table_need = 8 + static_cast<int64_t>(count) * 8;
    if (data_at < 16 || data_len < table_need || data_at > rsrc_size - data_len) return d::EINVAL_;
    std::vector<uint8_t> table(static_cast<size_t>(table_need));
    if (!pread_exact(rsrc_fd, table.data(), table.size(), data_at)) return d::EINVAL_;
    if (rd_le32(table.data() + 4) != count) return d::EINVAL_;
    for (size_t i = 0; i < count; ++i) {
      int64_t off = rd_le32(table.data() + 8 + 8 * i);
      int64_t len = rd_le32(table.data() + 12 + 8 * i);
      int64_t at = data_at + 4 + off;
      if (len <= 0 || len > static_cast<int64_t>(2 * kChunkSize) || at < 0 || at > rsrc_size - len)
        return d::EINVAL_;
      chunks[i] = {at, len};
    }
  } else {
    int64_t table_bytes = static_cast<int64_t>(count + 1) * 4;
    if (rsrc_size < table_bytes) return d::EINVAL_;
    std::vector<uint8_t> table(static_cast<size_t>(table_bytes));
    if (!pread_exact(rsrc_fd, table.data(), table.size(), 0)) return d::EINVAL_;
    for (size_t i = 0; i < count; ++i) {
      int64_t start = rd_le32(table.data() + 4 * i);
      int64_t end = rd_le32(table.data() + 4 * i + 4);
      if (start < table_bytes || end <= start || end - start > static_cast<int64_t>(2 * kChunkSize) ||
          end > rsrc_size)
        return d::EINVAL_;
      chunks[i] = {start, end - start};
    }
  }

  if (ftruncate(out_fd, 0) != 0) return d::err(errno);
  std::vector<uint8_t> in_buf(2 * kChunkSize);
  std::vector<uint8_t> out_buf(kChunkSize);
  off_t out_off = 0;

  for (size_t i = 0; i < count; ++i) {
    size_t clen = static_cast<size_t>(chunks[i].len);
    if (!pread_exact(rsrc_fd, in_buf.data(), clen, chunks[i].off)) return d::EIO_;
    size_t want = static_cast<size_t>(
        std::min<uint64_t>(kChunkSize, uncomp_size - static_cast<uint64_t>(i) * kChunkSize));
    if (!decode_block(kind, in_buf.data(), clen, out_buf.data(), want)) return d::EINVAL_;
    if (int e = pwrite_exact(out_fd, out_buf.data(), want, out_off)) return e;
    out_off += static_cast<off_t>(want);
  }
  return 0;
}

// ---- Positioned ResourceFork / decmpfs extended attribute API --------------------------

int get_attr(int held_fd, bool is_decmpfs, void* buf, size_t size, uint32_t pos, ssize_t* out_len) {
  if (is_decmpfs && pos != 0) return d::EINVAL_;
  char proc[32];
  path::format_proc_self_fd(proc, sizeof proc, held_fd);
  int fd = open_existing_fork(proc, is_decmpfs, O_RDONLY);
  if (fd < 0) return d::ENOATTR_;

  struct stat fst{};
  if (fstat(fd, &fst) != 0) {
    int e = d::err(errno);
    close(fd);
    return e;
  }
  uint64_t fsize = fst.st_size > 0 ? static_cast<uint64_t>(fst.st_size) : 0;
  if (!buf) {
    close(fd);
    *out_len = (pos < fsize) ? static_cast<ssize_t>(fsize - pos) : 0;
    return 0;
  }
  if (is_decmpfs) {
    if (size < fsize) {
      close(fd);
      return d::ERANGE_;
    }
    bool ok = fsize == 0 || pread_exact(fd, buf, static_cast<size_t>(fsize), 0);
    close(fd);
    if (!ok) return d::EIO_;
    *out_len = static_cast<ssize_t>(fsize);
    return 0;
  }
  // ResourceFork: positioned partial reads are valid and return up to `size` bytes.
  if (pos >= fsize || size == 0) {
    close(fd);
    *out_len = 0;
    return 0;
  }
  size_t to_read = static_cast<size_t>(std::min<uint64_t>(size, fsize - pos));
  bool ok = pread_exact(fd, buf, to_read, static_cast<off_t>(pos));
  close(fd);
  if (!ok) return d::EIO_;
  *out_len = static_cast<ssize_t>(to_read);
  return 0;
}

int set_attr(int held_fd, bool is_decmpfs, const void* buf, size_t size, uint32_t pos,
             int darwin_opts) {
  if ((darwin_opts & (kXattrCreate | kXattrReplace)) == (kXattrCreate | kXattrReplace))
    return d::EINVAL_;
  if (is_decmpfs && pos != 0) return d::EINVAL_;
  if (size > kMaxAttrSize) return d::E2BIG_;

  char proc[32];
  path::format_proc_self_fd(proc, sizeof proc, held_fd);

  int fd = open_existing_fork(proc, is_decmpfs, O_RDWR);
  bool existed = fd >= 0;
  if (existed && (darwin_opts & kXattrCreate)) {
    close(fd);
    return d::EEXIST_;
  }
  if (!existed && (darwin_opts & kXattrReplace)) {
    return d::ENOATTR_;
  }

  char created_path[path::kMax] = {};
  if (!existed) {
    uint64_t id = 0;
    fd = create_fork_file(is_decmpfs, &id, created_path, sizeof created_path);
    if (fd < 0) return d::err(errno);
    if (int e = write_inode_fork_id(proc, is_decmpfs, id)) {
      close(fd);
      unlink(created_path);
      return e;
    }
  } else if (is_decmpfs) {
    if (ftruncate(fd, 0) != 0) {
      int e = d::err(errno);
      close(fd);
      return e;
    }
  }

  int e = 0;
  if (size > 0) {
    if (!buf) {
      e = d::EFAULT_;
    } else {
      e = pwrite_exact(fd, buf, size, static_cast<off_t>(pos));
    }
  }
  close(fd);
  if (e && !existed) {
    unlink(created_path);
    remove_inode_fork_id(proc, is_decmpfs);
  }
  return e;
}

int remove_attr(int held_fd, bool is_decmpfs) {
  char proc[32];
  path::format_proc_self_fd(proc, sizeof proc, held_fd);
  uint64_t id = 0;
  if (!read_inode_fork_id(proc, is_decmpfs, &id)) return d::ENOATTR_;
  char fpath[path::kMax];
  bool existed = format_fork_path(fpath, sizeof fpath, is_decmpfs, id) && unlink(fpath) == 0;
  remove_inode_fork_id(proc, is_decmpfs);
  return existed ? 0 : d::ENOATTR_;
}

void list_attrs(int held_fd, int darwin_opts, bool* has_rsrc, bool* has_decmpfs) {
  *has_rsrc = false;
  *has_decmpfs = false;
  char proc[32];
  path::format_proc_self_fd(proc, sizeof proc, held_fd);
  auto probe = [&](bool decmp) -> bool {
    int fd = open_existing_fork(proc, decmp, O_RDONLY);
    if (fd < 0) return false;
    close(fd);
    return true;
  };
  *has_rsrc = probe(false);
  if (darwin_opts & kXattrShowCompression) *has_decmpfs = probe(true);
}

int materialize_on_compress(int held_fd, const struct stat& st, bool* materialized) {
  *materialized = false;
  if (!S_ISREG(st.st_mode)) return 0;

  char proc[32];
  path::format_proc_self_fd(proc, sizeof proc, held_fd);

  int dfd = open_existing_fork(proc, true, O_RDONLY);
  if (dfd < 0) return 0;  // No staged com.apple.decmpfs; regular flag update.

  struct stat dst{};
  if (fstat(dfd, &dst) != 0 || dst.st_size < 16 || static_cast<size_t>(dst.st_size) > kMaxAttrSize) {
    close(dfd);
    return d::EINVAL_;
  }
  std::vector<uint8_t> attr(static_cast<size_t>(dst.st_size));
  bool read_ok = pread_exact(dfd, attr.data(), attr.size(), 0);
  close(dfd);
  if (!read_ok) return d::EIO_;

  uint32_t kind = rd_le32(attr.data() + 4);
  int rfd = -1;
  if (in_resource_fork(kind)) {
    rfd = open_existing_fork(proc, false, O_RDONLY);
    if (rfd < 0) return d::EINVAL_;
  }

  bool restored_mode = false;
  int wfd = open(proc, O_WRONLY | O_CLOEXEC);
  if (wfd < 0 && errno == EACCES) {
    if (chmod(proc, (st.st_mode & 07777u) | 0200u) == 0) {
      restored_mode = true;
      wfd = open(proc, O_WRONLY | O_CLOEXEC);
    }
  }
  if (wfd < 0) {
    int e = d::err(errno);
    if (restored_mode) chmod(proc, st.st_mode & 07777u);
    if (rfd >= 0) close(rfd);
    return e;
  }

  int e = decode_to_fd(attr.data(), attr.size(), rfd, wfd);
  close(wfd);
  if (rfd >= 0) close(rfd);
  if (restored_mode) chmod(proc, st.st_mode & 07777u);
  if (e != 0) return e;

  unlink_fork_if_present(proc, true);
  unlink_fork_if_present(proc, false);
  *materialized = true;
  return 0;
}

void cleanup_on_unlink(const char* host_path) {
  if (!host_path || !*host_path) return;
  uint64_t id = 0;
  bool has_r = lgetxattr(host_path, kRsrcIdAttr, &id, sizeof id) == sizeof id && id != 0;
  uint64_t did = 0;
  bool has_d = lgetxattr(host_path, kDecmpfsIdAttr, &did, sizeof did) == sizeof did && did != 0;
  if (!has_r && !has_d) return;

  struct stat st{};
  if (lstat(host_path, &st) != 0 || !S_ISREG(st.st_mode) || st.st_nlink > 1) return;
  char fpath[path::kMax];
  if (has_r && format_fork_path(fpath, sizeof fpath, false, id)) unlink(fpath);
  if (has_d && format_fork_path(fpath, sizeof fpath, true, did)) unlink(fpath);
}

}  // namespace idroid::decmpfs
