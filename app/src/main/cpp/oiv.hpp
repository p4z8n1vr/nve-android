#pragma once
#include <string>
#include <string_view>
#include <cstdint>
namespace nve::oiv {
using U = std::uint64_t;
std::string index(int fd);
std::string map(std::string_view tokens);
std::string extract(int fd, int output, U offset, U packed, U expanded, U crc, U method);
}
