// SPDX-License-Identifier: GPL-3.0-or-later
// Objects moved into a private file before the forks (kernel/settled_heap.h).
#include "../../kernel/settled_heap.h"

#include <sys/wait.h>
#include <unistd.h>

#include <cstdio>
#include <cstring>
#include <string>
#include <vector>

using namespace idroid;

static int failures = 0;
#define CHECK(c) do { if (!(c)) { printf("FAIL %s:%d %s\n", __FILE__, __LINE__, #c); ++failures; } } while (0)

struct Item {
  std::string name;
  std::vector<std::string> words;
};

// The kilobytes of its own the process has in the mapping `p` is in, or -1.
static long own_kb(const void* p) {
  FILE* f = fopen("/proc/self/smaps", "r");
  if (!f) return -1;
  char line[512];
  bool in = false;
  long kb = -1;
  while (kb < 0 && fgets(line, sizeof line, f)) {
    unsigned long lo, hi;
    if (sscanf(line, "%lx-%lx ", &lo, &hi) == 2)
      in = reinterpret_cast<unsigned long>(p) >= lo && reinterpret_cast<unsigned long>(p) < hi;
    else if (in)
      sscanf(line, "Anonymous: %ld kB", &kb);
  }
  fclose(f);
  return kb;
}

static std::vector<Item> make(int n) {
  std::vector<Item> v;
  for (int i = 0; i < n; ++i)
    v.push_back({"an item whose name is not kept in the string, " + std::to_string(i),
                 {std::string(100, 'a' + i % 26), "short"}});
  return v;
}

static bool same(const std::vector<Item>& a, const std::vector<Item>& b) {
  if (a.size() != b.size()) return false;
  for (size_t i = 0; i < a.size(); ++i)
    if (a[i].name != b[i].name || a[i].words != b[i].words) return false;
  return true;
}

int main() {
  const std::vector<Item> want = make(1000);
  std::vector<Item> v = make(1000);
  settled::settle(v, 8 << 20);
  CHECK(same(v, want));
  CHECK(settled::holds(v.data()) && settled::holds(v[999].name.data()) && settled::holds(v[999].words[0].data()));
  CHECK(!settled::holds(want.data()));
  // Nothing in it is this process's own yet, so a fork has nothing to copy.
  CHECK(own_kb(v.data()) <= 0);
  std::string* later = new std::string(200, 'x');
  CHECK(!settled::holds(later) && !settled::holds(later->data()));
  delete later;

  const pid_t child = fork();
  if (child == 0) {
    // The child changes, grows and frees what is there.
    v[0].name[0] = 'A';
    v[1].name = std::string(5000, 'b');
    v[2].words.clear();
    v[2].words.shrink_to_fit();
    v.push_back({"one more", {}});
    const bool ok = v[0].name[0] == 'A' && v[1].name.size() == 5000 && v.size() == 1001 && v[999].name == want[999].name &&
                    !settled::holds(v.data());
    v.clear();
    v.shrink_to_fit();
    _exit(ok ? 0 : 1);
  }
  CHECK(child > 0);
  int status = 1;
  if (child > 0) CHECK(waitpid(child, &status, 0) == child && status == 0);
  CHECK(same(v, want));  // and the parent sees none of it

  // What the file has no room for stays in the heap (in a process of its own: once in each).
  const pid_t small = fork();
  if (small == 0) {
    std::vector<Item> big = make(1000);
    settled::settle(big, 64 << 10);
    _exit(same(big, want) && !settled::holds(big[999].name.data()) ? 0 : 1);
  }
  CHECK(small > 0);
  status = 1;
  if (small > 0) CHECK(waitpid(small, &status, 0) == small && status == 0);

  if (failures) return 1;
  puts("ok settled");
  return 0;
}
