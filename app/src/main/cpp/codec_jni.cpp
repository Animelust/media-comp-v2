// JNI bindings for AVIF (libavif + libaom) and JPEG XL (libjxl) encoding.
// Every entry point returns nullptr on success or a UTF-8 error message on failure.

#include <jni.h>
#include <android/bitmap.h>
#include <android/log.h>

#include <cstdint>
#include <cmath>
#include <cstdio>
#include <cstring>
#include <limits>
#include <memory>
#include <new>
#include <string>
#include <vector>

#include <avif/avif.h>
#include <jxl/color_encoding.h>
#include <jxl/encode.h>
#include <jxl/resizable_parallel_runner.h>
#include <jxl/resizable_parallel_runner_cxx.h>

#include "pixel_conversion.h"

#define TAG "codecjni"
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

namespace {

jstring Err(JNIEnv* env, const std::string& msg) {
    LOGE("%s", msg.c_str());
    return env->NewStringUTF(msg.c_str());
}


bool WriteFile(const std::string& path, const uint8_t* data, size_t size) {
    FILE* f = fopen(path.c_str(), "wb");
    if (!f) return false;
    size_t written = fwrite(data, 1, size, f);
    int rc = fclose(f);
    return written == size && rc == 0;
}

bool ReadFile(const std::string& path, std::vector<uint8_t>* out) {
    FILE* f = fopen(path.c_str(), "rb");
    if (!f) return false;
    fseek(f, 0, SEEK_END);
    long len = ftell(f);
    fseek(f, 0, SEEK_SET);
    if (len < 0) { fclose(f); return false; }
    out->resize(static_cast<size_t>(len));
    size_t got = fread(out->data(), 1, out->size(), f);
    fclose(f);
    return got == out->size();
}

std::string ToStd(JNIEnv* env, jstring s) {
    const char* c = env->GetStringUTFChars(s, nullptr);
    std::string r(c ? c : "");
    if (c) env->ReleaseStringUTFChars(s, c);
    return r;
}

bool SetJxlColorEncodingFromCicp(
        JxlColorEncoding* color, jint cicpPrimaries, jint cicpTransfer, jboolean displayP3) {
    const jint primaries = cicpPrimaries != 0 ? cicpPrimaries : (displayP3 ? 12 : 1);
    const jint transfer = cicpTransfer != 0 ? cicpTransfer : 13;
    JxlColorEncodingSetToSRGB(color, JXL_FALSE);
    color->color_space = JXL_COLOR_SPACE_RGB;
    color->white_point = JXL_WHITE_POINT_D65;
    switch (primaries) {
        case 1:
            color->primaries = JXL_PRIMARIES_SRGB;
            break;
        case 9:
            color->primaries = JXL_PRIMARIES_2100;
            break;
        case 12:
            // CICP 12 is P3-D65 / Display P3 (SMPTE EG 432-1), not
            // cinema DCI-P3 (SMPTE RP 431-2), which is libjxl's P3 enum.
            color->primaries = JXL_PRIMARIES_CUSTOM;
            color->primaries_red_xy[0] = 0.680;
            color->primaries_red_xy[1] = 0.320;
            color->primaries_green_xy[0] = 0.265;
            color->primaries_green_xy[1] = 0.690;
            color->primaries_blue_xy[0] = 0.150;
            color->primaries_blue_xy[1] = 0.060;
            break;
        default:
            return false;
    }
    switch (transfer) {
        case 1: color->transfer_function = JXL_TRANSFER_FUNCTION_709; break;
        case 8: color->transfer_function = JXL_TRANSFER_FUNCTION_LINEAR; break;
        case 13: color->transfer_function = JXL_TRANSFER_FUNCTION_SRGB; break;
        case 16: color->transfer_function = JXL_TRANSFER_FUNCTION_PQ; break;
        case 17: color->transfer_function = JXL_TRANSFER_FUNCTION_DCI; break;
        case 18: color->transfer_function = JXL_TRANSFER_FUNCTION_HLG; break;
        default: return false;
    }
    return true;
}

// RAII lock for an Android Bitmap's pixels.
struct LockedBitmap {
    JNIEnv* env;
    jobject bitmap;
    AndroidBitmapInfo info{};
    void* pixels = nullptr;
    bool ok = false;
    std::string error;

    LockedBitmap(JNIEnv* e, jobject b) : env(e), bitmap(b) {
        if (AndroidBitmap_getInfo(env, bitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS) {
            error = "AndroidBitmap_getInfo failed";
            return;
        }
        if (info.format != ANDROID_BITMAP_FORMAT_RGBA_8888) {
            error = "Bitmap must be RGBA_8888";
            return;
        }
        if (info.width == 0 || info.height == 0 ||
            static_cast<uint64_t>(info.stride) < static_cast<uint64_t>(info.width) * 4u) {
            error = "RGBA_8888 bitmap dimensions or row stride are invalid";
            return;
        }
        if (AndroidBitmap_lockPixels(env, bitmap, &pixels) != ANDROID_BITMAP_RESULT_SUCCESS) {
            error = "AndroidBitmap_lockPixels failed";
            return;
        }
        ok = true;
    }
    ~LockedBitmap() {
        if (ok) AndroidBitmap_unlockPixels(env, bitmap);
    }
};

struct LockedF16Bitmap {
    JNIEnv* env;
    jobject bitmap;
    AndroidBitmapInfo info{};
    void* pixels = nullptr;
    bool ok = false;
    std::string error;

