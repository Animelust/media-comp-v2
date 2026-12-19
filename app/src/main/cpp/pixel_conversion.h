#pragma once

#include <cmath>
#include <cstdint>
#include <cstring>

namespace mediacompressor {

// Converts an IEEE-754 binary16 bit pattern to a 32-bit float without relying
// on compiler-specific half types or ARM-only intrinsics.
inline float HalfToFloat(uint16_t half) noexcept {
    const uint32_t sign = static_cast<uint32_t>(half & 0x8000u) << 16;
    uint32_t exponent = (half >> 10) & 0x1Fu;
    uint32_t mantissa = half & 0x03FFu;
    uint32_t bits = 0;

    if (exponent == 0) {
        if (mantissa == 0) {
            bits = sign;
        } else {
            int unbiasedExponent = -14;
            while ((mantissa & 0x0400u) == 0) {
                mantissa <<= 1;
                --unbiasedExponent;
            }
            mantissa &= 0x03FFu;
            bits = sign |
                (static_cast<uint32_t>(unbiasedExponent + 127) << 23) |
                (mantissa << 13);
        }
    } else if (exponent == 0x1Fu) {
        bits = sign | 0x7F800000u | (mantissa << 13);
    } else {
        bits = sign | ((exponent + 112u) << 23) | (mantissa << 13);
    }

    float value = 0.0f;
    std::memcpy(&value, &bits, sizeof(value));
    return value;
}

// Converts normalized F16 RGB/alpha samples to the 16-bit integer samples
// accepted by libavif's RGB->YUV path. Does not clamp: values outside [0,1],
// NaNs and infinities must be handled by the caller as an explicit error.
inline bool HalfToUnorm16(uint16_t half, uint16_t* output) noexcept {
    if (output == nullptr) return false;
    const float value = HalfToFloat(half);
    if (!std::isfinite(value) || value < 0.0f || value > 1.0f) return false;
    *output = static_cast<uint16_t>(std::lround(value * 65535.0f));
    return true;
}

}  // namespace mediacompressor
