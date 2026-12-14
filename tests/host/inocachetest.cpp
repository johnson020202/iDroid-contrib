// SPDX-License-Identifier: GPL-3.0-or-later

// Host test of the shared shm fsgetpath/openbyid inode cache (kernel/bsd_fs.cpp):
// cross-process fork visibility, >256-byte container paths, fsid isolation,
// object/listed slot separation, and AppGroup/Application fallback walk priority.
//   scripts/test-host.sh
#include <dirent.h>
#include <fcntl.h>
#include <sys/stat.h>
#include <sys/wait.h>
#include <unistd.h>

#include <cerrno>
#include <cstdarg>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <string>

#include "../../kernel/path.h"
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
}  // namespace idroid

using namespace idroid;

static int failures;

static void check(bool ok, const char* what) {
  if (!ok) {
    fprintf(stderr, "FAIL %s\n", what);
    ++failures;
  } else {
    printf("ok %s\n", what);
  }
}

static bool mkdir_p(const std::string& p) {
  for (size_t i = 1; i <= p.size(); ++i) {
    if (i == p.size() || p[i] == '/') {
      std::string sub = p.substr(0, i);
      if (!sub.empty() && mkdir(sub.c_str(), 0755) != 0 && errno != EEXIST) return false;
    }
  }
  return true;
}

static void rm_rf(const std::string& p) {
  struct stat st;
  if (lstat(p.c_str(), &st) != 0) return;
  if (S_ISDIR(st.st_mode)) {
    if (DIR* d = opendir(p.c_str())) {
      while (dirent* de = readdir(d)) {
        if (!strcmp(de->d_name, ".") || !strcmp(de->d_name, "..")) continue;
        rm_rf(p + "/" + de->d_name);
      }
      closedir(d);
    }
    rmdir(p.c_str());
  } else {
    unlink(p.c_str());
  }
}

