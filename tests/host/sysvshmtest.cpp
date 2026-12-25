// SPDX-License-Identifier: GPL-3.0-or-later

// Host test of System V shared memory (kernel/sysv_shm.cpp): creation, permissions,
// Perl reproducer (IPC_PRIVATE + IPC_RMID), shmat/shmdt with read-write and SHM_RDONLY,
// SHM_RND alignment, cross-process visibility across fork(), inherit()/release() tracking,
// deferred removal on IPC_RMID while attached, IPC_STAT/IPC_SET, EFAULT, and seq rotation.
//   scripts/test-host.sh
#include <sys/mman.h>
#include <sys/wait.h>
#include <unistd.h>

#include <cstdarg>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>

#include "../../kernel/darwin.h"
#include "../../kernel/path.h"
#include "../../kernel/proc.h"
#include "../../kernel/shm.h"
#include "../../kernel/sysv_shm.h"
#include "../../kernel/vm.h"

namespace idroid {
static proc::Cred g_cred{1000, 1000, 1000, 1000, 1000, 1000};
static int32_t g_pid = 100;
static bool g_proc_ending = false;
static bool g_fail_copy_in = false;
static bool g_fail_copy_out = false;
static char g_shm_dir[256];

static constexpr size_t kArenaPages = 64;
static constexpr size_t kArenaBytes = kArenaPages * vm::kPage;
static uint64_t g_arena_base = 0;
static bool g_page_used[kArenaPages];

namespace proc {
Cred& cred() { return g_cred; }
int32_t self_pid() { return g_pid; }
bool ending() { return g_proc_ending; }
}  // namespace proc

namespace path {
const char* shm_dir() { return g_shm_dir; }
}  // namespace path

namespace vm {
uint64_t allocate(uint64_t len, uint64_t, uint64_t, bool) {
  if (!len || (len & (kPage - 1))) return 0;
  size_t need = len / kPage;
  for (size_t i = 0; i + need <= kArenaPages; ++i) {
    bool free = true;
    for (size_t j = 0; j < need; ++j) {
      if (g_page_used[i + j]) {
        free = false;
        break;
      }
    }
    if (!free) continue;
    for (size_t j = 0; j < need; ++j) g_page_used[i + j] = true;
    return g_arena_base + i * kPage;
  }
  return 0;
}
bool claim_if_free(uint64_t addr, uint64_t len) {
  if (!g_arena_base || addr < g_arena_base || len > kArenaBytes || addr - g_arena_base > kArenaBytes - len ||
      !len || (addr & (kPage - 1)) || (len & (kPage - 1)))
    return false;
  size_t first = (addr - g_arena_base) / kPage;
  size_t need = len / kPage;
  for (size_t j = 0; j < need; ++j)
    if (g_page_used[first + j]) return false;
  for (size_t j = 0; j < need; ++j) g_page_used[first + j] = true;
  return true;
}
void release(uint64_t addr, uint64_t len) {
  if (!g_arena_base || addr < g_arena_base || len > kArenaBytes || addr - g_arena_base > kArenaBytes - len ||
      !len || (addr & (kPage - 1)) || (len & (kPage - 1)))
    return;
  mmap(reinterpret_cast<void*>(addr), len, PROT_NONE, MAP_PRIVATE | MAP_ANONYMOUS | MAP_FIXED, -1, 0);
  size_t first = (addr - g_arena_base) / kPage;
  size_t need = len / kPage;
  for (size_t j = 0; j < need; ++j) g_page_used[first + j] = false;
}
}  // namespace vm

namespace trap {
bool copy_in(void* dst, uint64_t src, size_t n) {
  if (g_fail_copy_in || !src) return false;
  memcpy(dst, reinterpret_cast<const void*>(src), n);
  return true;
}
bool copy_out(uint64_t dst, const void* src, size_t n) {
  if (g_fail_copy_out || !dst) return false;
  memcpy(reinterpret_cast<void*>(dst), src, n);
  return true;
}
}  // namespace trap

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
  _exit(2);
}
}  // namespace idroid

using namespace idroid;
namespace d = darwin;
namespace sv = sysv_shm;

#pragma pack(push, 4)
struct ShmInfo {
  uint32_t uid, gid, creator, group;
  uint16_t mode, seq;
  int32_t key;
  uint64_t segsz;
  int32_t lpid, cpid;
  uint16_t nattch, pad;
  int64_t atime, dtime, ctime;
  uint64_t internal;
};
#pragma pack(pop)
static_assert(sizeof(ShmInfo) == 76);

