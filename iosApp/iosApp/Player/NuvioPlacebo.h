// Fork: seek-bar pictures of HDR / Dolby Vision videos made with libplacebo, the colour engine
// mpv uses to show the video itself, so the pictures get the same colours as the video.
//
// Plain C on purpose: Swift can't import the Libplacebo framework module (its umbrella includes
// Windows / dav1d headers), so NuvioPlacebo.c includes the matching libplacebo 7.360.1 headers
// from iosApp/ThirdParty/include and Swift only sees the small interface below.

#ifndef NUVIO_PLACEBO_H
#define NUVIO_PLACEBO_H

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

/// Pixel layouts the picture-maker hands over.
enum {
    NUVIO_PL_LAYOUT_NV12 = 0,       // 8-bit, luma + interleaved chroma
    NUVIO_PL_LAYOUT_P010 = 1,       // 10-bit in the top bits of 16, luma + interleaved chroma
    NUVIO_PL_LAYOUT_YUV420P = 2,    // 8-bit, three planes
    NUVIO_PL_LAYOUT_YUV420P10 = 3,  // 10-bit in the low bits of 16, three planes
};

/// Colour tags (0 = not said, libplacebo then guesses like it does for the video).
enum { NUVIO_PL_SYS_UNKNOWN = 0, NUVIO_PL_SYS_BT601, NUVIO_PL_SYS_BT709, NUVIO_PL_SYS_BT2020_NC, NUVIO_PL_SYS_BT2020_C };
enum { NUVIO_PL_LEVELS_UNKNOWN = 0, NUVIO_PL_LEVELS_LIMITED, NUVIO_PL_LEVELS_FULL };
enum { NUVIO_PL_PRIM_UNKNOWN = 0, NUVIO_PL_PRIM_BT601_525, NUVIO_PL_PRIM_BT601_625, NUVIO_PL_PRIM_BT709, NUVIO_PL_PRIM_BT2020, NUVIO_PL_PRIM_P3_D65 };
enum { NUVIO_PL_TRC_UNKNOWN = 0, NUVIO_PL_TRC_BT1886, NUVIO_PL_TRC_SRGB, NUVIO_PL_TRC_PQ, NUVIO_PL_TRC_HLG };

/// Dolby Vision reshaping data, flattened (same order and scaling as libplacebo's own
/// pl_map_dovi_metadata):
/// floats: [0..2] ycc_to_rgb offset, [3..11] ycc_to_rgb matrix, [12..20] rgb_to_lms matrix,
///         then per component (3x, 209 each): pivots[9], poly[8][3], mmr_constant[8], mmr[8][3][7].
/// ints:   per component (3x, 17 each): num_pivots, method[8] (0 = curve, 1 = MMR), mmr_order[8].
#define NUVIO_PL_DOVI_FLOATS 648
#define NUVIO_PL_DOVI_INTS 51

typedef struct NuvioPlaceboInput {
    int layout;
    int width;
    int height;
    const void *plane0;
    const void *plane1;
    const void *plane2;
    int stride0;
    int stride1;
    int stride2;

    int system;
    int levels;
    int primaries;
    int transfer;
    int chromaLocation;   // FFmpeg's numbering (0 = not said, 1 = left, 2 = center, 3 = top-left, ...)

    // HDR10 mastering / light level (0 = not said).
    float minLuma;
    float maxLuma;
    float maxCll;
    float maxFall;
    const float *masteringPrimaries;  // 8 values: red x,y green x,y blue x,y white x,y, or NULL

    // Dolby Vision (hasDovi = 1 when the frame's reshaping data should be applied).
    int hasDovi;
    const float *doviFloats;
    const int32_t *doviInts;
    float doviSourceMinPq;  // 0-4095
    float doviSourceMaxPq;  // 0-4095

    // Dolby Vision scene brightness (raw RPU bytes), or NULL.
    const uint8_t *rpu;
    size_t rpuSize;
} NuvioPlaceboInput;

typedef struct NuvioPlaceboTimings {
    double setupMs;     // > 0 when the engine was started for this picture
    double uploadMs;
    double renderMs;    // includes building colour programs the first time
    double downloadMs;
    int created;        // 1 when the engine was started for this picture
} NuvioPlaceboTimings;

/// level: libplacebo's (1 fatal, 2 error, 3 warn, 4 info, 5 debug).
typedef void (*NuvioPlaceboLogCallback)(int level, const char *message);

/// Where finished colour programs are kept between app launches (must end with '/', must exist).
void nuvio_placebo_configure(const char *cacheDirectory, NuvioPlaceboLogCallback log, int verbose);

/// Makes one picture. out must hold outWidth * outHeight * 4 bytes (RGBA, opaque).
/// Returns 1 on success; on failure error gets the reason and the return is 0
/// (-1 when the engine itself couldn't start, so the caller can stop trying).
int nuvio_placebo_render(
    const NuvioPlaceboInput *input,
    int outWidth,
    int outHeight,
    uint8_t *out,
    NuvioPlaceboTimings *timings,
    char *error,
    size_t errorSize
);

/// One line about the engine (Vulkan version, compute support, cache), for the logs.
void nuvio_placebo_describe(char *out, size_t size);

/// Frees the graphics device and everything on it (started again on the next picture).
void nuvio_placebo_shutdown(void);

#ifdef __cplusplus
}
#endif

#endif
