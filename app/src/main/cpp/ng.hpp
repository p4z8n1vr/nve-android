#pragma once
#include <cstdint>
#include <span>

namespace nve::ng {
using Byte = std::uint8_t;
using View = std::span<const Byte>;
using Buffer = std::span<Byte>;
inline constexpr std::size_t materialSize = 0x134844 - 0x110ca6;
struct Schedule {
    std::uint32_t words[68];
    explicit Schedule(View material, View name, std::uint32_t size);
};
void transform(View material, const Schedule& schedule, Buffer data);
void expand(View input, Buffer output);
}
