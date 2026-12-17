#pragma once
#include <string>
#include <string_view>
namespace nve::compat {
std::string process(int mode, std::string_view original, std::string_view donor);
}
