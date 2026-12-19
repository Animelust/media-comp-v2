#include "mdcv_metadata.h"

#include <cassert>
#include <cstdint>

namespace {

void PutU32(uint8_t* bytes, size_t offset, uint32_t value) {
    bytes[offset] = static_cast<uint8_t>(value >> 24);
    bytes[offset + 1] = static_cast<uint8_t>(value >> 16);
    bytes[offset + 2] = static_cast<uint8_t>(value >> 8);
    bytes[offset + 3] = static_cast<uint8_t>(value);
}

}

int main() {
    uint8_t valid[24]{};
    for (size_t i = 0; i < 16; i += 2) {
        valid[i] = 0x20;
        valid[i + 1] = 0x00;
    }
    PutU32(valid, 16, 10'000'000); // 1000 nits
    PutU32(valid, 20, 500'000);   // 50 nits

    mediacompressor::MasteringDisplayLuminance luminance;
    assert(mediacompressor::ParseMdcv(valid, sizeof(valid), &luminance));
    assert(luminance.max_nits == 1000.0f);
    assert(luminance.min_nits == 50.0f);

    assert(!mediacompressor::ParseMdcv(nullptr, sizeof(valid)));
    assert(!mediacompressor::ParseMdcv(valid, sizeof(valid) - 1));

    uint8_t badCoordinate[24];
    for (size_t i = 0; i < sizeof(valid); ++i) badCoordinate[i] = valid[i];
    badCoordinate[0] = 0xC3;
    badCoordinate[1] = 0x51; // 50001, just beyond the legal normalized range.
    assert(!mediacompressor::ParseMdcv(badCoordinate, sizeof(badCoordinate)));

    uint8_t zeroMaximum[24];
    for (size_t i = 0; i < sizeof(valid); ++i) zeroMaximum[i] = valid[i];
    PutU32(zeroMaximum, 16, 0);
    assert(!mediacompressor::ParseMdcv(zeroMaximum, sizeof(zeroMaximum)));

    uint8_t reversedLuminance[24];
    for (size_t i = 0; i < sizeof(valid); ++i) reversedLuminance[i] = valid[i];
    PutU32(reversedLuminance, 16, 500'000);
    PutU32(reversedLuminance, 20, 10'000'000);
    assert(!mediacompressor::ParseMdcv(reversedLuminance, sizeof(reversedLuminance)));

    return 0;
}