int main() {
  constexpr int32_t kVarFsid = 0x1000002;
  constexpr int32_t kDevFsid = 0x2000002;
  char out[path::kMax];

  // 1. Safe no-op before trap::init_ino_cache().
  trap::record_inode_path(kVarFsid, 100, "/private/var/mobile/before-init");
  check(!trap::lookup_inode_path(kVarFsid, 100, out, sizeof out),
        "lookup before init_ino_cache returns false");

  shm::init();
  trap::init_ino_cache();

  // 2. Cross-process visibility across fork().
  const char* child_obj = "/private/var/mobile/Containers/Shared/AppGroup/UUID-1/Downloads/book.epub";
  const char* child_listed = "/private/var/mobile/Containers/Data/Application/UUID-2/Documents/listed.txt";
  const char* child_renamed = "/private/var/mobile/Containers/Shared/AppGroup/UUID-1/Downloads/book-renamed.epub";
  constexpr uint64_t kChildObjIno = 123456;
  constexpr uint64_t kChildListedIno = 234567;

  pid_t pid = fork();
  if (pid < 0) {
    perror("fork");
    return 2;
  }
  if (pid == 0) {
    trap::record_inode_path(kVarFsid, kChildObjIno, child_obj);
    trap::note_inode_path(kVarFsid, kChildListedIno, child_listed);
    _exit(0);
  }
  int status = 0;
  waitpid(pid, &status, 0);
  check(WIFEXITED(status) && WEXITSTATUS(status) == 0, "child process exited cleanly");
  check(trap::lookup_inode_path(kVarFsid, kChildObjIno, out, sizeof out) && strcmp(out, child_obj) == 0,
        "parent resolves object path recorded by child");
  check(trap::lookup_inode_path(kVarFsid, kChildListedIno, out, sizeof out) && strcmp(out, child_listed) == 0,
        "parent resolves listed path recorded by child");

  // Cross-process update (rename refresh).
  pid = fork();
  if (pid < 0) {
    perror("fork");
    return 2;
  }
  if (pid == 0) {
    trap::record_inode_path(kVarFsid, kChildObjIno, child_renamed);
    _exit(0);
  }
  waitpid(pid, &status, 0);
  check(trap::lookup_inode_path(kVarFsid, kChildObjIno, out, sizeof out) && strcmp(out, child_renamed) == 0,
        "parent sees updated path after child refresh");

  // 3. Paths longer than 256 bytes (up to 511 bytes) are cached; >=512 bytes safely ignored.
  std::string long_path = "/private/var/mobile/Containers/Shared/AppGroup/11111111-2222-3333-4444-555555555555/"
                          "File Provider Storage/Downloads/";
  long_path.append(220, 'a');
  long_path += ".epub";
  check(long_path.size() > 256 && long_path.size() < 512, "long_path length in (256, 512)");
  trap::record_inode_path(kVarFsid, 345678, long_path.c_str());
  check(trap::lookup_inode_path(kVarFsid, 345678, out, sizeof out) && long_path == out,
        "caches container paths longer than 256 bytes");

  std::string too_long = "/";
  too_long.append(520, 'b');
  trap::record_inode_path(kVarFsid, 345679, too_long.c_str());
  check(!trap::lookup_inode_path(kVarFsid, 345679, out, sizeof out),
        "ignores oversized paths without truncation");

  // 4. Full fsid isolation (distinct fsids sharing low 16 bits must never match each other).
  constexpr uint64_t kSharedIno = 456789;
  trap::record_inode_path(kVarFsid, kSharedIno, "/private/var/mobile/var-file");
  check(!trap::lookup_inode_path(kDevFsid, kSharedIno, out, sizeof out),
        "distinct fsid sharing low 16 bits does not false-match");
  trap::record_inode_path(kDevFsid, kSharedIno, "/dev/dev-file");
  check(trap::lookup_inode_path(kDevFsid, kSharedIno, out, sizeof out) && strcmp(out, "/dev/dev-file") == 0,
        "resolves second fsid accurately");

  // 5. Object entries survive directory listing floods, and rename updates listed hints too.
  constexpr uint64_t kKeepIno = 500001;
  trap::record_inode_path(kVarFsid, kKeepIno, "/private/var/mobile/keep-object");
  for (uint64_t i = 0; i < 4096; ++i) {
    trap::note_inode_path(kVarFsid, 600000 + i, "/private/var/mobile/listed-flood");
  }
  check(trap::lookup_inode_path(kVarFsid, kKeepIno, out, sizeof out) &&
            strcmp(out, "/private/var/mobile/keep-object") == 0,
        "directory listing flood does not evict object entry");

  constexpr uint64_t kRenameIno = 700001;
  constexpr uint64_t kCollideIno = kRenameIno + 2048;  // guaranteed same slot mod 2048
  trap::note_inode_path(kVarFsid, kRenameIno, "/private/tmp/old-name");
  trap::record_inode_path(kVarFsid, kRenameIno, "/private/tmp/new-name");
  trap::record_inode_path(kVarFsid, kCollideIno, "/private/tmp/evictor");
  check(trap::lookup_inode_path(kVarFsid, kRenameIno, out, sizeof out) &&
            strcmp(out, "/private/tmp/new-name") == 0,
        "renamed object updates listed slot so evicting object does not expose stale hint");

  // 6. Fallback walk prioritizes AppGroup and Data/Application ahead of /private/var/mobile/Library,
  //    and a miss does not evict existing object entries.
  const char* tmp = getenv("TMPDIR");
  if (!tmp || !*tmp) tmp = access("/data/local/tmp", W_OK) == 0 ? "/data/local/tmp" : "/tmp";
  char root[path::kMax];
  snprintf(root, sizeof root, "%s/inocachetest.XXXXXX", tmp);
  if (!mkdtemp(root)) {
    perror("mkdtemp");
    return 2;
  }
  std::string root_s(root);
  std::string lib_junk = root_s + "/private/var/mobile/Library/Caches/junk";
  std::string appgroup_dir = root_s + "/private/var/mobile/Containers/Shared/AppGroup/TEST-UUID/File Provider Storage/Downloads";
  std::string appdata_dir = root_s + "/private/var/mobile/Containers/Data/Application/APP-UUID/Documents";
  bool tree_ok = mkdir_p(lib_junk) && mkdir_p(appgroup_dir) && mkdir_p(appdata_dir);
  for (int i = 0; tree_ok && i < 8500; ++i) {
    char fn[64];
    snprintf(fn, sizeof fn, "/f%05d", i);
    int fd = open((lib_junk + fn).c_str(), O_CREAT | O_WRONLY | O_CLOEXEC, 0644);
    if (fd < 0) {
      tree_ok = false;
      break;
    }
    close(fd);
  }
  std::string epub_host = appgroup_dir + "/sample.epub";
  std::string doc_host = appdata_dir + "/note.txt";
  if (tree_ok) {
    int fd1 = open(epub_host.c_str(), O_CREAT | O_WRONLY | O_CLOEXEC, 0644);
    int fd2 = open(doc_host.c_str(), O_CREAT | O_WRONLY | O_CLOEXEC, 0644);
    tree_ok = fd1 >= 0 && fd2 >= 0;
    if (fd1 >= 0) close(fd1);
    if (fd2 >= 0) close(fd2);
  }
  check(tree_ok, "created temporary container tree");

  if (tree_ok) {
    path::set_root(root);
    struct stat st_epub{}, st_doc{};
    check(lstat(epub_host.c_str(), &st_epub) == 0 && lstat(doc_host.c_str(), &st_doc) == 0,
          "lstat container test files");

    const char* want_epub = "/private/var/mobile/Containers/Shared/AppGroup/TEST-UUID/File Provider Storage/Downloads/sample.epub";
    const char* want_doc = "/private/var/mobile/Containers/Data/Application/APP-UUID/Documents/note.txt";
    check(trap::find_inode_path(kVarFsid, static_cast<uint64_t>(st_epub.st_ino), out, sizeof out) &&
              strcmp(out, want_epub) == 0,
          "find_inode_path locates AppGroup file despite Library entry flood");
    check(trap::find_inode_path(kVarFsid, static_cast<uint64_t>(st_doc.st_ino), out, sizeof out) &&
              strcmp(out, want_doc) == 0,
          "find_inode_path locates Data/Application file despite Library entry flood");
    check(trap::lookup_inode_path(kVarFsid, static_cast<uint64_t>(st_epub.st_ino), out, sizeof out) &&
              strcmp(out, want_epub) == 0,
          "find_inode_path hit populates shared cache");

    // A miss must not evict cached object entries.
    constexpr uint64_t kPreserveIno = 800001;
    trap::record_inode_path(kVarFsid, kPreserveIno, "/private/var/mobile/preserve-across-miss");
    check(!trap::find_inode_path(kVarFsid, UINT64_MAX, out, sizeof out),
          "find_inode_path returns false on missing inode");
    check(trap::lookup_inode_path(kVarFsid, kPreserveIno, out, sizeof out) &&
              strcmp(out, "/private/var/mobile/preserve-across-miss") == 0,
          "failed fallback walk preserves existing cached object entries");
  }

  rm_rf(root_s);
  if (failures) {
    fprintf(stderr, "%d failure(s)\n", failures);
    return 1;
  }
  printf("inocachetest: ok\n");
  return 0;
}
