#include "ng.hpp"
#include <algorithm>
#include <array>
#include <stdexcept>
#include <zlib.h>

namespace nve::ng {
namespace {
using U = std::uint32_t;
constexpr U base = 0x110ca6;
constexpr U keys = 0x12ca04;
// Offsets only. Actual bytes come from the existing verified local library.
constexpr U wiring[][9] = {
    {4, 0x118a04, 0, 0x124e04, 1, 0x12b604, 2, 0x119a04, 3},
    {5, 0x122a04, 4, 0x129604, 5, 0x126a04, 6, 0x127204, 7},
    {6, 0x12c604, 8, 0x11f604, 9, 0x128a04, 10, 0x122e04, 11},
    {7, 0x129204, 12, 0x128604, 13, 0x127604, 14, 0x11aa04, 15},
    {8, 0x129a04, 16, 0x125a04, 17, 0x11ae04, 18, 0x12c204, 19},
    {9, 0x122604, 20, 0x120604, 21, 0x11da04, 22, 0x11b604, 23},
    {10, 0x120e04, 24, 0x12a204, 25, 0x120204, 26, 0x125e04, 27},
    {11, 0x11fe04, 28, 0x128e04, 29, 0x12aa04, 30, 0x123a04, 31},
    {15, 0x11ce04, 35, 0x11ba04, 38, 0x123204, 41, 0x118204, 44},
    {12, 0x11c204, 32, 0x11e604, 39, 0x11d204, 42, 0x11fa04, 45},
    {13, 0x118604, 33, 0x121204, 36, 0x11a204, 43, 0x11e204, 46},
    {14, 0x11a604, 34, 0x11ca04, 37, 0x125604, 40, 0x117e04, 47},
    {16, 0x129e04, 52, 0x11a204, 59, 0x11a604, 62, 0x118604, 49},
    {19, 0x121a04, 55, 0x11a604, 58, 0x11c604, 61, 0x125604, 48},
    {17, 0x11c604, 53, 0x118204, 56, 0x11e604, 63, 0x11ba04, 50},
    {18, 0x11ea04, 54, 0x11c604, 57, 0x125604, 60, 0x11a204, 51},
    {23, 0x11a204, 67, 0x11ba04, 74, 0x11c604, 77, 0x125604, 68},
    {20, 0x11c204, 64, 0x11ce04, 75, 0x11a604, 78, 0x11ca04, 69},
    {21, 0x118604, 65, 0x121204, 72, 0x11e604, 79, 0x11d204, 70},
    {22, 0x11e204, 66, 0x11ca04, 73, 0x125604, 76, 0x11ce04, 71},
    {24, 0x129e04, 84, 0x11a204, 91, 0x11ba04, 94, 0x11ca04, 81},
    {27, 0x117e04, 87, 0x11ba04, 90, 0x11c604, 93, 0x125604, 80},
    {25, 0x118604, 85, 0x118204, 88, 0x11a204, 95, 0x11d204, 82},
    {26, 0x11ba04, 86, 0x11ca04, 89, 0x125604, 92, 0x121a04, 83},
    {28, 0x121204, 96, 0x11a204, 107, 0x11ea04, 110, 0x123204, 101},
    {31, 0x11e604, 99, 0x11ba04, 106, 0x123204, 109, 0x125604, 100},
    {29, 0x11c604, 97, 0x129e04, 104, 0x121a04, 111, 0x11ea04, 102},
    {30, 0x11ba04, 98, 0x11fa04, 105, 0x118204, 108, 0x121a04, 103},
    {32, 0x125604, 112, 0x117e04, 123, 0x11e204, 126, 0x118604, 117},
    {35, 0x11a204, 115, 0x11e204, 122, 0x11fa04, 125, 0x118204, 116},
    {33, 0x11ca04, 113, 0x118204, 120, 0x117e04, 127, 0x11d204, 118},
    {34, 0x11e204, 114, 0x118604, 121, 0x118204, 124, 0x11e604, 119},
    {36, 0x11c204, 128, 0x117e04, 139, 0x11e204, 142, 0x118604, 133},
    {39, 0x117e04, 131, 0x11ba04, 138, 0x118604, 141, 0x125604, 132},
    {37, 0x118604, 129, 0x129e04, 136, 0x117e04, 143, 0x11d204, 134},
    {38, 0x11ea04, 130, 0x118604, 137, 0x121204, 140, 0x11e604, 135},
    {40, 0x118204, 144, 0x11a204, 155, 0x11e204, 158, 0x11fa04, 149},
    {43, 0x11ce04, 147, 0x11e204, 154, 0x11ca04, 157, 0x11c204, 148},
    {41, 0x11ca04, 145, 0x129e04, 152, 0x11e604, 159, 0x11ba04, 150},
    {42, 0x11d204, 146, 0x11ca04, 153, 0x118204, 156, 0x11e604, 151},
    {44, 0x121204, 160, 0x117e04, 171, 0x11e204, 174, 0x118604, 165},
    {47, 0x11a204, 163, 0x11e204, 170, 0x11c604, 173, 0x125604, 164},
    {45, 0x118604, 161, 0x129e04, 168, 0x117e04, 175, 0x11ea04, 166},
    {46, 0x11ea04, 162, 0x11ca04, 169, 0x121204, 172, 0x117e04, 167},
    {48, 0x129e04, 176, 0x121a04, 187, 0x11ba04, 190, 0x123204, 181},
    {51, 0x11ce04, 179, 0x11d204, 186, 0x118604, 189, 0x121204, 180},
    {49, 0x11c604, 177, 0x11c204, 184, 0x121a04, 191, 0x11ba04, 182},
    {50, 0x11e204, 178, 0x123204, 185, 0x11c204, 188, 0x117e04, 183},
    {52, 0x125604, 192, 0x117e04, 203, 0x11a604, 206, 0x11c604, 197},
    {55, 0x11e604, 195, 0x11ba04, 202, 0x11fa04, 205, 0x129e04, 196},
    {53, 0x123204, 193, 0x121204, 200, 0x11ce04, 207, 0x11d204, 198},
    {54, 0x11e204, 194, 0x11ca04, 201, 0x129e04, 204, 0x11ce04, 199},
    {56, 0x118204, 208, 0x121a04, 219, 0x11ba04, 222, 0x11fa04, 213},
    {59, 0x11a204, 211, 0x11d204, 218, 0x11ca04, 221, 0x121204, 212},
    {58, 0x11a604, 210, 0x123204, 217, 0x118204, 220, 0x11ce04, 215},
    {57, 0x123204, 209, 0x125604, 216, 0x11a204, 223, 0x11ea04, 214},
    {60, 0x125604, 224, 0x117e04, 239, 0x11d204, 234, 0x11fa04, 229},
    {63, 0x11a204, 227, 0x11e204, 238, 0x11fa04, 233, 0x121204, 228},
    {61, 0x11c604, 225, 0x129e04, 236, 0x117e04, 235, 0x11ba04, 230},
    {62, 0x11e204, 226, 0x11ca04, 237, 0x125604, 232, 0x11a204, 231},
    {64, 0x12ba04, 240, 0x119e04, 251, 0x124a04, 254, 0x126604, 245},
    {67, 0x123e04, 243, 0x119604, 250, 0x124204, 253, 0x126e04, 244},
    {65, 0x127e04, 241, 0x126204, 248, 0x121e04, 255, 0x12b204, 246},
    {66, 0x118e04, 242, 0x11ee04, 249, 0x11be04, 252, 0x119204, 247},
    {68, 0x121604, 256, 0x124604, 257, 0x127a04, 258, 0x120a04, 259},
    {69, 0x128204, 264, 0x125204, 265, 0x12be04, 266, 0x12ae04, 267},
    {70, 0x11f204, 268, 0x11d604, 269, 0x12a604, 270, 0x11b204, 271},
    {71, 0x122204, 260, 0x11de04, 261, 0x117a04, 262, 0x123604, 263},
};
static_assert(std::size(wiring)==68);
static_assert([] {
    for (U i=0; i<68; ++i) {
        const auto& row=wiring[i];
        if (keys+320*100+4*row[0]+4 > base+materialSize) return false;
        for (U j=1; j<9; j+=2)
            if (row[j]<base || row[j]+1024>base+materialSize || row[j+1]>=16+4*i)
                return false;
    }
    return true;
}());
U word(View m, U addr) {
    auto p=m.data()+(addr-base);
    return U(p[0]) | U(p[1])<<8 | U(p[2])<<16 | U(p[3])<<24;
}
}

Schedule::Schedule(View m, View name, U size) {
    if (m.size()!=materialSize || name.empty()) throw std::runtime_error("Invalid NG input");
    U hash=0;
    for (Byte c : name) {
        if (!c || c=='/' || c==92) throw std::runtime_error("Invalid NG basename");
        const U t=1025u*(m[c]+hash);
        hash=(t>>6)^t;
    }
    const U t=9u*hash;
    const U index=(32769u*((t>>11)^t)+size)%101u;
    for (U i=0;i<68;++i) words[i]=word(m,keys+320*index+4*wiring[i][0]);
}

void transform(View m, const Schedule& schedule, Buffer data) {
    if (m.size()!=materialSize) throw std::runtime_error("Invalid NG material length");
    std::array<Byte,288> state{};
    while(data.size()>=16) {
        std::copy_n(data.begin(),16,state.begin());
        for (U i=0;i<68;++i) {
            const auto& row=wiring[i];
            U x=schedule.words[i];
            for (U j=1;j<9;j+=2) x^=word(m,row[j]+4*state[row[j+1]]);
            for (U j=0;j<4;++j) state[16+4*i+j]=static_cast<Byte>(x>>(8*j));
        }
        std::copy_n(state.end()-16,16,data.begin());
        data=data.subspan(16);
    }
}

void expand(View input, Buffer output) {
    constexpr auto cap=4u<<20;
    if (input.empty() || output.empty() || input.size()>cap || output.size()>cap)
        throw std::runtime_error("Invalid compatibility binary size");
    z_stream z{};
    if (inflateInit2(&z,-MAX_WBITS)!=Z_OK) throw std::runtime_error("DEFLATE initialization failed");
    z.next_in=const_cast<Byte*>(input.data());
    z.avail_in=static_cast<uInt>(input.size());
    z.next_out=output.data();
    z.avail_out=static_cast<uInt>(output.size());
    const int status=inflate(&z,Z_FINISH);
    const bool valid=status==Z_STREAM_END && !z.avail_in && !z.avail_out;
    inflateEnd(&z);
    if (!valid) throw std::runtime_error("Invalid compatibility DEFLATE payload or length");
}
}
