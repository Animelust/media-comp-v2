#include "pixel_conversion.h"

#include <cassert>
#include <cstdint>
#include <limits>

int main() {
    using mediacompressor::HalfToFloat;
    using mediacompressor::HalfToUnorm16;

    assert(HalfToFloat(0x0000u) == 0.0f);
    assert(HalfToFloat(0x3C00u) == 1.0f);
    assert(HalfToFloat(0x3800u) == 0.5f);
    assert(HalfToFloat(0x3400u) == 0.25f);
    assert(HalfToFloat(0x0001u) > 0.0f); // Smallest positive subnormal.
    assert(HalfToFloat(0x8000u) == 0.0f); // Negative zero.

    uint16_t result = 0;
    assert(HalfToUnorm16(0x0000u, &result) && result == 0u);
    assert(HalfToUnorm16(0x3800u, &result) && result == 32768u);
    assert(HalfToUnorm16(0x3C00u, &result) && result == 65535u);

    assert(!HalfToUnorm16(0xBC00u, &result)); // -1.0
    assert(!HalfToUnorm16(0x3C01u, &result)); // Greater than 1.0
    assert(!HalfToUnorm16(0x7C00u, &result)); // +Infinity
    assert(!HalfToUnorm16(0xFC00u, &result)); // -Infinity
    assert(!HalfToUnorm16(0x7E00u, &result)); // NaN
    assert(!HalfToUnorm16(0x3C00u, nullptr));

    return 0;
}
