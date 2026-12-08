// Fork: seek-bar pictures through libplacebo (see NuvioPlacebo.h).
//
// One small graphics device (Vulkan on Metal via MoltenVK, like the player) is shared by every
// picture-maker and used by one picture at a time. Pictures are tiny (about 320 px wide), so each
// one is a few milliseconds of graphics-chip work. The colour programs libplacebo builds the first
// time are kept on disk, so later launches skip that step.

#include "NuvioPlacebo.h"

#include <pthread.h>
#include <stdio.h>
#include <string.h>
#include <time.h>

#include <libplacebo/cache.h>
#include <libplacebo/colorspace.h>
#include <libplacebo/log.h>
#include <libplacebo/renderer.h>
#include <libplacebo/shaders/colorspace.h>
#include <libplacebo/utils/dolbyvision.h>
#include <libplacebo/utils/upload.h>
#include <libplacebo/vulkan.h>

static pthread_mutex_t g_lock = PTHREAD_MUTEX_INITIALIZER;
static NuvioPlaceboLogCallback g_log_callback = NULL;
static int g_verbose = 0;
static char g_cache_directory[1024];

static pl_log g_log = NULL;
static pl_vulkan g_vulkan = NULL;
static pl_renderer g_renderer = NULL;
static pl_cache g_cache = NULL;
static pl_tex g_plane_textures[3] = {NULL, NULL, NULL};
static pl_tex g_target = NULL;
static struct pl_dovi_metadata g_dovi;

static double now_ms(void)
{
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (double) ts.tv_sec * 1000.0 + (double) ts.tv_nsec / 1000000.0;
}

static void forward_log(void *priv, enum pl_log_level level, const char *message)
{
    (void) priv;
    NuvioPlaceboLogCallback callback = g_log_callback;
    if (callback && message)
        callback((int) level, message);
}

void nuvio_placebo_configure(const char *cacheDirectory, NuvioPlaceboLogCallback log, int verbose)
{
    pthread_mutex_lock(&g_lock);
    g_log_callback = log;
    g_verbose = verbose;
    if (cacheDirectory) {
        snprintf(g_cache_directory, sizeof(g_cache_directory), "%s", cacheDirectory);
    } else {
        g_cache_directory[0] = '\0';
    }
    if (g_log)
        pl_log_level_update(g_log, g_verbose ? PL_LOG_INFO : PL_LOG_WARN);
    pthread_mutex_unlock(&g_lock);
}

static void destroy_locked(void)
{
    if (g_vulkan) {
        pl_gpu gpu = g_vulkan->gpu;
        for (int i = 0; i < 3; i++)
            pl_tex_destroy(gpu, &g_plane_textures[i]);
        pl_tex_destroy(gpu, &g_target);
    }
    pl_renderer_destroy(&g_renderer);
    pl_vulkan_destroy(&g_vulkan);
    pl_cache_destroy(&g_cache);
}

static int ensure_started_locked(char *error, size_t errorSize)
{
    if (g_renderer)
        return 1;
    if (!g_log) {
        g_log = pl_log_create(PL_API_VER, pl_log_params(
            .log_cb = forward_log,
            .log_level = g_verbose ? PL_LOG_INFO : PL_LOG_WARN,
        ));
    } else {
        // Fork (9 Dec): the device/feature dump (80 lines) only with detailed logs on; the app logs
        // its own one-line summary when the colour engine starts. Problems are always logged.
        pl_log_level_update(g_log, g_verbose ? PL_LOG_INFO : PL_LOG_WARN);
    }

    struct pl_vulkan_params vulkanParams = pl_vulkan_default_params;
    vulkanParams.async_transfer = false;
    vulkanParams.async_compute = false;
    vulkanParams.queue_count = 1;
    g_vulkan = pl_vulkan_create(g_log, &vulkanParams);
    if (!g_vulkan) {
        snprintf(error, errorSize, "the graphics device (Vulkan on Metal) didn't start");
        pl_log_level_update(g_log, g_verbose ? PL_LOG_INFO : PL_LOG_WARN);
        return -1;
    }

    if (g_cache_directory[0]) {
        g_cache = pl_cache_create(pl_cache_params(
            .log = g_log,
            .max_total_size = 24 << 20,
            .set = pl_cache_set_dir,
            .get = pl_cache_get_dir,
            .priv = g_cache_directory,
        ));
        if (g_cache)
            pl_gpu_set_cache(g_vulkan->gpu, g_cache);
    }

    g_renderer = pl_renderer_create(g_log, g_vulkan->gpu);
    if (!g_renderer) {
        snprintf(error, errorSize, "libplacebo's renderer didn't start");
        destroy_locked();
        pl_log_level_update(g_log, g_verbose ? PL_LOG_INFO : PL_LOG_WARN);
        return -1;
    }
    pl_log_level_update(g_log, g_verbose ? PL_LOG_INFO : PL_LOG_WARN);
    return 1;
}