    LockedF16Bitmap(JNIEnv* e, jobject b) : env(e), bitmap(b) {
        if (AndroidBitmap_getInfo(env, bitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS) {
            error = "AndroidBitmap_getInfo failed for RGBA_F16";
            return;
        }
        if (info.format != ANDROID_BITMAP_FORMAT_RGBA_F16) {
            error = "High-precision JPEG XL requires an RGBA_F16 bitmap";
            return;
        }
        if (info.width == 0 || info.height == 0 ||
            static_cast<uint64_t>(info.stride) < static_cast<uint64_t>(info.width) * 8u) {
            error = "RGBA_F16 bitmap dimensions or row stride are invalid";
            return;
        }
        if (AndroidBitmap_lockPixels(env, bitmap, &pixels) != ANDROID_BITMAP_RESULT_SUCCESS) {
            error = "Could not lock RGBA_F16 pixels";
            return;
        }
        ok = true;
    }
    void Unlock() {
        if (ok) {
            AndroidBitmap_unlockPixels(env, bitmap);
            ok = false;
        }
    }
    ~LockedF16Bitmap() { Unlock(); }
};

std::vector<uint8_t> ToVector(JNIEnv* env, jbyteArray arr) {
    std::vector<uint8_t> v;
    if (!arr) return v;
    jsize n = env->GetArrayLength(arr);
    v.resize(static_cast<size_t>(n));
    env->GetByteArrayRegion(arr, 0, n, reinterpret_cast<jbyte*>(v.data()));
    return v;
}

uint32_t ReadBigEndianU32(const std::vector<uint8_t>& bytes, size_t offset) {
    return (static_cast<uint32_t>(bytes[offset]) << 24) |
           (static_cast<uint32_t>(bytes[offset + 1]) << 16) |
           (static_cast<uint32_t>(bytes[offset + 2]) << 8) |
           static_cast<uint32_t>(bytes[offset + 3]);
}

bool ValidateMdcv(
        const std::vector<uint8_t>& mdcv, float* maxMasteringNits, float* minMasteringNits) {
    if (mdcv.empty()) {
        if (maxMasteringNits) *maxMasteringNits = 0.0f;
        if (minMasteringNits) *minMasteringNits = 0.0f;
        return true;
    }
    if (mdcv.size() != 24) return false;

    // Eight chromaticity coordinates are unsigned 16-bit values scaled by 50000.
    for (size_t i = 0; i < 16; i += 2) {
        const uint16_t coordinate = static_cast<uint16_t>(
            (static_cast<uint16_t>(mdcv[i]) << 8) | mdcv[i + 1]);
        if (coordinate > 50000u) return false;
    }
    const uint32_t maxLum = ReadBigEndianU32(mdcv, 16);
    const uint32_t minLum = ReadBigEndianU32(mdcv, 20);
    if (maxLum == 0 || minLum > maxLum) return false;
    if (maxMasteringNits) *maxMasteringNits = static_cast<float>(maxLum) / 10000.0f;
    if (minMasteringNits) *minMasteringNits = static_cast<float>(minLum) / 10000.0f;
    return true;
}

bool SetAvifHdrStaticMetadata(
        JNIEnv* env,
        avifImage* image,
        jint maxCll,
        jint maxPall,
        jbyteArray jMdcv,
        std::string* error) {
    if (maxCll < 0 || maxCll > 65535 || maxPall < 0 || maxPall > 65535) {
        *error = "CLLI values are outside the unsigned 16-bit range.";
        return false;
    }
    image->clli.maxCLL = static_cast<uint16_t>(maxCll);
    image->clli.maxPALL = static_cast<uint16_t>(maxPall);

    const std::vector<uint8_t> mdcv = ToVector(env, jMdcv);
    if (!mdcv.empty()) {
        float maxNits = 0.0f, minNits = 0.0f;
        if (!ValidateMdcv(mdcv, &maxNits, &minNits)) {
            *error = "Mastering-display metadata is malformed or outside the standard coordinate/luminance ranges.";
            return false;
        }
        static const uint8_t boxType[4] = {'m', 'd', 'c', 'v'};
        const avifResult result = avifImageAddOpaqueProperty(image, boxType, mdcv.data(), mdcv.size());
        if (result != AVIF_RESULT_OK) {
            *error = std::string("Could not attach mdcv property: ") + avifResultToString(result);
            return false;
        }
    }
    return true;
}

bool SetJxlHdrStaticMetadata(
        JxlBasicInfo* info,
        jint maxCll,
        jbyteArray jMdcv,
        JNIEnv* env,
        std::string* error) {
    if (maxCll < 0 || maxCll > 65535) {
        *error = "CLLI max content light level is outside the unsigned 16-bit range.";
        return false;
    }
    const std::vector<uint8_t> mdcv = ToVector(env, jMdcv);
    float maxNits = 0.0f;
    if (!ValidateMdcv(mdcv, &maxNits, nullptr)) {
        *error = "Mastering-display metadata is malformed or outside the standard coordinate/luminance ranges.";
        return false;
    }
    if (maxCll > 0) info->intensity_target = static_cast<float>(maxCll);
    else if (maxNits > 0.0f) info->intensity_target = maxNits;
    return true;
}

// Drains a libjxl encoder into a byte vector.
bool DrainJxl(JxlEncoder* enc, std::vector<uint8_t>* out) {
    out->assign(1 << 20, 0);
    uint8_t* next = out->data();
    size_t avail = out->size();
    JxlEncoderStatus st;
    do {
        st = JxlEncoderProcessOutput(enc, &next, &avail);
        if (st == JXL_ENC_NEED_MORE_OUTPUT) {
            size_t used = static_cast<size_t>(next - out->data());
            out->resize(out->size() * 2);
            next = out->data() + used;
            avail = out->size() - used;
        }
    } while (st == JXL_ENC_NEED_MORE_OUTPUT);
    out->resize(static_cast<size_t>(next - out->data()));
    return st == JXL_ENC_SUCCESS;
}

}  // namespace

extern "C" {

// ---------------------------------------------------------------------------------------
// AVIF
// ---------------------------------------------------------------------------------------
JNIEXPORT jstring JNICALL
Java_com_example_mediacompressor_codec_NativeCodecs_encodeAvif(
        JNIEnv* env, jobject /*thiz*/, jobject bitmap, jstring jOutPath,
        jint quality, jint speed, jboolean yuv444, jint depth, jboolean lossless,
        jboolean hasAlpha, jint colorPrimaries, jint transfer, jint matrixCoefficients,
        jboolean fullRange, jbyteArray jExif, jbyteArray jIcc, jbyteArray jXmp, jint threads,
        jint maxCll, jint maxPall, jbyteArray jMdcv) {
    LockedBitmap bm(env, bitmap);
    if (!bm.ok) return Err(env, bm.error);

    const uint32_t w = bm.info.width, h = bm.info.height;
    avifImage* image = avifImageCreate(w, h, static_cast<uint32_t>(depth),
                                       yuv444 ? AVIF_PIXEL_FORMAT_YUV444 : AVIF_PIXEL_FORMAT_YUV420);
    if (!image) return Err(env, "avifImageCreate failed");

    image->colorPrimaries = static_cast<avifColorPrimaries>(colorPrimaries);
    image->transferCharacteristics = static_cast<avifTransferCharacteristics>(transfer);
    image->matrixCoefficients = lossless ? AVIF_MATRIX_COEFFICIENTS_IDENTITY
                                         : static_cast<avifMatrixCoefficients>(matrixCoefficients);
    image->yuvRange = fullRange ? AVIF_RANGE_FULL : AVIF_RANGE_LIMITED;

    avifRGBImage rgb;
    avifRGBImageSetDefaults(&rgb, image);
    rgb.format = AVIF_RGB_FORMAT_RGBA;
    rgb.depth = 8;
    rgb.pixels = static_cast<uint8_t*>(bm.pixels);
    rgb.rowBytes = bm.info.stride;
    rgb.ignoreAlpha = hasAlpha ? AVIF_FALSE : AVIF_TRUE;
    // Android bitmaps with alpha are premultiplied; the file stores straight alpha.
    rgb.alphaPremultiplied = hasAlpha ? AVIF_TRUE : AVIF_FALSE;

    avifResult res = avifImageRGBToYUV(image, &rgb);
    if (res != AVIF_RESULT_OK) {
        std::string m = std::string("RGB->YUV failed: ") + avifResultToString(res);
        avifImageDestroy(image);
        return Err(env, m);
    }

    std::vector<uint8_t> exif = ToVector(env, jExif);
    std::vector<uint8_t> icc = ToVector(env, jIcc);
    std::vector<uint8_t> xmp = ToVector(env, jXmp);
    if (!exif.empty()) avifImageSetMetadataExif(image, exif.data(), exif.size());
    if (!icc.empty()) avifImageSetProfileICC(image, icc.data(), icc.size());
    if (!xmp.empty()) avifImageSetMetadataXMP(image, xmp.data(), xmp.size());

    std::string hdrMetadataError;
    if (!SetAvifHdrStaticMetadata(env, image, maxCll, maxPall, jMdcv, &hdrMetadataError)) {
        avifImageDestroy(image);
        return Err(env, hdrMetadataError);
    }

    avifEncoder* enc = avifEncoderCreate();
    if (!enc) {
        avifImageDestroy(image);
        return Err(env, "avifEncoderCreate failed");
    }
    enc->quality = quality;
    enc->qualityAlpha = lossless ? 100 : quality;
    enc->speed = speed;
    enc->maxThreads = threads > 0 ? threads : 1;
    enc->autoTiling = AVIF_TRUE;

    avifRWData out = AVIF_DATA_EMPTY;
    res = avifEncoderWrite(enc, image, &out);
    std::string error;
    if (res != AVIF_RESULT_OK) {
        error = std::string("AVIF encode failed: ") + avifResultToString(res);
    } else if (!WriteFile(ToStd(env, jOutPath), out.data, out.size)) {
        error = "Could not write AVIF output file";
    }
    avifRWDataFree(&out);
    avifEncoderDestroy(enc);
    avifImageDestroy(image);
    return error.empty() ? nullptr : Err(env, error);
}

JNIEXPORT jstring JNICALL
Java_com_example_mediacompressor_codec_NativeCodecs_encodeAvifF16(
        JNIEnv* env, jobject /*thiz*/, jobject bitmap, jstring jOutPath,
        jint quality, jint speed, jboolean yuv444, jint depth, jboolean lossless,
        jboolean hasAlpha, jint colorPrimaries, jint transfer, jint matrixCoefficients,
        jboolean fullRange, jbyteArray jExif, jbyteArray jIcc, jbyteArray jXmp, jint threads,
        jint maxCll, jint maxPall, jbyteArray jMdcv) {
    if (lossless) return Err(env, "The F16 AVIF path is currently 10/12-bit output, not mathematically lossless. Use JPEG XL for the F16 lossless path.");
    if (depth != 10 && depth != 12) return Err(env, "F16 AVIF output depth must be 10 or 12 bits.");

    LockedF16Bitmap bm(env, bitmap);
    if (!bm.ok) return Err(env, bm.error);

    const uint32_t w = bm.info.width, h = bm.info.height;
    if (static_cast<uint64_t>(w) * 8u > std::numeric_limits<uint32_t>::max())
        return Err(env, "RGBA_F16 row stride exceeds libavif limits.");
    const size_t pixelCount = static_cast<size_t>(w) * static_cast<size_t>(h);
    if (pixelCount > std::numeric_limits<size_t>::max() / 4u)
        return Err(env, "RGBA_F16 bitmap is too large to encode safely.");

    std::unique_ptr<uint16_t[]> packed(new (std::nothrow) uint16_t[pixelCount * 4u]);
    if (!packed) return Err(env, "Not enough memory for the AVIF F16 conversion buffer.");

    const auto* source = static_cast<const uint8_t*>(bm.pixels);
    bool validSamples = true;
    for (uint32_t y = 0; y < h && validSamples; ++y) {
        const auto* row = reinterpret_cast<const uint16_t*>(
            source + static_cast<size_t>(y) * bm.info.stride);
        auto* destination = packed.get() + static_cast<size_t>(y) * w * 4u;
        for (uint32_t x = 0; x < w; ++x) {
            const size_t sourceOffset = static_cast<size_t>(x) * 4u;
            const size_t destinationOffset = static_cast<size_t>(x) * 4u;
            if (!mediacompressor::HalfToUnorm16(row[sourceOffset], &destination[destinationOffset]) ||
                !mediacompressor::HalfToUnorm16(row[sourceOffset + 1], &destination[destinationOffset + 1]) ||
                !mediacompressor::HalfToUnorm16(row[sourceOffset + 2], &destination[destinationOffset + 2])) {
                validSamples = false;
                break;
            }
            if (hasAlpha) {
                if (!mediacompressor::HalfToUnorm16(row[sourceOffset + 3], &destination[destinationOffset + 3])) {
                    validSamples = false;
                    break;
                }
            } else {
                destination[destinationOffset + 3] = 65535u;
            }
        }
    }
    bm.Unlock();
    if (!validSamples) {
        return Err(env, "RGBA_F16 AVIF input contains non-finite or out-of-range samples. The encoder will not silently clip HDR values.");
    }

    avifImage* image = avifImageCreate(
        w, h, static_cast<uint32_t>(depth),
        yuv444 ? AVIF_PIXEL_FORMAT_YUV444 : AVIF_PIXEL_FORMAT_YUV420);
    if (!image) return Err(env, "avifImageCreate failed for F16 input.");

    image->colorPrimaries = static_cast<avifColorPrimaries>(colorPrimaries);
    image->transferCharacteristics = static_cast<avifTransferCharacteristics>(transfer);
    image->matrixCoefficients = static_cast<avifMatrixCoefficients>(matrixCoefficients);
    image->yuvRange = fullRange ? AVIF_RANGE_FULL : AVIF_RANGE_LIMITED;

    avifRGBImage rgb;
    avifRGBImageSetDefaults(&rgb, image);
    rgb.format = AVIF_RGB_FORMAT_RGBA;
    rgb.depth = 16;
    rgb.isFloat = AVIF_FALSE;
    rgb.pixels = reinterpret_cast<uint8_t*>(packed.get());
    rgb.rowBytes = w * 8u;
    rgb.ignoreAlpha = hasAlpha ? AVIF_FALSE : AVIF_TRUE;
    rgb.alphaPremultiplied = hasAlpha ? AVIF_TRUE : AVIF_FALSE;

    // libavif 1.3.0 supports integer RGB->YUV at 16-bit depth, but its float
    // RGB->YUV implementation returns NOT_IMPLEMENTED. Convert Android binary16
    // samples to 16-bit UNORM above, then use the supported integer conversion.
    avifResult res = avifImageRGBToYUV(image, &rgb);
    if (res != AVIF_RESULT_OK) {
        std::string m = std::string("F16->UNORM16 RGB->YUV failed: ") + avifResultToString(res);
        avifImageDestroy(image);
        return Err(env, m);
    }

    std::vector<uint8_t> exif = ToVector(env, jExif);
    std::vector<uint8_t> icc = ToVector(env, jIcc);
    std::vector<uint8_t> xmp = ToVector(env, jXmp);
    if (!exif.empty()) avifImageSetMetadataExif(image, exif.data(), exif.size());
    if (!icc.empty()) avifImageSetProfileICC(image, icc.data(), icc.size());
    if (!xmp.empty()) avifImageSetMetadataXMP(image, xmp.data(), xmp.size());

    std::string hdrMetadataError;
    if (!SetAvifHdrStaticMetadata(env, image, maxCll, maxPall, jMdcv, &hdrMetadataError)) {
        avifImageDestroy(image);
        return Err(env, hdrMetadataError);
    }

    avifEncoder* enc = avifEncoderCreate();
    if (!enc) {
        avifImageDestroy(image);
        return Err(env, "avifEncoderCreate failed for F16 input.");
    }
    enc->quality = quality;
    enc->qualityAlpha = quality;
    enc->speed = speed;
    enc->maxThreads = threads > 0 ? threads : 1;
    enc->autoTiling = AVIF_TRUE;

    avifRWData out = AVIF_DATA_EMPTY;
    res = avifEncoderWrite(enc, image, &out);
    std::string error;
    if (res != AVIF_RESULT_OK) {
        error = std::string("F16 AVIF encode failed: ") + avifResultToString(res);
    } else if (!WriteFile(ToStd(env, jOutPath), out.data, out.size)) {
        error = "Could not write F16 AVIF output file";
    }
    avifRWDataFree(&out);
    avifEncoderDestroy(enc);
    avifImageDestroy(image);
    return error.empty() ? nullptr : Err(env, error);
}

// ---------------------------------------------------------------------------------------
// JPEG XL from decoded pixels (lossless or distance-based)
// ---------------------------------------------------------------------------------------
JNIEXPORT jstring JNICALL
Java_com_example_mediacompressor_codec_NativeCodecs_encodeJxl(
        JNIEnv* env, jobject /*thiz*/, jobject bitmap, jstring jOutPath,
        jfloat distance, jint effort, jboolean lossless, jboolean hasAlpha,
        jboolean displayP3, jint cicpPrimaries, jint cicpTransfer,
        jbyteArray jExif, jbyteArray jIcc, jbyteArray jXmp, jint threads,
        jint maxCll, jbyteArray jMdcv) {
    LockedBitmap bm(env, bitmap);
    if (!bm.ok) return Err(env, bm.error);

    const uint32_t w = bm.info.width, h = bm.info.height;
    const uint32_t channels = hasAlpha ? 4 : 3;

    // libjxl wants tightly packed rows, and 3 channels when there is no alpha.
    const size_t pixelCount = static_cast<size_t>(w) * static_cast<size_t>(h);
    if (pixelCount > std::numeric_limits<size_t>::max() / channels)
        return Err(env, "RGBA_8888 bitmap is too large to encode safely");
    std::unique_ptr<uint8_t[]> packed(new (std::nothrow) uint8_t[pixelCount * channels]);
    if (!packed) return Err(env, "Not enough memory for the JPEG XL working buffer");
    const uint8_t* src = static_cast<const uint8_t*>(bm.pixels);
    for (uint32_t y = 0; y < h; ++y) {
        const uint8_t* row = src + static_cast<size_t>(y) * bm.info.stride;
        uint8_t* dst = packed.get() + static_cast<size_t>(y) * w * channels;
        if (hasAlpha) {
            memcpy(dst, row, static_cast<size_t>(w) * 4);
        } else {
            for (uint32_t x = 0; x < w; ++x) {
                dst[x * 3 + 0] = row[x * 4 + 0];
                dst[x * 3 + 1] = row[x * 4 + 1];
                dst[x * 3 + 2] = row[x * 4 + 2];
            }
        }
    }

    JxlEncoder* enc = JxlEncoderCreate(nullptr);
    if (!enc) return Err(env, "JxlEncoderCreate failed");
    auto runner = JxlResizableParallelRunnerMake(nullptr);
    if (!runner) {
        JxlEncoderDestroy(enc);
        return Err(env, "JxlResizableParallelRunnerMake failed");
    }
    const int suggestedThreads = JxlResizableParallelRunnerSuggestThreads(w, h);
    JxlResizableParallelRunnerSetThreads(runner.get(), threads > 0 ? threads : suggestedThreads);
    if (JxlEncoderSetParallelRunner(enc, JxlResizableParallelRunner, runner.get()) != JXL_ENC_SUCCESS) {
        JxlEncoderDestroy(enc);
        return Err(env, "JxlEncoderSetParallelRunner failed");
    }

    auto fail = [&](const char* what) {
        std::string m = std::string("JPEG XL: ") + what;
        JxlEncoderDestroy(enc);
        return Err(env, m);
    };

    std::vector<uint8_t> exif = ToVector(env, jExif);
    std::vector<uint8_t> icc = ToVector(env, jIcc);
    std::vector<uint8_t> xmp = ToVector(env, jXmp);
    if ((!exif.empty() || !xmp.empty()) && JxlEncoderUseBoxes(enc) != JXL_ENC_SUCCESS) return fail("UseBoxes failed");

    JxlBasicInfo info;
    JxlEncoderInitBasicInfo(&info);
    info.xsize = w;
    info.ysize = h;
    info.bits_per_sample = 8;
    info.exponent_bits_per_sample = 0;
    info.uses_original_profile = lossless ? JXL_TRUE : JXL_FALSE;
    info.num_color_channels = 3;
    std::string hdrMetadataError;
    if (!SetJxlHdrStaticMetadata(&info, maxCll, jMdcv, env, &hdrMetadataError))
        return fail(hdrMetadataError.c_str());
    if (hasAlpha) {
        info.num_extra_channels = 1;
        info.alpha_bits = 8;
        info.alpha_premultiplied = JXL_TRUE;
    }
    if (JxlEncoderSetBasicInfo(enc, &info) != JXL_ENC_SUCCESS) return fail("SetBasicInfo failed");

    JxlColorEncoding color;
    if (!icc.empty()) {
        if (JxlEncoderSetICCProfile(enc, icc.data(), icc.size()) != JXL_ENC_SUCCESS) return fail("SetICCProfile failed");
    } else {
        if (!SetJxlColorEncodingFromCicp(&color, cicpPrimaries, cicpTransfer, displayP3))
            return fail("unsupported CICP primaries/transfer without an ICC profile");
        if (JxlEncoderSetColorEncoding(enc, &color) != JXL_ENC_SUCCESS) return fail("SetColorEncoding failed");
    }

    JxlEncoderFrameSettings* fs = JxlEncoderFrameSettingsCreate(enc, nullptr);
    if (!fs) return fail("FrameSettingsCreate failed");
    if (JxlEncoderFrameSettingsSetOption(fs, JXL_ENC_FRAME_SETTING_EFFORT, effort) != JXL_ENC_SUCCESS)
        return fail("setting effort failed");
    if (lossless) {
        if (JxlEncoderSetFrameLossless(fs, JXL_TRUE) != JXL_ENC_SUCCESS) return fail("SetFrameLossless failed");
    } else {
        if (JxlEncoderSetFrameDistance(fs, distance) != JXL_ENC_SUCCESS) return fail("SetFrameDistance failed");
    }

    JxlPixelFormat pf = {channels, JXL_TYPE_UINT8, JXL_NATIVE_ENDIAN, 0};
    if (JxlEncoderAddImageFrame(fs, &pf, packed.get(), pixelCount * channels) != JXL_ENC_SUCCESS)
        return fail("AddImageFrame failed");

    if (!exif.empty()) {
        // JPEG XL Exif box starts with the 4-byte offset to the TIFF header.
        std::vector<uint8_t> box(4 + exif.size(), 0);
        memcpy(box.data() + 4, exif.data(), exif.size());
        if (JxlEncoderAddBox(enc, "Exif", box.data(), box.size(), JXL_TRUE) != JXL_ENC_SUCCESS)
            return fail("AddBox(Exif) failed");
    }
    if (!xmp.empty() && JxlEncoderAddBox(enc, "xml ", xmp.data(), xmp.size(), JXL_TRUE) != JXL_ENC_SUCCESS)
        return fail("AddBox(xml) failed");
    JxlEncoderCloseInput(enc);

    std::vector<uint8_t> out;
    if (!DrainJxl(enc, &out)) return fail("ProcessOutput failed");
    JxlEncoderDestroy(enc);

    if (!WriteFile(ToStd(env, jOutPath), out.data(), out.size()))
        return Err(env, "Could not write JPEG XL output file");
    return nullptr;
}

// ---------------------------------------------------------------------------------------
// High-precision RGBA_F16 -> JPEG XL. Input channels are IEEE-754 binary16.
// ---------------------------------------------------------------------------------------
JNIEXPORT jstring JNICALL
Java_com_example_mediacompressor_codec_NativeCodecs_encodeJxlF16(
        JNIEnv* env, jobject /*thiz*/, jobject bitmap, jstring jOutPath,
        jfloat distance, jint effort, jboolean lossless, jboolean hasAlpha, jboolean displayP3,
        jint cicpPrimaries, jint cicpTransfer,
        jbyteArray jExif, jbyteArray jIcc, jbyteArray jXmp, jint threads,
        jint maxCll, jbyteArray jMdcv) {
    LockedF16Bitmap bm(env, bitmap);
    if (!bm.ok) return Err(env, bm.error);

    const uint32_t w = bm.info.width, h = bm.info.height;
    const uint32_t channels = hasAlpha ? 4 : 3;
    const size_t pixelCount = static_cast<size_t>(w) * static_cast<size_t>(h);
    if (pixelCount > std::numeric_limits<size_t>::max() / channels)
        return Err(env, "RGBA_F16 bitmap is too large to encode safely");
    std::unique_ptr<uint16_t[]> packed(new (std::nothrow) uint16_t[pixelCount * channels]);
    if (!packed) return Err(env, "Not enough memory for the JPEG XL F16 working buffer");
    const auto* src = static_cast<const uint8_t*>(bm.pixels);
    bool containsNonFiniteSample = false;
    for (uint32_t y = 0; y < h; ++y) {
        const auto* row = reinterpret_cast<const uint16_t*>(src + static_cast<size_t>(y) * bm.info.stride);
        auto* dst = packed.get() + static_cast<size_t>(y) * w * channels;
        for (uint32_t x = 0; x < w; ++x) {
            const uint16_t* pixel = row + static_cast<size_t>(x) * 4;
            // IEEE-754 binary16 uses an all-ones exponent for NaN and infinity.
            // libjxl explicitly rejects non-finite floating-point input samples.
            for (uint32_t c = 0; c < channels; ++c) {
                if ((pixel[c] & 0x7c00u) == 0x7c00u) containsNonFiniteSample = true;
                dst[static_cast<size_t>(x) * channels + c] = pixel[c];
            }
        }
    }
    bm.Unlock();
    if (containsNonFiniteSample)
        return Err(env, "RGBA_F16 bitmap contains NaN or infinity; JPEG XL encoding was stopped");

    JxlEncoder* enc = JxlEncoderCreate(nullptr);
    if (!enc) return Err(env, "JxlEncoderCreate failed");
    auto runner = JxlResizableParallelRunnerMake(nullptr);
    if (!runner) {
        JxlEncoderDestroy(enc);
        return Err(env, "JxlResizableParallelRunnerMake failed");
    }
    const int suggested = JxlResizableParallelRunnerSuggestThreads(w, h);
    JxlResizableParallelRunnerSetThreads(runner.get(), threads > 0 ? threads : suggested);
    if (JxlEncoderSetParallelRunner(enc, JxlResizableParallelRunner, runner.get()) != JXL_ENC_SUCCESS) {
        JxlEncoderDestroy(enc);
        return Err(env, "JxlEncoderSetParallelRunner failed");
    }
    auto fail = [&](const char* what) {
        JxlEncoderDestroy(enc);
        return Err(env, std::string("JPEG XL F16: ") + what);
    };

    std::vector<uint8_t> exif = ToVector(env, jExif);
    std::vector<uint8_t> icc = ToVector(env, jIcc);
    std::vector<uint8_t> xmp = ToVector(env, jXmp);
    if ((!exif.empty() || !xmp.empty()) && JxlEncoderUseBoxes(enc) != JXL_ENC_SUCCESS)
        return fail("UseBoxes failed");

    JxlBasicInfo basic;
    JxlEncoderInitBasicInfo(&basic);
    basic.xsize = w;
    basic.ysize = h;
    basic.bits_per_sample = 16;
    basic.exponent_bits_per_sample = 5;
    // Match the regular 8-bit path: keep the source profile for true lossless output;
    // let libjxl use its internal coding space for distance-based compression.
    basic.uses_original_profile = lossless ? JXL_TRUE : JXL_FALSE;
    basic.num_color_channels = 3;
    std::string hdrMetadataError;
    if (!SetJxlHdrStaticMetadata(&basic, maxCll, jMdcv, env, &hdrMetadataError))
        return fail(hdrMetadataError.c_str());
    if (hasAlpha) {
        basic.num_extra_channels = 1;
        basic.alpha_bits = 16;
        basic.alpha_exponent_bits = 5;
        basic.alpha_premultiplied = JXL_TRUE;
    }
    if (JxlEncoderSetBasicInfo(enc, &basic) != JXL_ENC_SUCCESS) return fail("SetBasicInfo failed");
    if (!icc.empty()) {
        if (JxlEncoderSetICCProfile(enc, icc.data(), icc.size()) != JXL_ENC_SUCCESS)
            return fail("SetICCProfile failed");
    } else {
        JxlColorEncoding color;
        if (!SetJxlColorEncodingFromCicp(&color, cicpPrimaries, cicpTransfer, displayP3))
            return fail("unsupported CICP primaries/transfer without an ICC profile");
        if (JxlEncoderSetColorEncoding(enc, &color) != JXL_ENC_SUCCESS)
            return fail("SetColorEncoding failed");
    }

    JxlEncoderFrameSettings* fs = JxlEncoderFrameSettingsCreate(enc, nullptr);
    if (!fs) return fail("FrameSettingsCreate failed");
    if (JxlEncoderFrameSettingsSetOption(fs, JXL_ENC_FRAME_SETTING_EFFORT, effort) != JXL_ENC_SUCCESS)
        return fail("setting effort failed");
    if (lossless) {
        if (JxlEncoderSetFrameLossless(fs, JXL_TRUE) != JXL_ENC_SUCCESS) return fail("SetFrameLossless failed");
    } else {
        if (JxlEncoderSetFrameDistance(fs, distance) != JXL_ENC_SUCCESS) return fail("SetFrameDistance failed");
    }
    JxlPixelFormat pf = {channels, JXL_TYPE_FLOAT16, JXL_NATIVE_ENDIAN, 0};
    if (JxlEncoderAddImageFrame(fs, &pf, packed.get(), pixelCount * channels * sizeof(uint16_t)) != JXL_ENC_SUCCESS)
        return fail("AddImageFrame failed");

    if (!exif.empty()) {
        std::vector<uint8_t> box(4 + exif.size(), 0);
        memcpy(box.data() + 4, exif.data(), exif.size());
        if (JxlEncoderAddBox(enc, "Exif", box.data(), box.size(), JXL_TRUE) != JXL_ENC_SUCCESS)
            return fail("AddBox(Exif) failed");
    }
    if (!xmp.empty() && JxlEncoderAddBox(enc, "xml ", xmp.data(), xmp.size(), JXL_TRUE) != JXL_ENC_SUCCESS)
        return fail("AddBox(xml) failed");
    JxlEncoderCloseInput(enc);

    std::vector<uint8_t> out;
    if (!DrainJxl(enc, &out)) return fail("ProcessOutput failed");
    JxlEncoderDestroy(enc);
    if (!WriteFile(ToStd(env, jOutPath), out.data(), out.size()))
        return Err(env, "Could not write JPEG XL output file");
    return nullptr;
}

// ---------------------------------------------------------------------------------------
// JPEG -> JPEG XL, reversible (the original JPEG can be rebuilt bit-for-bit)
// ---------------------------------------------------------------------------------------
JNIEXPORT jstring JNICALL
Java_com_example_mediacompressor_codec_NativeCodecs_recompressJpegToJxl(
        JNIEnv* env, jobject /*thiz*/, jstring jInPath, jstring jOutPath, jint effort) {
    std::vector<uint8_t> jpeg;
    if (!ReadFile(ToStd(env, jInPath), &jpeg)) return Err(env, "Could not read input JPEG");

    JxlEncoder* enc = JxlEncoderCreate(nullptr);
    if (!enc) return Err(env, "JxlEncoderCreate failed");
    auto runner = JxlResizableParallelRunnerMake(nullptr);
    if (!runner) {
        JxlEncoderDestroy(enc);
        return Err(env, "JxlResizableParallelRunnerMake failed");
    }
    JxlResizableParallelRunnerSetThreads(runner.get(), 4);
    if (JxlEncoderSetParallelRunner(enc, JxlResizableParallelRunner, runner.get()) != JXL_ENC_SUCCESS) {
        JxlEncoderDestroy(enc);
        return Err(env, "JxlEncoderSetParallelRunner failed");
    }

    auto fail = [&](const char* what) {
        std::string m = std::string("JPEG XL transcode: ") + what;
        JxlEncoderDestroy(enc);
        return Err(env, m);
    };

    // Keeps the metadata needed to reconstruct the original JPEG exactly.
    if (JxlEncoderStoreJPEGMetadata(enc, JXL_TRUE) != JXL_ENC_SUCCESS) return fail("StoreJPEGMetadata failed");

    JxlEncoderFrameSettings* fs = JxlEncoderFrameSettingsCreate(enc, nullptr);
    if (!fs) return fail("FrameSettingsCreate failed");
    if (JxlEncoderFrameSettingsSetOption(fs, JXL_ENC_FRAME_SETTING_EFFORT, effort) != JXL_ENC_SUCCESS)
        return fail("setting effort failed");
    if (JxlEncoderAddJPEGFrame(fs, jpeg.data(), jpeg.size()) != JXL_ENC_SUCCESS)
        return fail("AddJPEGFrame failed (progressive/arithmetic or unusual JPEG?)");
    JxlEncoderCloseInput(enc);

    std::vector<uint8_t> out;
    if (!DrainJxl(enc, &out)) return fail("ProcessOutput failed");
    JxlEncoderDestroy(enc);

    if (!WriteFile(ToStd(env, jOutPath), out.data(), out.size()))
        return Err(env, "Could not write JPEG XL output file");
    return nullptr;
}

}  // extern "C"