static int failures = 0;
static void check(bool ok, const char* what) {
  if (!ok) {
    fprintf(stderr, "FAIL: %s\n", what);
    ++failures;
  } else {
    printf("ok %s\n", what);
  }
}

static void check_private_and_rmid() {
  // Exact sequence from issue #4999 Perl reproducer: shmget(0, 4096, 01600) + shmctl(id, 0, 0).
  auto r = sv::get(0, 4096, 01600);
  check(!r.err && static_cast<int>(r.v0) >= 0, "shmget(IPC_PRIVATE, 4096, 01600)");
  int id = static_cast<int>(r.v0);

  ShmInfo st{};
  auto sr = sv::control(id, 2 /*IPC_STAT*/, reinterpret_cast<uint64_t>(&st));
  check(!sr.err && st.segsz == 4096 && st.key == 0 && st.cpid == g_pid && st.nattch == 0 &&
            st.mode == 0600 && st.uid == g_cred.euid,
        "IPC_STAT reports created private segment");

  auto rm = sv::control(id, 0 /*IPC_RMID*/, 0);
  check(!rm.err, "shmctl(id, IPC_RMID, 0)");
  check(sv::control(id, 2, reinterpret_cast<uint64_t>(&st)).err == d::EINVAL_,
        "removed unattached segment fails IPC_STAT with EINVAL");

  auto r2 = sv::get(0, 4096, 01600);
  check(!r2.err && static_cast<int>(r2.v0) != id, "reused slot rotates identifier sequence");
  sv::control(static_cast<int>(r2.v0), 0, 0);
}

static void check_keyed_perms_and_errors() {
  check(sv::get(0x4242, 4096, 0600).err == d::ENOENT_, "missing key without IPC_CREAT is ENOENT");
  check(sv::get(0, 0, 01600).err == d::EINVAL_, "zero size on create is EINVAL");
  check(sv::get(0, 512ull << 20, 01600).err == d::EINVAL_, "oversized create is EINVAL");

  auto r = sv::get(0x4242, 5000, 01600);
  check(!r.err, "create keyed 5000-byte segment");
  int id = static_cast<int>(r.v0);

  check(sv::get(0x4242, 5000, 03600 /*IPC_CREAT|IPC_EXCL|0600*/).err == d::EEXIST_,
        "IPC_CREAT|IPC_EXCL on existing key is EEXIST");
  check(sv::get(0x4242, 0, 0600).v0 == static_cast<uint64_t>(id),
        "shmget existing key with size 0 returns same id");
  check(sv::get(0x4242, 5001, 0600).err == d::EINVAL_,
        "shmget existing key with larger size is EINVAL");

  g_cred = {2000, 2000, 2000, 2000, 2000, 2000};
  check(sv::get(0x4242, 4096, 0600).err == d::EACCES_, "other user denied shmget on 0600 segment");
  check(sv::attach(id, 0, 0).err == d::EACCES_, "other user denied shmat on 0600 segment");
  check(sv::control(id, 2, reinterpret_cast<uint64_t>(&id)).err == d::EACCES_,
        "other user denied IPC_STAT on 0600 segment");
  check(sv::control(id, 0, 0).err == d::EPERM_, "other user denied IPC_RMID");

  g_cred = {1000, 1000, 1000, 1000, 1000, 1000};
  g_fail_copy_out = true;
  ShmInfo st{};
  check(sv::control(id, 2, reinterpret_cast<uint64_t>(&st)).err == d::EFAULT_,
        "IPC_STAT copy_out failure is EFAULT");
  g_fail_copy_out = false;

  check(!sv::control(id, 2, reinterpret_cast<uint64_t>(&st)).err, "IPC_STAT succeeds for owner");
  st.mode = 0644;
  g_fail_copy_in = true;
  check(sv::control(id, 1 /*IPC_SET*/, reinterpret_cast<uint64_t>(&st)).err == d::EFAULT_,
        "IPC_SET copy_in failure is EFAULT");
  g_fail_copy_in = false;
  check(!sv::control(id, 1, reinterpret_cast<uint64_t>(&st)).err, "IPC_SET updates mode");

  g_cred = {2000, 2000, 2000, 2000, 2000, 2000};
  auto ro = sv::attach(id, 0, 010000 /*SHM_RDONLY*/);
  check(!ro.err && ro.v0 != 0, "other user can attach 0644 segment SHM_RDONLY");
  check(sv::attach(id, 0, 0).err == d::EACCES_, "other user cannot attach 0644 segment read-write");
  check(!sv::detach(ro.v0).err, "detach SHM_RDONLY mapping");

  g_cred = {1000, 1000, 1000, 1000, 1000, 1000};
  check(sv::control(id, 99, 0).err == d::EINVAL_, "unknown shmctl command is EINVAL");
  check(!sv::control(id, 0, 0).err, "remove keyed segment");
}

