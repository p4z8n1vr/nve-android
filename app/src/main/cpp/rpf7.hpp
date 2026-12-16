#pragma once
#include <span>
#include <cstdint>

namespace nve::rpf {
// Commands: header, decode TOC, encode header+TOC, pages, read size,
// store extended size, validate loose resource header.
// Per-entry fields: name offset, kind, offset, packed, a, b, stored.
void codec(int command, std::span<unsigned char> bytes, std::span<std::int64_t> fields,
           std::int64_t arg, std::int64_t extra);
}
