// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once
#include <cstddef>
#include <cstdint>

namespace idroid::callbridge {

inline constexpr uint32_t kMagic = 0x4C4C4349; // 'ICLL'
inline constexpr uint16_t kVersion = 1;
inline constexpr size_t kNumberBytes = 64;

// Fixed-size, length-delimited frames. No JSON, file paths or arbitrary guest pointers cross the link.
enum class Kind : uint16_t { kDial = 1, kAnswer = 2, kReject = 3, kHangup = 4,
                             kMute = 5, kSpeaker = 6, kState = 100 };
enum class State : uint16_t { kConnecting = 1, kDialing = 2, kRinging = 3, kActive = 4,
                              kHolding = 5, kDisconnected = 6, kFailed = 7 };
struct Frame {
  uint32_t magic;
  uint16_t version;
  uint16_t kind;
  uint64_t session;
  uint64_t sequence;
  uint8_t number[kNumberBytes];
  uint16_t state;
  uint16_t flags;
  uint32_t reserved;
};
static_assert(sizeof(Frame) == 96);

bool valid(const Frame& frame);
void clear(Frame* frame);

} // namespace idroid::callbridge
