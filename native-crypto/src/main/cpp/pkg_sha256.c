#include "pkg_crypto_internal.h"

#include <string.h>

#define ROTR(x, n) (((x) >> (n)) | ((x) << (32 - (n))))

#define SIGMA0(x) (ROTR((x), 2) ^ ROTR((x), 13) ^ ROTR((x), 22))
#define SIGMA1(x) (ROTR((x), 6) ^ ROTR((x), 11) ^ ROTR((x), 25))
#define sigma0(x) (ROTR((x), 7) ^ ROTR((x), 18) ^ ((x) >> 3))
#define sigma1(x) (ROTR((x), 17) ^ ROTR((x), 19) ^ ((x) >> 10))

#define CH(x, y, z) ((z) ^ ((x) & ((y) ^ (z))))
#define MAJ(x, y, z) (((x) & (y)) | ((z) & ((x) | (y))))

#if defined(__clang__)
#define PKG_UNROLL16 _Pragma("clang loop unroll(full)")
#elif defined(__GNUC__)
#define PKG_UNROLL16 _Pragma("GCC unroll 16")
#else
#define PKG_UNROLL16
#endif

const uint32_t pkg_sha256_k[64] = {
    0x428a2f98U, 0x71374491U, 0xb5c0fbcfU, 0xe9b5dba5U, 0x3956c25bU, 0x59f111f1U, 0x923f82a4U, 0xab1c5ed5U,
    0xd807aa98U, 0x12835b01U, 0x243185beU, 0x550c7dc3U, 0x72be5d74U, 0x80deb1feU, 0x9bdc06a7U, 0xc19bf174U,
    0xe49b69c1U, 0xefbe4786U, 0x0fc19dc6U, 0x240ca1ccU, 0x2de92c6fU, 0x4a7484aaU, 0x5cb0a9dcU, 0x76f988daU,
    0x983e5152U, 0xa831c66dU, 0xb00327c8U, 0xbf597fc7U, 0xc6e00bf3U, 0xd5a79147U, 0x06ca6351U, 0x14292967U,
    0x27b70a85U, 0x2e1b2138U, 0x4d2c6dfcU, 0x53380d13U, 0x650a7354U, 0x766a0abbU, 0x81c2c92eU, 0x92722c85U,
    0xa2bfe8a1U, 0xa81a664bU, 0xc24b8b70U, 0xc76c51a3U, 0xd192e819U, 0xd6990624U, 0xf40e3585U, 0x106aa070U,
    0x19a4c116U, 0x1e376c08U, 0x2748774cU, 0x34b0bcb5U, 0x391c0cb3U, 0x4ed8aa4aU, 0x5b9cca4fU, 0x682e6ff3U,
    0x748f82eeU, 0x78a5636fU, 0x84c87814U, 0x8cc70208U, 0x90befffaU, 0xa4506cebU, 0xbef9a3f7U, 0xc67178f2U,
};

#define SHA256_ROUND(a, b, c, d, e, f, g, h, k, wi) do { \
    const uint32_t t1 = (h) + SIGMA1(e) + CH((e), (f), (g)) + (k) + (wi); \
    const uint32_t t2 = SIGMA0(a) + MAJ((a), (b), (c)); \
    (d) += t1; \
    (h) = t1 + t2; \
} while (0)

void pkg_portable_sha256_blocks(uint32_t h[8], const uint8_t *data, size_t blocks)
{
    uint32_t w[16];
    while (blocks-- > 0) {
        PKG_UNROLL16
        for (unsigned i = 0; i < 16; ++i) {
            w[i] = pkg_load_be32(data + 4 * i);
        }
        uint32_t a = h[0], b = h[1], c = h[2], d = h[3];
        uint32_t e = h[4], f = h[5], g = h[6], hh = h[7];

        for (unsigned base = 0; base < 16; base += 8) {
            SHA256_ROUND(a, b, c, d, e, f, g, hh, pkg_sha256_k[base + 0], w[base + 0]);
            SHA256_ROUND(hh, a, b, c, d, e, f, g, pkg_sha256_k[base + 1], w[base + 1]);
            SHA256_ROUND(g, hh, a, b, c, d, e, f, pkg_sha256_k[base + 2], w[base + 2]);
            SHA256_ROUND(f, g, hh, a, b, c, d, e, pkg_sha256_k[base + 3], w[base + 3]);
            SHA256_ROUND(e, f, g, hh, a, b, c, d, pkg_sha256_k[base + 4], w[base + 4]);
            SHA256_ROUND(d, e, f, g, hh, a, b, c, pkg_sha256_k[base + 5], w[base + 5]);
            SHA256_ROUND(c, d, e, f, g, hh, a, b, pkg_sha256_k[base + 6], w[base + 6]);
            SHA256_ROUND(b, c, d, e, f, g, hh, a, pkg_sha256_k[base + 7], w[base + 7]);
        }

        for (unsigned base = 16; base < 64; base += 8) {
            for (unsigned j = 0; j < 8; ++j) {
                const unsigned idx = (base + j) & 15U;
                w[idx] = sigma1(w[(idx + 14U) & 15U]) + w[(idx + 9U) & 15U] +
                         sigma0(w[(idx + 1U) & 15U]) + w[idx];
            }
            SHA256_ROUND(a, b, c, d, e, f, g, hh, pkg_sha256_k[base + 0], w[(base + 0) & 15U]);
            SHA256_ROUND(hh, a, b, c, d, e, f, g, pkg_sha256_k[base + 1], w[(base + 1) & 15U]);
            SHA256_ROUND(g, hh, a, b, c, d, e, f, pkg_sha256_k[base + 2], w[(base + 2) & 15U]);
            SHA256_ROUND(f, g, hh, a, b, c, d, e, pkg_sha256_k[base + 3], w[(base + 3) & 15U]);
            SHA256_ROUND(e, f, g, hh, a, b, c, d, pkg_sha256_k[base + 4], w[(base + 4) & 15U]);
            SHA256_ROUND(d, e, f, g, hh, a, b, c, pkg_sha256_k[base + 5], w[(base + 5) & 15U]);
            SHA256_ROUND(c, d, e, f, g, hh, a, b, pkg_sha256_k[base + 6], w[(base + 6) & 15U]);
            SHA256_ROUND(b, c, d, e, f, g, hh, a, pkg_sha256_k[base + 7], w[(base + 7) & 15U]);
        }

        h[0] += a;
        h[1] += b;
        h[2] += c;
        h[3] += d;
        h[4] += e;
        h[5] += f;
        h[6] += g;
        h[7] += hh;
        data += 64;
    }
}