static enum pl_color_system map_system(int value)
{
    switch (value) {
    case NUVIO_PL_SYS_BT601: return PL_COLOR_SYSTEM_BT_601;
    case NUVIO_PL_SYS_BT709: return PL_COLOR_SYSTEM_BT_709;
    case NUVIO_PL_SYS_BT2020_NC: return PL_COLOR_SYSTEM_BT_2020_NC;
    case NUVIO_PL_SYS_BT2020_C: return PL_COLOR_SYSTEM_BT_2020_C;
    default: return PL_COLOR_SYSTEM_UNKNOWN;
    }
}

static enum pl_color_levels map_levels(int value)
{
    switch (value) {
    case NUVIO_PL_LEVELS_LIMITED: return PL_COLOR_LEVELS_LIMITED;
    case NUVIO_PL_LEVELS_FULL: return PL_COLOR_LEVELS_FULL;
    default: return PL_COLOR_LEVELS_UNKNOWN;
    }
}

static enum pl_color_primaries map_primaries(int value)
{
    switch (value) {
    case NUVIO_PL_PRIM_BT601_525: return PL_COLOR_PRIM_BT_601_525;
    case NUVIO_PL_PRIM_BT601_625: return PL_COLOR_PRIM_BT_601_625;
    case NUVIO_PL_PRIM_BT709: return PL_COLOR_PRIM_BT_709;
    case NUVIO_PL_PRIM_BT2020: return PL_COLOR_PRIM_BT_2020;
    case NUVIO_PL_PRIM_P3_D65: return PL_COLOR_PRIM_DISPLAY_P3;
    default: return PL_COLOR_PRIM_UNKNOWN;
    }
}

static enum pl_color_transfer map_transfer(int value)
{
    switch (value) {
    case NUVIO_PL_TRC_BT1886: return PL_COLOR_TRC_BT_1886;
    case NUVIO_PL_TRC_SRGB: return PL_COLOR_TRC_SRGB;
    case NUVIO_PL_TRC_PQ: return PL_COLOR_TRC_PQ;
    case NUVIO_PL_TRC_HLG: return PL_COLOR_TRC_HLG;
    default: return PL_COLOR_TRC_UNKNOWN;
    }
}

