// SPDX-License-Identifier: GPL-3.0-or-later

// Host test of AppleFSCompression (decmpfs) decoding and positioned com.apple.ResourceFork /
// com.apple.decmpfs staging + transparent materialization on fchflags(UF_COMPRESSED)
// (kernel/decmpfs.cpp, kernel/bsd_fs.cpp).
//   scripts/test-host.sh
#include <dirent.h>
#include <fcntl.h>
#include <sys/stat.h>
#include <unistd.h>

#include <atomic>
#include <cerrno>
#include <cstdarg>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <string>
#include <vector>

#include "../../kernel/darwin.h"
#include "../../kernel/decmpfs.h"
#include "../../kernel/path.h"
#include "../../kernel/proc.h"
#include "../../kernel/shm.h"
#include "../../kernel/trap.h"

namespace idroid {
uint32_t g_log_mask = 0;
char g_exe_path[1024];
void logf(const char* fmt, ...) {
  va_list ap;
  va_start(ap, fmt);
  vfprintf(stderr, fmt, ap);
  va_end(ap);
  fputc('\n', stderr);
}
[[noreturn]] void fatal(const char* fmt, ...) {
  va_list ap;
  va_start(ap, fmt);
  vfprintf(stderr, fmt, ap);
  va_end(ap);
  fputc('\n', stderr);
  abort();
}
bool is_log_file(int, const char*) { return false; }

namespace diskimage {
int detach(const char*, bool) { return darwin::EINVAL_; }
}  // namespace diskimage

namespace sem {
void wait(std::atomic<uint32_t>*) {}
int trywait(std::atomic<uint32_t>*) { return darwin::EAGAIN_; }
void post(std::atomic<uint32_t>*) {}
}  // namespace sem

namespace threads {
void qos_nice_background(bool) {}
}  // namespace threads

namespace trap {
bool fs_call(Ctx& c, int n, const uint64_t* a, Sys* out);
bool copy_in(void* dst, uint64_t src, size_t n) {
  if (n && !src) return false;
  if (n) memcpy(dst, reinterpret_cast<const void*>(static_cast<uintptr_t>(src)), n);
  return true;
}
bool copy_out(uint64_t dst, const void* src, size_t n) {
  if (n && !dst) return false;
  if (n) memcpy(reinterpret_cast<void*>(static_cast<uintptr_t>(dst)), src, n);
  return true;
}
const char* bsd_name(int) { return "test"; }
bool synthetic_device(const char*) { return false; }
bool is_anonymous_pipe(int) { return false; }
bool icmp_poll_err_is_readable(int) { return false; }
Sys checked_truncate(const char*, int64_t) { return Sys::fail(darwin::ENOSYS_); }
int close_guest_slot(int fd) { return close(fd); }
}  // namespace trap
}  // namespace idroid

using namespace idroid;
using namespace idroid::trap;

static int failures;

static void check(bool ok, const char* what) {
  if (!ok) {
    fprintf(stderr, "FAIL %s\n", what);
    ++failures;
  } else {
    printf("ok %s\n", what);
  }
}

static void push_le16(std::vector<uint8_t>& v, uint16_t x) {
  v.push_back(static_cast<uint8_t>(x & 0xff));
  v.push_back(static_cast<uint8_t>((x >> 8) & 0xff));
}
static void push_le24(std::vector<uint8_t>& v, uint32_t x) {
  v.push_back(static_cast<uint8_t>(x & 0xff));
  v.push_back(static_cast<uint8_t>((x >> 8) & 0xff));
  v.push_back(static_cast<uint8_t>((x >> 16) & 0xff));
}
static void push_le32(std::vector<uint8_t>& v, uint32_t x) {
  for (int i = 0; i < 4; ++i) v.push_back(static_cast<uint8_t>((x >> (i * 8)) & 0xff));
}
static void push_le64(std::vector<uint8_t>& v, uint64_t x) {
  for (int i = 0; i < 8; ++i) v.push_back(static_cast<uint8_t>((x >> (i * 8)) & 0xff));
}
static void push_be32(std::vector<uint8_t>& v, uint32_t x) {
  for (int i = 3; i >= 0; --i) v.push_back(static_cast<uint8_t>((x >> (i * 8)) & 0xff));
}

static std::vector<uint8_t> make_decmpfs_hdr(uint32_t kind, uint64_t size) {
  std::vector<uint8_t> h;
  push_le32(h, decmpfs::kMagic);
  push_le32(h, kind);
  push_le64(h, size);
  return h;
}

