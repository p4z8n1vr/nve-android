#include "archive_io.hpp"
#include <algorithm>
#include <array>
#include <cerrno>
#include <cstring>
#include <memory>
#include <stdexcept>
#include <system_error>
#include <sys/stat.h>
#include <unistd.h>
#include <zlib.h>

namespace nve {
namespace {
static_assert(sizeof(off_t) >= 8);
using Size = std::int64_t;
using Buffer = std::array<unsigned char, 128 * 1024>;
constexpr Size limit = 0x7fffffLL * 512;

void require(bool ok, const char* message) {
    if (!ok) throw std::runtime_error(message);
}
struct stat info(int fd) {
    struct stat st{};
    if (fstat(fd, &st)) throw std::system_error(errno, std::generic_category(), "fstat");
    return st;
}
void transfer(int fd, Size offset, unsigned char* p, size_t count, bool writing) {
    while (count) {
        const auto n = writing ? pwrite(fd, p, count, offset) : pread(fd, p, count, offset);
        if (n < 0) {
            if (errno == EINTR) continue;
            throw std::system_error(errno, std::generic_category(), writing ? "pwrite" : "pread");
        }
        require(n > 0, writing ? "Short RPF write" : "Unexpected RPF EOF");
        p += n;
        offset += n;
        count -= n;
    }
}
struct Decoder {
    z_stream stream{};
    Decoder() { require(inflateInit2(&stream, -MAX_WBITS) == Z_OK, "Cannot initialize DEFLATE"); }
    ~Decoder() { inflateEnd(&stream); }
    Decoder(const Decoder&) = delete;
    Decoder& operator=(const Decoder&) = delete;
};
}

void process(Operation op, int src, Size from, int dst, Size to, Size stored, Size expanded) {
    const bool decompress = op == Operation::inflate || op == Operation::validate;
    require(from >= 0 && to >= 0 && stored >= 0 && stored <= limit && expanded >= 0 &&
            expanded <= limit && to <= limit - expanded, "Invalid RPF range");
    require(decompress || expanded == stored, "Mismatched RPF lengths");
    const auto input = info(src);
    require(from <= input.st_size && stored <= input.st_size - from, "RPF range outside input");
    if (op != Operation::validate) {
        const auto output = info(dst);
        require(input.st_dev != output.st_dev || input.st_ino != output.st_ino, "Aliased RPF files");
    }
    auto first = std::make_unique_for_overwrite<Buffer>();
    if (!decompress) {
        auto second = op == Operation::compare ? std::make_unique_for_overwrite<Buffer>() : nullptr;
        for (Size done = 0; done < stored;) {
            const auto count = static_cast<size_t>(std::min<Size>(stored - done, first->size()));
            transfer(src, from + done, first->data(), count, false);
            if (second) {
                transfer(dst, to + done, second->data(), count, false);
                require(std::memcmp(first->data(), second->data(), count) == 0, "RPF payload mismatch");
            } else {
                transfer(dst, to + done, first->data(), count, true);
            }
            done += count;
        }
        return;
    }
    auto second = std::make_unique_for_overwrite<Buffer>();
    Decoder decoder;
    auto& z = decoder.stream;
    Size loaded = 0, produced = 0;
    for (;;) {
        if (!z.avail_in && loaded < stored) {
            z.avail_in = static_cast<uInt>(std::min<Size>(stored - loaded, first->size()));
            z.next_in = first->data();
            transfer(src, from + loaded, z.next_in, z.avail_in, false);
            loaded += z.avail_in;
        }
        z.next_out = second->data();
        z.avail_out = second->size();
        const auto before = z.avail_in;
        const int status = ::inflate(&z, Z_NO_FLUSH);
        const Size n = second->size() - z.avail_out;
        require(status == Z_OK || status == Z_STREAM_END, "Invalid or truncated DEFLATE");
        require(n <= expanded - produced, "DEFLATE size overflow");
        if (op == Operation::inflate && n) transfer(dst, to + produced, second->data(), n, true);
        produced += n;
        if (status == Z_STREAM_END) {
            require(produced == expanded && loaded - z.avail_in == stored, "DEFLATE length mismatch");
            return;
        }
        require(n || before != z.avail_in, "Stalled DEFLATE stream");
    }
}
}
