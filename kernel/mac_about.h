// SPDX-License-Identifier: GPL-3.0-or-later

// What a Mac's own pages about the computer show of the device it runs on.
#pragma once
#include <cstddef>
#include <cstring>
#include <string>
#include <string_view>

namespace idroid::mac_about {

// The programs that show the chip's name and do nothing else with it: System Settings' About,
// About This Mac and System Information. Every other one is told "Apple M1", as many compare
// that name to tell an Apple silicon Mac from an Intel one.
constexpr bool shows_chip(std::string_view program) {
  for (std::string_view end : {"/AboutExtension.appex/Contents/MacOS/AboutExtension",
                               "/About This Mac.app/Contents/MacOS/About This Mac",
                               "/System Information.app/Contents/MacOS/System Information"})
    if (program.starts_with("/System/") && program.ends_with(end)) return true;
  return false;
}

// The host's chip (--mac-chip) and its own name (--mac-name), empty where the app did not say.
inline char g_chip[64] = "";
inline char g_name[128] = "";

// Copies s, cut before a UTF-8 character that does not fit whole.
template <size_t N>
void keep(char (&to)[N], const char* s) {
  size_t n = strnlen(s, N);
  if (n == N)
    for (--n; n && (s[n] & 0xc0) == 0x80;) --n;
  memcpy(to, s, n);
  to[n] = 0;
}

// The device tree's product-name as a Mac's reads, "MacBook Air (M1, 2020)": About shows what
// is before the parenthesis large, and what is in it below.
inline std::string product_name() {
  std::string s = g_name;
  if (!s.empty() && g_chip[0]) s.append(" (").append(g_chip).append(")");
  return s;
}

}  // namespace idroid::mac_about