static uint32_t adler32_test(const uint8_t* data, size_t len) {
  uint32_t s1 = 1, s2 = 0;
  for (size_t i = 0; i < len; ++i) {
    s1 = (s1 + data[i]) % 65521u;
    s2 = (s2 + s1) % 65521u;
  }
  return (s2 << 16) | s1;
}

static std::vector<uint8_t> zlib_compress_vec(const uint8_t* data, size_t len) {
  std::vector<uint8_t> out = {0x78, 0x01};
  size_t off = 0;
  do {
    size_t n = std::min<size_t>(0xffffu, len - off);
    bool last = (off + n >= len);
    out.push_back(last ? 0x01 : 0x00);
    push_le16(out, static_cast<uint16_t>(n));
    push_le16(out, static_cast<uint16_t>(n ^ 0xffffu));
    out.insert(out.end(), data + off, data + off + n);
    off += n;
  } while (off < len);
  push_be32(out, adler32_test(data, len));
  return out;
}

// Encodes a valid LZBITMAP compressed chunk containing literal bytes followed by repeated
// bytes with period change and a 0xf repeat count.
// Specifically: emits "ABCD1234" (8 literals, bitmap 0xff, period unchanged = 8),
// then repeats the previous 4 bytes ("1234") 5 times using bitmap index 3 (mask=0x00,
// period_bytes=1 -> period=4) repeated 4 times (32 bytes) + 1 more time for 4 bytes = 44 bytes!
static std::vector<uint8_t> make_lzbitmap_compressed(std::vector<uint8_t>* expected_out) {
  expected_out->clear();
  const char* head = "ABCD1234";
  expected_out->insert(expected_out->end(), head, head + 8);
  for (int i = 0; i < 36; ++i) expected_out->push_back(static_cast<uint8_t>("1234"[i % 4]));

  // Build chunk body:
  //   [0..5]   chunk header: len(u24), decmp_len(u24)
  //   [6..14]  meta_off_1(u24), meta_off_2(u24), meta_off_3(u24)
  //   [15..]   data: "ABCD1234" (8 bytes)
  //   meta_1:  period = 4 (1 byte: 0x04)
  //   meta_2:  inline bitmap 0xff (for bmp_num=0, 0 period bytes)
  //   meta_3:  nibbles:
  //            nibble 0: 0x0 (inline bitmap from meta_2, period_bytes=0) -> emits "ABCD1234"
  //            nibble 1: 0x3 (bitmap table[0]: mask=0x00, period_bytes=1) -> reads period=4, emits 8B
  //            nibble 2: 0x4 (bitmap table[1]: mask=0x00, period_bytes=0) -> repeats 4 times!
  //            nibble 3: 0xf (repeat marker)
  //            nibble 4: 0x0 (repeat = 4 + 0 = 4 -> 32 bytes; stops at decmp_len=44 after 28B!)
  //   tail 17B: 12 10-bit entries:
  //            entry 0 (idx 3): mask=0x00, period_bytes=1 (bits 0..7=0, bit 8=1, bit 9=0)
  //            entry 1 (idx 4): mask=0x00, period_bytes=0 (all 0)
  //            entries 2..11: all 0
  std::vector<uint8_t> chunk;
  chunk.resize(15, 0);
  chunk.insert(chunk.end(), head, head + 8);  // data at offset 15..22

  uint32_t off1 = static_cast<uint32_t>(chunk.size());
  chunk.push_back(4);  // meta_1: period = 4

  uint32_t off2 = static_cast<uint32_t>(chunk.size());
  chunk.push_back(0xff);  // meta_2: all-literal mask

  uint32_t off3 = static_cast<uint32_t>(chunk.size());
  // Packed nibbles (low nibble first):
  //   byte 0: low=0x0, high=0x3
  //   byte 1: low=0x4, high=0xf
  //   byte 2: low=0x0, high=0x0
  chunk.push_back(0x30);
  chunk.push_back(0xf4);
  chunk.push_back(0x00);

  // 17-byte bitmap table tail (12 entries * 10 bits = 120 bits).
  // Entry 0 is bits [0..9]: mask=0x00 (bits 0..7), period_bytes=1 (bit 8 = 1, bit 9 = 0).
  uint8_t tail[17] = {};
  tail[1] = 0x01;  // bit 8 = 1
  chunk.insert(chunk.end(), tail, tail + sizeof tail);

  uint32_t clen = static_cast<uint32_t>(chunk.size());
  uint32_t dlen = static_cast<uint32_t>(expected_out->size());
  std::vector<uint8_t> hdr;
  push_le24(hdr, clen);
  push_le24(hdr, dlen);
  push_le24(hdr, off1);
  push_le24(hdr, off2);
  push_le24(hdr, off3);
  memcpy(chunk.data(), hdr.data(), 15);

  std::vector<uint8_t> stream;
  push_le32(stream, 0x094d425au);  // "ZBM\t"
  stream.insert(stream.end(), chunk.begin(), chunk.end());
  // Final zero-length terminator chunk: len=6, decmp_len=0
  push_le24(stream, 6);
  push_le24(stream, 0);
  return stream;
}

