// SPDX-License-Identifier: GPL-3.0-or-later
// What a fork leaves of the parent's threads is unmapped in the child (kernel/made_threads.h).
#include "../../kernel/made_threads.h"

#include <sys/wait.h>

#include <cstdio>
#include <cstdlib>
#include <cstring>

using namespace idroid;

static int failures = 0;
#define CHECK(c) do { if (!(c)) { printf("FAIL %s:%d %s\n", __FILE__, __LINE__, #c); ++failures; } } while (0)

static constexpr size_t kBlock = 256 << 10;
static constexpr int kThreads = 5;
static std::atomic<int> g_up{0}, g_stop{0};

static int mappings() {
  FILE* f = fopen("/proc/self/maps", "r");
  if (!f) return -1;
  int n = 0;
  for (int c; (c = fgetc(f)) != EOF;) n += c == '\n';
  fclose(f);
  return n;
}

static void* stay(void*) {
  made_threads::enter();
  // Its ThreadHost, which thread_prepare maps and makes its signal stack.
  void* block = mmap(nullptr, kBlock, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
  memset(block, 1, 4096);
  made_threads::set_block(reinterpret_cast<uint64_t>(block));
  stack_t mine{};
  mine.ss_sp = block;
  mine.ss_size = kBlock;
  sigaltstack(&mine, nullptr);
  ++g_up;
  while (!g_stop.load()) usleep(1000);
  made_threads::set_block(0);
  return nullptr;
}

static void* pass(void* p) {
  made_threads::enter();
  return p;
}

// In a child of a fork with kThreads others running: 0 if all is as it should be.
static int child(bool one_was_ending) {
  if (one_was_ending) return made_threads::free_parents(kBlock) == 0 ? 0 : 10;
  const int before = mappings();
  if (made_threads::free_parents(kBlock) != kThreads) return 11;
  const int after = mappings();
  // Of each: the stack and its guard, the signal stack and its guard, the shadow call stack, the block.
  if (before - after < 5 * kThreads) {
    printf("%d mappings, then %d\n", before, after);
    return 12;
  }
  if (made_threads::free_parents(kBlock) != 0) return 13;
  // bionic's list of threads is whole: new ones start, are found and end.
  for (int i = 0; i < 20; ++i) {
    pthread_t t;
    void* got = nullptr;
    int x = i;
    if (pthread_create(&t, nullptr, pass, &x) || pthread_join(t, &got) || got != &x) return 14;
  }
  void* p = malloc(100000);
  memset(p, 1, 100000);
  free(p);
  return 0;
}

static void in_child(bool one_was_ending) {
  fflush(stdout);
  made_threads::before_fork();
  const pid_t pid = fork();
  if (pid == 0) {
    alarm(20);
    const int r = child(one_was_ending);
    fflush(stdout);
    _exit(r);
  }
  CHECK(pid > 0);
  if (pid < 0) return;
  int status = -1;
  CHECK(waitpid(pid, &status, 0) == pid);
  if (status) printf("child: status %#x\n", status);
  CHECK(status == 0);
}

static void* fork_from_thread(void*) {
  made_threads::enter();
  // The child of a thread that is not the first keeps its own stack.
  in_child(false);
  return nullptr;
}

int main() {
#if defined(__BIONIC__) && defined(__aarch64__)
  pthread_t t[kThreads];
  for (auto& one : t) CHECK(!pthread_create(&one, nullptr, stay, nullptr));
  while (g_up.load() < kThreads) usleep(1000);
  CHECK(made_threads::free_parents(kBlock) == 0);  // they are this process's own
  in_child(false);
  pthread_t forker;
  CHECK(!pthread_create(&forker, nullptr, fork_from_thread, nullptr));
  pthread_join(forker, nullptr);
  // One on its way out may hold the lock of bionic's list: then all is left as it is.
  made_threads::g_threads[1].leaving.store(static_cast<int32_t>(getpid()));  // (a thread that is not gone)
  in_child(true);
  made_threads::g_threads[1].leaving.store(0);
  made_threads::g_creating.store(1);
  in_child(true);
  made_threads::g_creating.store(0);
  g_stop.store(1);
  for (auto one : t) pthread_join(one, nullptr);
  // And the ended ones' records are free again.
  made_threads::before_fork();
  int taken = 0;
  for (const auto& r : made_threads::g_threads) taken += r.owner.load() != 0;
  CHECK(taken == 0);
#endif
  if (failures) return 1;
  puts("ok made threads");
  return 0;
}
