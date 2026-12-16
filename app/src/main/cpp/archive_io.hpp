#pragma once
#include <cstdint>

namespace nve {
enum class Operation { copy, compare, inflate, validate };
// Borrow both descriptors. Absolute offsets leave the caller's cursor unchanged.
void process(Operation op, int src, std::int64_t from, int dst, std::int64_t to,
             std::int64_t stored, std::int64_t expanded);
}