// Encodes an uncompressed LZBITMAP chunk stream.
static std::vector<uint8_t> make_lzbitmap_uncompressed(const uint8_t* data, size_t len) {
  std::vector<uint8_t> stream;
  push_le32(stream, 0x094d425au);
  size_t off = 0;
  while (off < len) {
    size_t n = std::min<size_t>(0x8000, len - off);
    push_le24(stream, static_cast<uint32_t>(n + 6));
    push_le24(stream, static_cast<uint32_t>(n));
    stream.insert(stream.end(), data + off, data + off + n);
    off += n;
  }
  push_le24(stream, 6);
  push_le24(stream, 0);
  return stream;
}

static int count_dir_entries(const char* path) {
  DIR* d = opendir(path);
  if (!d) return 0;
  int n = 0;
  while (struct dirent* e = readdir(d)) {
    if (strcmp(e->d_name, ".") != 0 && strcmp(e->d_name, "..") != 0) ++n;
  }
  closedir(d);
  return n;
}

static Sys call_fs(int num, uint64_t a0, uint64_t a1 = 0, uint64_t a2 = 0, uint64_t a3 = 0,
                   uint64_t a4 = 0, uint64_t a5 = 0) {
  Ctx c{};
  uint64_t args[6] = {a0, a1, a2, a3, a4, a5};
  Sys out{};
  if (!fs_call(c, num, args, &out)) fatal("fs_call did not handle syscall %d", num);
  return out;
}

