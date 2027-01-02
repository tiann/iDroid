// SPDX-License-Identifier: GPL-3.0-or-later
// A place for C++ objects that are made once, before many forks, and then only read.
//
// A fork copies the page tables of the heap, and its child's end takes them down again: what
// launchd has loaded costs every process of the system that at each fork, for data most of
// them never look at. Linux copies nothing for a file's private pages nobody has written. So
// the objects are copied, close together, into a memory file mapped privately: a process that
// writes one gets its own page, as in the heap.
#pragma once
#include <cstddef>
#include <utility>

namespace idroid::settled {

// While one lives, what this thread allocates with new is in the file (in the heap where there
// is no file, or no more room in it). Freeing it does nothing.
class Fill {
 public:
  explicit Fill(size_t room);
  ~Fill();  // the file's pages become private
  Fill(const Fill&) = delete;
  Fill& operator=(const Fill&) = delete;

 private:
  int fd_ = -1;
};

bool holds(const void* p);
void give_heap_back();

// Replaces `v` by a copy of itself in such a file, and gives the heap's free pages back.
// Once in a process: `v` keeps the place.
template <typename T>
void settle(T& v, size_t room) {
  {
    T old = std::move(v);
    {
      Fill fill(room);
      v = T(static_cast<const T&>(old));
    }
  }
  give_heap_back();
}

}  // namespace idroid::settled