static void sha256_blocks(uint32_t h[8], const uint8_t *data, size_t blocks)
{
#if defined(PKG_HAVE_ARM64_UNIT)
    if (pkg_use_hw_sha2()) {
        pkg_arm64_sha256_blocks(h, data, blocks);
        return;
    }
#endif
    pkg_portable_sha256_blocks(h, data, blocks);
}

/* ------------------------------------------------------------------ Streaming */

void pkg_sha256_init(pkg_sha256_ctx *ctx)
{
    ctx->h[0] = PKG_SHA256_IV0;
    ctx->h[1] = PKG_SHA256_IV1;
    ctx->h[2] = PKG_SHA256_IV2;
    ctx->h[3] = PKG_SHA256_IV3;
    ctx->h[4] = PKG_SHA256_IV4;
    ctx->h[5] = PKG_SHA256_IV5;
    ctx->h[6] = PKG_SHA256_IV6;
    ctx->h[7] = PKG_SHA256_IV7;
    ctx->buffered = 0;
    ctx->total = 0;
    memset(ctx->buffer, 0, sizeof(ctx->buffer));
}

void pkg_sha256_update(pkg_sha256_ctx *ctx, const uint8_t *data, size_t length)
{
    if (length == 0) {
        return;
    }
    ctx->total += length;
    if (ctx->buffered != 0) {
        size_t count = 64 - ctx->buffered;
        if (count > length) {
            count = length;
        }
        memcpy(ctx->buffer + ctx->buffered, data, count);
        ctx->buffered += (uint32_t)count;
        data += count;
        length -= count;
        if (ctx->buffered < 64) {
            return;
        }
        sha256_blocks(ctx->h, ctx->buffer, 1);
        ctx->buffered = 0;
    }
    const size_t blocks = length / 64;
    if (blocks > 0) {
        sha256_blocks(ctx->h, data, blocks);
        data += blocks * 64;
        length -= blocks * 64;
    }
    if (length != 0) {
        memcpy(ctx->buffer, data, length);
        ctx->buffered = (uint32_t)length;
    }
}

static void sha256_finish(pkg_sha256_ctx *ctx, uint8_t digest[32])
{
    const uint64_t bits = ctx->total * 8;
    uint32_t used = ctx->buffered;
    ctx->buffer[used++] = 0x80;
    if (used > 56) {
        memset(ctx->buffer + used, 0, 64 - used);
        sha256_blocks(ctx->h, ctx->buffer, 1);
        used = 0;
    }
    memset(ctx->buffer + used, 0, 56 - used);
    pkg_store_be64(ctx->buffer + 56, bits);
    sha256_blocks(ctx->h, ctx->buffer, 1);
    for (unsigned i = 0; i < 8; ++i) {
        pkg_store_be32(digest + 4 * i, ctx->h[i]);
    }
}

void pkg_sha256_snapshot(const pkg_sha256_ctx *ctx, uint8_t digest[32])
{
    pkg_sha256_ctx copy = *ctx;
    sha256_finish(&copy, digest);
}

void pkg_sha256_final(pkg_sha256_ctx *ctx, uint8_t digest[32])
{
    sha256_finish(ctx, digest);
    pkg_sha256_init(ctx);
}

void pkg_sha256(const uint8_t *data, size_t length, uint8_t digest[32])
{
    pkg_sha256_ctx ctx;
    pkg_sha256_init(&ctx);
    pkg_sha256_update(&ctx, data, length);
    sha256_finish(&ctx, digest);
}