int main() {
  char dir[256] = {};
  const char* tmp = getenv("TMPDIR");
  if (!tmp || !*tmp) tmp = access("/data/local/tmp", W_OK) == 0 ? "/data/local/tmp" : "/tmp";
  snprintf(dir, sizeof dir, "%s/decmpfstest.XXXXXX", tmp);
  if (!mkdtemp(dir)) {
    perror("mkdtemp");
    return 2;
  }
  path::set_root(dir);
  path::set_shm_parent(dir);
  shm::init();
  proc::init_first(getpid());

  // 1. Pure codec tests: uncompressed (1, 9, 10), zlib (3, 4), LZVN (7, 8), LZFSE (11, 12),
  //    LZBITMAP (13, 14).
  {
    const char* msg = "Hello decmpfs world!";
    size_t mlen = strlen(msg);
    std::vector<uint8_t> out(mlen);
    check(decmpfs::decode_block(1, reinterpret_cast<const uint8_t*>(msg), mlen, out.data(), mlen) &&
              memcmp(out.data(), msg, mlen) == 0,
          "decode_block type 1 uncompressed");

    // Zlib stored block, fixed Huffman, dynamic Huffman, and decmpfs 0xff stored marker.
    auto z = zlib_compress_vec(reinterpret_cast<const uint8_t*>(msg), mlen);
    std::fill(out.begin(), out.end(), 0);
    check(decmpfs::decode_block(3, z.data(), z.size(), out.data(), mlen) &&
              memcmp(out.data(), msg, mlen) == 0,
          "decode_block type 3 zlib stored block");
    {
      static const uint8_t zfixed[] = {
          0x78, 0x9c, 0xf3, 0x48, 0xcd, 0xc9, 0xc9, 0x57, 0x48, 0x49, 0x4d,
          0xce, 0x2d, 0x48, 0x2b, 0x56, 0x28, 0xcf, 0x2f, 0xca, 0x49, 0x51,
          0x54, 0xf0, 0xc0, 0x29, 0xa8, 0x08, 0x00, 0xaa, 0x26, 0x11, 0x14,
      };
      const char* zf_want = "Hello decmpfs world! Hello decmpfs world! Hello!";
      std::vector<uint8_t> zf_out(strlen(zf_want));
      check(decmpfs::decode_block(3, zfixed, sizeof zfixed, zf_out.data(), zf_out.size()) &&
                memcmp(zf_out.data(), zf_want, zf_out.size()) == 0,
            "decode_block type 3 zlib fixed Huffman");
    }
    {
      static const uint8_t zdyn[] = {
          0x78, 0xda, 0x8d, 0xd0, 0x4b, 0x0a, 0x02, 0x31, 0x10, 0x00, 0xd1, 0xbd, 0xa7, 0xf0,
          0x02, 0x81, 0x74, 0x77, 0xbe, 0xde, 0x46, 0xc6, 0x08, 0x03, 0xf3, 0x09, 0xce, 0xfd,
          0x41, 0x41, 0xb2, 0x4e, 0x6d, 0x8b, 0x5a, 0xbd, 0x6d, 0x3d, 0x9a, 0xf3, 0xde, 0x3f,
          0xee, 0xcf, 0xde, 0xb7, 0xe6, 0xde, 0x97, 0x5b, 0xce, 0xbd, 0x7f, 0xda, 0x75, 0xad,
          0xe7, 0xe1, 0x5e, 0x6d, 0xd9, 0xfb, 0xaf, 0xf9, 0xdb, 0xf6, 0x1f, 0x65, 0x32, 0xca,
          0x18, 0x75, 0x32, 0xea, 0x18, 0x6d, 0x32, 0xda, 0x18, 0xc3, 0x64, 0x0c, 0x63, 0x8c,
          0x93, 0x31, 0x8e, 0x31, 0x4d, 0xc6, 0x34, 0xc6, 0x4c, 0x79, 0x0a, 0xe5, 0xa9, 0x90,
          0x47, 0x3c, 0xe4, 0x11, 0x81, 0x3c, 0xa2, 0x90, 0x47, 0x0c, 0xf2, 0x48, 0x80, 0x3c,
          0x12, 0x21, 0x8f, 0x24, 0xca, 0x93, 0x29, 0x4f, 0xa1, 0x3c, 0x15, 0xf2, 0xa8, 0x87,
          0x3c, 0x2a, 0x90, 0x47, 0x15, 0xf2, 0xa8, 0x41, 0x1e, 0x0d, 0x90, 0x47, 0x23, 0xe4,
          0xd1, 0x44, 0x79, 0x32, 0xe5, 0x29, 0x94, 0xa7, 0x42, 0x1e, 0xf3, 0x90, 0xc7, 0x04,
          0xf2, 0x98, 0x42, 0x1e, 0x33, 0xc8, 0x63, 0x01, 0xf2, 0x58, 0x84, 0x3c, 0x96, 0x28,
          0x4f, 0xa6, 0x3c, 0x85, 0xf2, 0xd4, 0x29, 0xcf, 0x17, 0xce, 0x2c, 0x38, 0x62,
      };
      std::string zd_want;
      for (int i = 0; i < 40; ++i) {
        char line[64];
        snprintf(line, sizeof line, "line-%03d: apple-fs-compression-decmpfs-%d\n", i, i % 7);
        zd_want += line;
      }
      std::vector<uint8_t> zd_out(zd_want.size());
      check(decmpfs::decode_block(3, zdyn, sizeof zdyn, zd_out.data(), zd_out.size()) &&
                memcmp(zd_out.data(), zd_want.data(), zd_want.size()) == 0,
            "decode_block type 3 zlib dynamic Huffman");
    }
    std::vector<uint8_t> zstored = {0xff};
    zstored.insert(zstored.end(), msg, msg + mlen);
    std::fill(out.begin(), out.end(), 0);
    check(decmpfs::decode_block(3, zstored.data(), zstored.size(), out.data(), mlen) &&
              memcmp(out.data(), msg, mlen) == 0,
          "decode_block type 3 zlib stored marker");

    // LZVN stream: sml_l(4) "ABCD" + sml_d(L=0, M=4, D=4 -> "ABCD") + pre_d(L=1, M=3 -> "!" + "BCD")
    //              + sml_m(M=2 -> "AB") + nop(0x0e) + eos(0x06 + 7 zero bytes)
    // Expected: "ABCD" + "ABCD" + "!" + "BCD" + "AB" = "ABCDABCD!BCDAB" (Wait: after "ABCDABCD!",
    // D=4 points to 'B' in "BCD!" -> "BCD", then sml_m(2) at D=4 points to '!' -> "!B").
    std::vector<uint8_t> lzvn = {
        0xe4, 'A', 'B', 'C', 'D',  // sml_l: 4 literals "ABCD"
        0x08, 0x04,                // sml_d: L=0, M=1+3=4, D=4 -> "ABCD"
        0x46, '!',                 // pre_d: L=1 ('!'), M=0+3=3, D=4 -> "!BCD"
        0xf2,                      // sml_m: M=2, D=4 -> "!B"
        0x0e,                      // nop
        0x06, 0, 0, 0, 0, 0, 0, 0  // eos (8 bytes)
    };
    const char* want_lzvn = "ABCDABCD!BCD!B";
    std::vector<uint8_t> lzvn_out(strlen(want_lzvn));
    check(decmpfs::decode_block(7, lzvn.data(), lzvn.size(), lzvn_out.data(), lzvn_out.size()) &&
              memcmp(lzvn_out.data(), want_lzvn, lzvn_out.size()) == 0,
          "decode_block type 7 LZVN opcodes");

    // LZVN stored marker (0x06 prefix).
    std::vector<uint8_t> lzvn_stored = {0x06};
    lzvn_stored.insert(lzvn_stored.end(), msg, msg + mlen);
    std::fill(out.begin(), out.end(), 0);
    check(decmpfs::decode_block(7, lzvn_stored.data(), lzvn_stored.size(), out.data(), mlen) &&
              memcmp(out.data(), msg, mlen) == 0,
          "decode_block type 7 LZVN stored marker");

    // LZFSE: bvx- raw block + bvxn LZVN block + bvx$ EOS.
    std::vector<uint8_t> lzfse;
    push_le32(lzfse, 0x2d787662u);  // bvx-
    push_le32(lzfse, 5);
    const char* pfx = "HEAD:";
    lzfse.insert(lzfse.end(), pfx, pfx + 5);
    push_le32(lzfse, 0x6e787662u);  // bvxn
    push_le32(lzfse, static_cast<uint32_t>(strlen(want_lzvn)));
    push_le32(lzfse, static_cast<uint32_t>(lzvn.size()));
    lzfse.insert(lzfse.end(), lzvn.begin(), lzvn.end());
    push_le32(lzfse, 0x24787662u);  // bvx$
    std::string want_lzfse = std::string("HEAD:") + want_lzvn;
    std::vector<uint8_t> lzfse_out(want_lzfse.size());
    check(decmpfs::decode_block(11, lzfse.data(), lzfse.size(), lzfse_out.data(),
                                lzfse_out.size()) &&
              memcmp(lzfse_out.data(), want_lzfse.data(), want_lzfse.size()) == 0,
          "decode_block type 11 LZFSE bvx- + bvxn + bvx$");

    // LZFSE stored marker (leading byte != 'b').
    std::vector<uint8_t> lzfse_stored = {0xff};
    lzfse_stored.insert(lzfse_stored.end(), msg, msg + mlen);
    std::fill(out.begin(), out.end(), 0);
    check(decmpfs::decode_block(11, lzfse_stored.data(), lzfse_stored.size(), out.data(), mlen) &&
              memcmp(out.data(), msg, mlen) == 0,
          "decode_block type 11 LZFSE stored marker");

    // LZBITMAP compressed chunk (table bitmap + inline bitmap + period update + repeat run).
    std::vector<uint8_t> want_zbm;
    auto zbm = make_lzbitmap_compressed(&want_zbm);
    std::vector<uint8_t> zbm_out(want_zbm.size());
    check(decmpfs::decode_block(13, zbm.data(), zbm.size(), zbm_out.data(), zbm_out.size()) &&
              zbm_out == want_zbm,
          "decode_block type 13 LZBITMAP compressed chunk");

    // LZBITMAP uncompressed chunk + stored marker (0xff).
    auto zbm_raw = make_lzbitmap_uncompressed(reinterpret_cast<const uint8_t*>(msg), mlen);
    std::fill(out.begin(), out.end(), 0);
    check(decmpfs::decode_block(13, zbm_raw.data(), zbm_raw.size(), out.data(), mlen) &&
              memcmp(out.data(), msg, mlen) == 0,
          "decode_block type 13 LZBITMAP uncompressed chunk");
    std::vector<uint8_t> zbm_stored = {0xff};
    zbm_stored.insert(zbm_stored.end(), msg, msg + mlen);
    std::fill(out.begin(), out.end(), 0);
    check(decmpfs::decode_block(13, zbm_stored.data(), zbm_stored.size(), out.data(), mlen) &&
              memcmp(out.data(), msg, mlen) == 0,
          "decode_block type 13 LZBITMAP stored marker");

    // Reject truncated / malformed inputs cleanly.
    uint8_t bad[4] = {0, 0, 0, 0};
    check(!decmpfs::decode_lzbitmap(bad, sizeof bad, out.data(), mlen),
          "decode_lzbitmap rejects bad magic");
    check(!decmpfs::decode_lzfse(bad, sizeof bad, out.data(), mlen),
          "decode_lzfse rejects bad magic");
    check(!decmpfs::decode_lzvn(bad, 1, out.data(), mlen), "decode_lzvn rejects truncated stream");
    check(!decmpfs::decode_zlib(bad, sizeof bad, out.data(), mlen),
          "decode_zlib rejects invalid zlib stream");
  }

  // 2. End-to-end AAAssetExtractor workflow via bsd_fs syscalls:
  //    Multi-chunk (> 64 KiB) LZBITMAP type 14 with positioned com.apple.ResourceFork writes
  //    (chunks written at pos=12, offset table written afterward at pos=0 without truncating).
  {
    std::vector<uint8_t> expected(70000);
    for (size_t i = 0; i < expected.size(); ++i)
      expected[i] = static_cast<uint8_t>((i * 37 + 11) & 0xff);

    auto c0 = make_lzbitmap_uncompressed(expected.data(), decmpfs::kChunkSize);
    auto c1 = make_lzbitmap_uncompressed(expected.data() + decmpfs::kChunkSize,
                                         expected.size() - decmpfs::kChunkSize);
    std::vector<uint8_t> chunks;
    chunks.insert(chunks.end(), c0.begin(), c0.end());
    chunks.insert(chunks.end(), c1.begin(), c1.end());

    // Table for 2 chunks: 3 uint32 offsets (12 bytes): [12, 12+c0.size, 12+c0.size+c1.size]
    std::vector<uint8_t> table;
    push_le32(table, 12);
    push_le32(table, static_cast<uint32_t>(12 + c0.size()));
    push_le32(table, static_cast<uint32_t>(12 + c0.size() + c1.size()));

    char host_file[512];
    snprintf(host_file, sizeof host_file, "%s/asset14.dat", dir);
    int fd = open(host_file, O_CREAT | O_RDWR | O_TRUNC, 0644);
    check(fd >= 0, "create asset14.dat");

    const char* kRsrc = "com.apple.ResourceFork";
    const char* kDecmp = "com.apple.decmpfs";

    // B_fsetxattr(fd, "com.apple.ResourceFork", chunks, len, pos=12, 0)
    Sys r = call_fs(237, fd, reinterpret_cast<uint64_t>(kRsrc),
                    reinterpret_cast<uint64_t>(chunks.data()), chunks.size(), 12, 0);
    check(!r.err, "fsetxattr ResourceFork at pos=12");

    // XATTR_CREATE fails when ResourceFork already exists.
    r = call_fs(237, fd, reinterpret_cast<uint64_t>(kRsrc),
                reinterpret_cast<uint64_t>(table.data()), table.size(), 0, 0x2);
    check(r.err == darwin::EEXIST_, "fsetxattr ResourceFork XATTR_CREATE -> EEXIST");

    // Write offset table at pos=0 without truncating!
    r = call_fs(237, fd, reinterpret_cast<uint64_t>(kRsrc),
                reinterpret_cast<uint64_t>(table.data()), table.size(), 0, 0);
    check(!r.err, "fsetxattr ResourceFork table at pos=0");

    // B_fgetxattr size query must return full 12 + chunks.size().
    r = call_fs(235, fd, reinterpret_cast<uint64_t>(kRsrc), 0, 0, 0, 0x20);
    check(!r.err && r.v0 == 12 + chunks.size(), "fgetxattr ResourceFork reports full size");

    // Positioned read at offset 12 returns chunk 0 magic "ZBM\t".
    uint8_t probe[4] = {};
    r = call_fs(235, fd, reinterpret_cast<uint64_t>(kRsrc), reinterpret_cast<uint64_t>(probe),
                sizeof probe, 12, 0x20);
    check(!r.err && r.v0 == 4 && memcmp(probe, c0.data(), 4) == 0,
          "fgetxattr ResourceFork positioned read at pos=12");

    // Write 16-byte com.apple.decmpfs header (kind=14, size=70000).
    auto hdr = make_decmpfs_hdr(14, expected.size());
    r = call_fs(237, fd, reinterpret_cast<uint64_t>(kDecmp), reinterpret_cast<uint64_t>(hdr.data()),
                hdr.size(), 0, 0);
    check(!r.err, "fsetxattr com.apple.decmpfs kind=14");

    // flistxattr without XATTR_SHOWCOMPRESSION lists ResourceFork only; with 0x20 lists both.
    char listbuf[256] = {};
    r = call_fs(241, fd, reinterpret_cast<uint64_t>(listbuf), sizeof listbuf, 0);
    std::string l0(listbuf, r.err ? 0 : r.v0);
    check(!r.err && l0.find(kRsrc) != std::string::npos && l0.find(kDecmp) == std::string::npos,
          "flistxattr hides decmpfs without XATTR_SHOWCOMPRESSION");

    memset(listbuf, 0, sizeof listbuf);
    r = call_fs(241, fd, reinterpret_cast<uint64_t>(listbuf), sizeof listbuf, 0x20);
    std::string l1(listbuf, r.err ? 0 : r.v0);
    check(!r.err && l1.find(kRsrc) != std::string::npos && l1.find(kDecmp) != std::string::npos,
          "flistxattr shows ResourceFork and decmpfs with XATTR_SHOWCOMPRESSION");

    // Truncate data fork to 0 and commit with fchflags(fd, UF_COMPRESSED = 0x20).
    check(ftruncate(fd, 0) == 0, "ftruncate before UF_COMPRESSED");
    r = call_fs(35, fd, darwin::UF_COMPRESSED_);
    check(!r.err, "fchflags(UF_COMPRESSED) materializes type 14 multi-chunk file");

    struct stat st{};
    std::vector<uint8_t> got(expected.size());
    check(fstat(fd, &st) == 0 && static_cast<size_t>(st.st_size) == expected.size() &&
              pread(fd, got.data(), got.size(), 0) == static_cast<ssize_t>(got.size()) &&
              got == expected,
          "materialized type 14 file matches expected 70000 bytes");
    check((darwin::get_guest_flags(nullptr, fd) & darwin::UF_COMPRESSED_) == 0,
          "UF_COMPRESSED cleared after materialization");
    r = call_fs(235, fd, reinterpret_cast<uint64_t>(kDecmp), 0, 0, 0, 0x20);
    check(r.err == darwin::ENOATTR_, "com.apple.decmpfs removed after materialization");
    r = call_fs(235, fd, reinterpret_cast<uint64_t>(kRsrc), 0, 0, 0, 0x20);
    check(r.err == darwin::ENOATTR_, "com.apple.ResourceFork removed after materialization");

    close(fd);
    unlink(host_file);
  }

  // 3. Inline type 13 (LZBITMAP) + ResourceFork type 4 (classic zlib header) + plain UF_COMPRESSED.
  {
    std::vector<uint8_t> want_zbm;
    auto zbm = make_lzbitmap_compressed(&want_zbm);
    auto attr = make_decmpfs_hdr(13, want_zbm.size());
    attr.insert(attr.end(), zbm.begin(), zbm.end());

    char host_file[512];
    snprintf(host_file, sizeof host_file, "%s/inline13.dat", dir);
    int fd = open(host_file, O_CREAT | O_RDWR | O_TRUNC, 0644);
    check(fd >= 0, "create inline13.dat");
    const char* kDecmp = "com.apple.decmpfs";
    Sys r = call_fs(237, fd, reinterpret_cast<uint64_t>(kDecmp),
                    reinterpret_cast<uint64_t>(attr.data()), attr.size(), 0, 0);
    check(!r.err, "fsetxattr inline type 13 decmpfs");
    r = call_fs(35, fd, darwin::UF_COMPRESSED_);
    check(!r.err, "fchflags(UF_COMPRESSED) materializes inline type 13");
    std::vector<uint8_t> got(want_zbm.size());
    struct stat st{};
    check(fstat(fd, &st) == 0 && static_cast<size_t>(st.st_size) == want_zbm.size() &&
              pread(fd, got.data(), got.size(), 0) == static_cast<ssize_t>(got.size()) &&
              got == want_zbm,
          "materialized inline type 13 bytes match");
    close(fd);
    unlink(host_file);

    // Classic zlib type 4 resource fork.
    std::vector<uint8_t> zplain(70000);
    for (size_t i = 0; i < zplain.size(); ++i) zplain[i] = static_cast<uint8_t>((i / 7) & 0xff);
    auto zc0 = zlib_compress_vec(zplain.data(), decmpfs::kChunkSize);
    auto zc1 = zlib_compress_vec(zplain.data() + decmpfs::kChunkSize,
                                 zplain.size() - decmpfs::kChunkSize);
    // Classic resource fork layout: 256-byte header -> data at offset 256:
    //   [256..259] be32 data_section_len (without this 4B field)
    //   [260..263] le32 chunk_count = 2
    //   [264..279] 2 * (le32 rel_off_from_260, le32 chunk_len)
    //   [280..]    zc0, zc1
    std::vector<uint8_t> rsrc4(256, 0);
    uint32_t table_inner = 4 + 2 * 8;  // 20 bytes from offset 260
    uint32_t data_len = static_cast<uint32_t>(4 + table_inner + zc0.size() + zc1.size());
    std::vector<uint8_t> h16;
    push_be32(h16, 256);
    push_be32(h16, 256 + data_len);
    push_be32(h16, data_len);
    push_be32(h16, 0);
    memcpy(rsrc4.data(), h16.data(), 16);
    push_be32(rsrc4, data_len - 4);
    push_le32(rsrc4, 2);
    push_le32(rsrc4, table_inner);
    push_le32(rsrc4, static_cast<uint32_t>(zc0.size()));
    push_le32(rsrc4, static_cast<uint32_t>(table_inner + zc0.size()));
    push_le32(rsrc4, static_cast<uint32_t>(zc1.size()));
    rsrc4.insert(rsrc4.end(), zc0.begin(), zc0.end());
    rsrc4.insert(rsrc4.end(), zc1.begin(), zc1.end());

    snprintf(host_file, sizeof host_file, "%s/zlib4.dat", dir);
    fd = open(host_file, O_CREAT | O_RDWR | O_TRUNC, 0644);
    const char* kRsrc = "com.apple.ResourceFork";
    auto h4 = make_decmpfs_hdr(4, zplain.size());
    check(!call_fs(237, fd, reinterpret_cast<uint64_t>(kRsrc),
                   reinterpret_cast<uint64_t>(rsrc4.data()), rsrc4.size(), 0, 0)
               .err &&
              !call_fs(237, fd, reinterpret_cast<uint64_t>(kDecmp),
                       reinterpret_cast<uint64_t>(h4.data()), h4.size(), 0, 0)
                   .err &&
              !call_fs(35, fd, darwin::UF_COMPRESSED_).err,
          "type 4 zlib ResourceFork materializes cleanly");
    got.assign(zplain.size(), 0);
    check(fstat(fd, &st) == 0 && static_cast<size_t>(st.st_size) == zplain.size() &&
              pread(fd, got.data(), got.size(), 0) == static_cast<ssize_t>(got.size()) &&
              got == zplain,
          "materialized type 4 zlib 70000 bytes match");
    close(fd);
    unlink(host_file);

    // fchflags(UF_COMPRESSED) WITHOUT staged decmpfs preserves the flag (xattrtest parity).
    snprintf(host_file, sizeof host_file, "%s/plainflag.dat", dir);
    fd = open(host_file, O_CREAT | O_RDWR | O_TRUNC, 0644);
    check(!call_fs(35, fd, darwin::UF_COMPRESSED_).err &&
              darwin::get_guest_flags(nullptr, fd) == darwin::UF_COMPRESSED_,
          "fchflags(UF_COMPRESSED) without decmpfs keeps flag");
    close(fd);
    unlink(host_file);

    // Uncommitted ResourceFork is cleaned up on B_unlink.
    snprintf(host_file, sizeof host_file, "%s/orphan.dat", dir);
    fd = open(host_file, O_CREAT | O_RDWR | O_TRUNC, 0644);
    const char* junk = "uncommitted";
    check(!call_fs(237, fd, reinterpret_cast<uint64_t>(kRsrc), reinterpret_cast<uint64_t>(junk),
                   strlen(junk), 0, 0)
               .err,
          "stage uncommitted ResourceFork");
    close(fd);
    const char* guest_orphan = "/orphan.dat";
    check(!call_fs(10, reinterpret_cast<uint64_t>(guest_orphan)).err, "B_unlink orphan.dat");
  }

  char fork_dir[512];
  snprintf(fork_dir, sizeof fork_dir, "%s/fork", path::shm_dir());
  check(count_dir_entries(fork_dir) == 0, "no leaked fork staging files remain");
  rmdir(fork_dir);
  rmdir(path::shm_dir());
  rmdir(dir);

  if (failures) {
    fprintf(stderr, "decmpfstest: %d failed\n", failures);
    return 1;
  }
  printf("decmpfstest: all ok\n");
  return 0;
}
