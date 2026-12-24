// SPDX-License-Identifier: GPL-3.0-or-later
#include "callbridge.h"
#include <cstring>
namespace idroid::callbridge {
bool valid(const Frame& f) {
  if (f.magic != kMagic || f.version != kVersion || f.session == 0 || f.sequence == 0 || f.reserved != 0)
    return false;
  const auto kind = static_cast<Kind>(f.kind);
  if (kind != Kind::kDial && kind != Kind::kAnswer && kind != Kind::kReject &&
      kind != Kind::kHangup && kind != Kind::kMute && kind != Kind::kSpeaker && kind != Kind::kState)
    return false;
  if (kind == Kind::kState &&
      (f.state < static_cast<uint16_t>(State::kConnecting) || f.state > static_cast<uint16_t>(State::kFailed)))
    return false;
  return memchr(f.number, 0, sizeof f.number) != nullptr;
}
void clear(Frame* f) { if (f) std::memset(f, 0, sizeof *f); }
} // namespace idroid::callbridge
