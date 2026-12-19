#pragma once

#include <cstddef>
#include <cstdint>

namespace mediacompressor {

struct MasteringDisplayLuminance {
    float max_nits = 0.0f;
    float min_nits = 0.0f;
};

inline uint32_t ReadMdcvU32(const uint8_t* bytes, size_t offset) noexcept {
    return (static_cast<uint32_t>(bytes[offset]) << 24) |
           (static_cast<uint32_t>(bytes[offset + 1]) << 16) |
           (static_cast<uint32_t>(bytes[offset + 2]) << 8) |
           static_cast<uint32_t>(bytes[offset + 3]);
}

// Parses the 24-byte ISO-BMFF mdcv payload. Chromaticity coordinates are unsigned
// values scaled by 50000; mastering luminance values are scaled by 10000 cd/m².
inline bool ParseMdcv(
        const uint8_t* bytes,
        size_t size,
        MasteringDisplayLuminance* luminance = nullptr) noexcept {
    if (bytes == nullptr || size != 24) return false;

    for (size_t i = 0; i < 16; i += 2) {
        const uint16_t coordinate = static_cast<uint16_t>(
            (static_cast<uint16_t>(bytes[i]) << 8) | bytes[i + 1]);
        if (coordinate > 50000u) return false;
    }

    const uint32_t max_luminance = ReadMdcvU32(bytes, 16);
    const uint32_t min_luminance = ReadMdcvU32(bytes, 20);
    if (max_luminance == 0 || min_luminance > max_luminance) return false;

    if (luminance != nullptr) {
        luminance->max_nits = static_cast<float>(max_luminance) / 10000.0f;
        luminance->min_nits = static_cast<float>(min_luminance) / 10000.0f;
    }
    return true;
}

}  // namespace mediacompressor