static void check_attach_fork_and_deferred_rmid() {
  auto r = sv::get(0, 4096, 01600);
  check(!r.err, "create segment for attach/fork");
  int id = static_cast<int>(r.v0);

  check(sv::attach(id, g_arena_base + 123, 0).err == d::EINVAL_,
        "unaligned shmaddr without SHM_RND is EINVAL");
  auto arnd = sv::attach(id, g_arena_base + 123, 020000 /*SHM_RND*/);
  check(!arnd.err && arnd.v0 == g_arena_base, "shmaddr with SHM_RND rounds down to SHMLBA");
  check(sv::attach(id, g_arena_base, 0).err == d::EINVAL_, "attaching onto occupied address is EINVAL");
  check(sv::detach(g_arena_base + 4096).err == d::EINVAL_, "shmdt on interior offset is EINVAL");

  auto* words = reinterpret_cast<volatile uint32_t*>(arnd.v0);
  words[0] = 0x11223344u;

  const int32_t child_guest_pid = 200;
  check(sv::inherit(g_pid, child_guest_pid), "inherit parent attachment for forked child");
  ShmInfo st{};
  check(!sv::control(id, 2, reinterpret_cast<uint64_t>(&st)).err && st.nattch == 2,
        "IPC_STAT shows nattch == 2 after fork inherit");

  // Remove while both parent and child hold attachments.
  check(!sv::control(id, 0, 0).err, "IPC_RMID succeeds while attached");
  check(sv::attach(id, 0, 0).err == d::EINVAL_, "new shmat after IPC_RMID fails with EINVAL");

  pid_t child = fork();
  check(child >= 0, "fork child");
  if (child == 0) {
    g_pid = child_guest_pid;
    if (words[0] != 0x11223344u) _exit(10);
    words[1] = 0x55667788u;
    if (sv::detach(arnd.v0).err) _exit(11);
    _exit(0);
  }
  int status = 0;
  check(waitpid(child, &status, 0) == child && WIFEXITED(status) && WEXITSTATUS(status) == 0,
        "child sees parent write, writes back, and detaches removed segment");
  check(words[1] == 0x55667788u, "parent observes child write in removed shared segment");

  // Detach parent and verify a follow-up shmdt fails with EINVAL.
  check(!sv::detach(arnd.v0).err, "parent detaches removed segment");
  check(sv::detach(arnd.v0).err == d::EINVAL_, "double shmdt is EINVAL");

  // Verify release(pid) cleans up leaked attachments on process exit/exec.
  auto r2 = sv::get(0, 4096, 01600);
  int id2 = static_cast<int>(r2.v0);
  auto a2 = sv::attach(id2, 0, 0);
  check(!a2.err && a2.v0 != 0, "attach second segment");
  sv::release(g_pid);
  check(!sv::control(id2, 2, reinterpret_cast<uint64_t>(&st)).err && st.nattch == 0 && st.dtime != 0,
        "release(pid) drops attachment count and updates dtime");
  check(!sv::control(id2, 0, 0).err, "remove second segment");
}

int main() {
  const char* base = getenv("TMPDIR");
  if (!base || !base[0]) base = access("/tmp", W_OK | X_OK) == 0 ? "/tmp" : "/data/local/tmp";
  snprintf(g_shm_dir, sizeof g_shm_dir, "%s/idroid-sysvshmtest-XXXXXX", base);
  if (!mkdtemp(g_shm_dir)) return 1;
  void* arena = MAP_FAILED;
  for (uint64_t hint = vm::kAllocHint; hint + kArenaBytes <= vm::guest_hi(); hint += 0x1000000ull) {
    void* p = mmap(reinterpret_cast<void*>(hint), kArenaBytes, PROT_NONE,
                   MAP_PRIVATE | MAP_ANONYMOUS | MAP_FIXED_NOREPLACE, -1, 0);
    if (p != MAP_FAILED) {
      arena = p;
      break;
    }
  }
  if (arena == MAP_FAILED) return 1;
  g_arena_base = reinterpret_cast<uint64_t>(arena);

  shm::init();
  sv::init();

  check_private_and_rmid();
  check_keyed_perms_and_errors();
  check_attach_fork_and_deferred_rmid();

  munmap(arena, kArenaBytes);
  check(rmdir(g_shm_dir) == 0, "all backing files removed on IPC_RMID");
  if (failures) {
    fprintf(stderr, "sysvshmtest: %d failure(s)\n", failures);
    return 1;
  }
  puts("sysvshmtest: ok");
  return 0;
}