// Same as libplacebo's pl_map_dovi_metadata, from the flattened values (see NuvioPlacebo.h).
static void fill_dovi(struct pl_dovi_metadata *dovi, const float *f, const int32_t *n)
{
    memset(dovi, 0, sizeof(*dovi));
    for (int i = 0; i < 3; i++)
        dovi->nonlinear_offset[i] = f[i];
    for (int i = 0; i < 9; i++) {
        (&dovi->nonlinear.m[0][0])[i] = f[3 + i];
        (&dovi->linear.m[0][0])[i] = f[12 + i];
    }
    for (int c = 0; c < 3; c++) {
        const float *cf = f + 21 + c * 209;
        const int32_t *ci = n + c * 17;
        struct pl_reshape_data *out = &dovi->comp[c];
        int pivots = ci[0];
        if (pivots < 0) pivots = 0;
        if (pivots > 9) pivots = 9;
        out->num_pivots = (uint8_t) pivots;
        for (int i = 0; i < 9; i++)
            out->pivots[i] = cf[i];
        for (int i = 0; i < 8; i++) {
            out->method[i] = (uint8_t) (ci[1 + i] ? 1 : 0);
            int order = ci[9 + i];
            if (order < 0) order = 0;
            if (order > 3) order = 3;
            out->mmr_order[i] = (uint8_t) order;
            for (int k = 0; k < 3; k++)
                out->poly_coeffs[i][k] = cf[9 + i * 3 + k];
            out->mmr_constant[i] = cf[33 + i];
            for (int j = 0; j < 3; j++) {
                for (int k = 0; k < 7; k++)
                    out->mmr_coeffs[i][j][k] = cf[41 + i * 21 + j * 7 + k];
            }
        }
    }
}

static int fill_planes(const NuvioPlaceboInput *in, struct pl_plane_data data[3], struct pl_bit_encoding *bits)
{
    memset(data, 0, sizeof(struct pl_plane_data) * 3);
    const int chromaWidth = (in->width + 1) / 2;
    const int chromaHeight = (in->height + 1) / 2;
    switch (in->layout) {
    case NUVIO_PL_LAYOUT_NV12:
    case NUVIO_PL_LAYOUT_P010: {
        const int bytes = in->layout == NUVIO_PL_LAYOUT_P010 ? 2 : 1;
        data[0].type = PL_FMT_UNORM;
        data[0].width = in->width;
        data[0].height = in->height;
        data[0].component_size[0] = 8 * bytes;
        data[0].component_map[0] = 0;
        data[0].pixel_stride = (size_t) bytes;
        data[0].row_stride = (size_t) in->stride0;
        data[0].pixels = in->plane0;

        data[1].type = PL_FMT_UNORM;
        data[1].width = chromaWidth;
        data[1].height = chromaHeight;
        data[1].component_size[0] = 8 * bytes;
        data[1].component_size[1] = 8 * bytes;
        data[1].component_map[0] = 1;
        data[1].component_map[1] = 2;
        data[1].pixel_stride = (size_t) (2 * bytes);
        data[1].row_stride = (size_t) in->stride1;
        data[1].pixels = in->plane1;

        if (bytes == 2) {
            bits->sample_depth = 16;
            bits->color_depth = 10;
            bits->bit_shift = 6;
        } else {
            bits->sample_depth = 8;
            bits->color_depth = 8;
            bits->bit_shift = 0;
        }
        return 2;
    }
    case NUVIO_PL_LAYOUT_YUV420P:
    case NUVIO_PL_LAYOUT_YUV420P10: {
        const int bytes = in->layout == NUVIO_PL_LAYOUT_YUV420P10 ? 2 : 1;
        const void *pixels[3] = {in->plane0, in->plane1, in->plane2};
        const int strides[3] = {in->stride0, in->stride1, in->stride2};
        for (int i = 0; i < 3; i++) {
            data[i].type = PL_FMT_UNORM;
            data[i].width = i == 0 ? in->width : chromaWidth;
            data[i].height = i == 0 ? in->height : chromaHeight;
            data[i].component_size[0] = 8 * bytes;
            data[i].component_map[0] = i;
            data[i].pixel_stride = (size_t) bytes;
            data[i].row_stride = (size_t) strides[i];
            data[i].pixels = pixels[i];
        }
        bits->sample_depth = 8 * bytes;
        bits->color_depth = bytes == 2 ? 10 : 8;
        bits->bit_shift = 0;
        return 3;
    }
    default:
        return 0;
    }
}

int nuvio_placebo_render(
    const NuvioPlaceboInput *in,
    int outWidth,
    int outHeight,
    uint8_t *out,
    NuvioPlaceboTimings *timings,
    char *error,
    size_t errorSize)
{
    NuvioPlaceboTimings local;
    if (!timings)
        timings = &local;
    memset(timings, 0, sizeof(*timings));
    if (error && errorSize)
        error[0] = '\0';
    char scratch[8];
    if (!error || !errorSize) {
        error = scratch;
        errorSize = sizeof(scratch);
    }
    if (!in || !out || outWidth <= 0 || outHeight <= 0 || in->width <= 0 || in->height <= 0) {
        snprintf(error, errorSize, "nothing to draw");
        return 0;
    }

    pthread_mutex_lock(&g_lock);
    const double started = now_ms();
    const int created = g_renderer == NULL;
    const int ready = ensure_started_locked(error, errorSize);
    if (ready != 1) {
        pthread_mutex_unlock(&g_lock);
        return ready;
    }
    if (created) {
        timings->created = 1;
        timings->setupMs = now_ms() - started;
    }
    pl_gpu gpu = g_vulkan->gpu;

    struct pl_plane_data data[3];
    struct pl_bit_encoding bits = {0};
    const int planeCount = fill_planes(in, data, &bits);
    if (planeCount == 0) {
        snprintf(error, errorSize, "unusual pixel layout %d", in->layout);
        pthread_mutex_unlock(&g_lock);
        return 0;
    }

    struct pl_frame image;
    memset(&image, 0, sizeof(image));
    image.num_planes = planeCount;
    double phase = now_ms();
    for (int i = 0; i < planeCount; i++) {
        if (!pl_upload_plane(gpu, &image.planes[i], &g_plane_textures[i], &data[i])) {
            snprintf(error, errorSize, "couldn't send picture plane %d to the graphics chip", i);
            pthread_mutex_unlock(&g_lock);
            return 0;
        }
    }
    timings->uploadMs = now_ms() - phase;

    image.repr.sys = map_system(in->system);
    image.repr.levels = map_levels(in->levels);
    image.repr.alpha = PL_ALPHA_NONE;
    image.repr.bits = bits;
    image.color.primaries = map_primaries(in->primaries);
    image.color.transfer = map_transfer(in->transfer);
    image.color.hdr.min_luma = in->minLuma;
    image.color.hdr.max_luma = in->maxLuma;
    image.color.hdr.max_cll = in->maxCll;
    image.color.hdr.max_fall = in->maxFall;
    if (in->masteringPrimaries) {
        const float *p = in->masteringPrimaries;
        image.color.hdr.prim.red.x = p[0];
        image.color.hdr.prim.red.y = p[1];
        image.color.hdr.prim.green.x = p[2];
        image.color.hdr.prim.green.y = p[3];
        image.color.hdr.prim.blue.x = p[4];
        image.color.hdr.prim.blue.y = p[5];
        image.color.hdr.prim.white.x = p[6];
        image.color.hdr.prim.white.y = p[7];
    }
    // Same as libplacebo does for the player (pl_map_avdovi_metadata): Dolby's reshaping, BT.2020 + PQ,
    // and the film's brightness range from Dolby's data.
    if (in->hasDovi && in->doviFloats && in->doviInts) {
        fill_dovi(&g_dovi, in->doviFloats, in->doviInts);
        image.repr.sys = PL_COLOR_SYSTEM_DOLBYVISION;
        image.repr.dovi = &g_dovi;
        image.color.primaries = PL_COLOR_PRIM_BT_2020;
        image.color.transfer = PL_COLOR_TRC_PQ;
        image.color.hdr.min_luma = pl_hdr_rescale(PL_HDR_PQ, PL_HDR_NITS, in->doviSourceMinPq / 4095.0f);
        image.color.hdr.max_luma = pl_hdr_rescale(PL_HDR_PQ, PL_HDR_NITS, in->doviSourceMaxPq / 4095.0f);
    }
    if (in->rpu && in->rpuSize > 0)
        pl_hdr_metadata_from_dovi_rpu(&image.color.hdr, in->rpu, in->rpuSize);
    int chroma = in->chromaLocation;
    if (chroma < 0 || chroma > 6)
        chroma = 0;
    pl_frame_set_chroma_location(&image, (enum pl_chroma_location) chroma);

    struct pl_tex_params targetParams;
    memset(&targetParams, 0, sizeof(targetParams));
    targetParams.w = outWidth;
    targetParams.h = outHeight;
    targetParams.format = pl_find_named_fmt(gpu, "rgba8");
    targetParams.renderable = true;
    targetParams.host_readable = true;
    if (!targetParams.format || !pl_tex_recreate(gpu, &g_target, &targetParams)) {
        snprintf(error, errorSize, "couldn't make a %dx%d picture on the graphics chip", outWidth, outHeight);
        pthread_mutex_unlock(&g_lock);
        return 0;
    }

    struct pl_frame target;
    memset(&target, 0, sizeof(target));
    target.num_planes = 1;
    target.planes[0].texture = g_target;
    target.planes[0].components = 4;
    target.planes[0].component_mapping[0] = 0;
    target.planes[0].component_mapping[1] = 1;
    target.planes[0].component_mapping[2] = 2;
    target.planes[0].component_mapping[3] = 3;
    target.repr = pl_color_repr_rgb;
    target.color = pl_color_space_srgb;

    // The player's defaults (mpv gpu-next: tone mapping auto, gamut mapping perceptual, peak
    // detection on), except peak detection doesn't average over earlier frames: these pictures are
    // from all over the film, not one after another.
    struct pl_peak_detect_params peak = pl_peak_detect_default_params;
    peak.smoothing_period = 0.0f;
    peak.allow_delayed = false;
    struct pl_render_params params = pl_render_default_params;
    params.peak_detect_params = &peak;
    params.deband_params = NULL;

    pl_renderer_flush_cache(g_renderer);
    phase = now_ms();
    if (!pl_render_image(g_renderer, &image, &target, &params)) {
        snprintf(error, errorSize, "libplacebo couldn't draw the picture");
        pthread_mutex_unlock(&g_lock);
        return 0;
    }
    timings->renderMs = now_ms() - phase;

    phase = now_ms();
    const bool downloaded = pl_tex_download(gpu, pl_tex_transfer_params(
        .tex = g_target,
        .row_pitch = (size_t) outWidth * 4,
        .ptr = out,
    ));
    timings->downloadMs = now_ms() - phase;
    if (!downloaded) {
        snprintf(error, errorSize, "couldn't read the picture back from the graphics chip");
        pthread_mutex_unlock(&g_lock);
        return 0;
    }
    pthread_mutex_unlock(&g_lock);
    return 1;
}

void nuvio_placebo_describe(char *out, size_t size)
{
    if (!out || !size)
        return;
    pthread_mutex_lock(&g_lock);
    if (!g_vulkan) {
        snprintf(out, size, "not started");
    } else {
        const uint32_t api = g_vulkan->api_version;
        pl_gpu gpu = g_vulkan->gpu;
        snprintf(out, size, "Vulkan %u.%u.%u via MoltenVK, GLSL %d, compute %s, saved colour programs %d (%zu KB)",
                 VK_API_VERSION_MAJOR(api), VK_API_VERSION_MINOR(api), VK_API_VERSION_PATCH(api),
                 gpu->glsl.version, gpu->glsl.compute ? "yes" : "no",
                 g_cache ? pl_cache_objects(g_cache) : 0,
                 g_cache ? pl_cache_size(g_cache) / 1024 : (size_t) 0);
    }
    pthread_mutex_unlock(&g_lock);
}

void nuvio_placebo_shutdown(void)
{
    pthread_mutex_lock(&g_lock);
    destroy_locked();
    pthread_mutex_unlock(&g_lock);
}
