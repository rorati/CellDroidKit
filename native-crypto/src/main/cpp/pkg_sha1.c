#include "pkg_crypto_internal.h"
#include "pkg_sha1_pad.h"

#include <string.h>

#define ROL(x, n) (((x) << (n)) | ((x) >> (32 - (n))))

#define SHA1_STEP(f, k, w) do { \
    const uint32_t next = ROL(a, 5) + (f) + e + (k) + (w); \
    e = d; \
    d = c; \
    c = ROL(b, 30); \
    b = a; \
    a = next; \
} while (0)

#define F_CH (d ^ (b & (c ^ d)))
#define F_PARITY (b ^ c ^ d)
#define F_MAJ ((b & c) | (d & (b | c)))

#if defined(__clang__)
#define PKG_UNROLL _Pragma("clang loop unroll(full)")
#elif defined(__GNUC__)
#define PKG_UNROLL _Pragma("GCC unroll 20")
#else
#define PKG_UNROLL
#endif

/*
 * Executa as rodadas [from, to) sobre a agenda completa `w`. Sempre chamada com limites
 * constantes: após o inline, cada laço é desenrolado por completo (sem desvios por rodada).
 */
static inline __attribute__((always_inline)) void sha1_rounds(uint32_t s[5], const uint32_t w[80],
                                                              const unsigned from, const unsigned to)
{
    uint32_t a = s[0], b = s[1], c = s[2], d = s[3], e = s[4];
    PKG_UNROLL
    for (unsigned i = from; i < (to < 20 ? to : 20); ++i) {
        SHA1_STEP(F_CH, 0x5a827999U, w[i]);
    }
    PKG_UNROLL
    for (unsigned i = from > 20 ? from : 20; i < (to < 40 ? to : 40); ++i) {
        SHA1_STEP(F_PARITY, 0x6ed9eba1U, w[i]);
    }
    PKG_UNROLL
    for (unsigned i = from > 40 ? from : 40; i < (to < 60 ? to : 60); ++i) {
        SHA1_STEP(F_MAJ, 0x8f1bbcdcU, w[i]);
    }
    PKG_UNROLL
    for (unsigned i = from > 60 ? from : 60; i < to; ++i) {
        SHA1_STEP(F_PARITY, 0xca62c1d6U, w[i]);
    }
    s[0] = a;
    s[1] = b;
    s[2] = c;
    s[3] = d;
    s[4] = e;
}

static inline void sha1_expand(uint32_t w[80], unsigned from)
{
    for (unsigned i = from; i < 80; ++i) {
        w[i] = ROL(w[i - 3] ^ w[i - 8] ^ w[i - 14] ^ w[i - 16], 1);
    }
}

void pkg_portable_sha1_blocks(uint32_t h[5], const uint8_t *data, size_t blocks)
{
    uint32_t w[80];
    while (blocks-- > 0) {
        for (unsigned i = 0; i < 16; ++i) {
            w[i] = pkg_load_be32(data + 4 * i);
        }
        sha1_expand(w, 16);
        uint32_t s[5] = {h[0], h[1], h[2], h[3], h[4]};
        sha1_rounds(s, w, 0, 80);
        for (unsigned i = 0; i < 5; ++i) {
            h[i] += s[i];
        }
        data += 64;
    }
}

static void sha1_blocks(uint32_t h[5], const uint8_t *data, size_t blocks)
{
#if defined(PKG_HAVE_ARM64_UNIT)
    if (pkg_use_hw_sha1()) {
        pkg_arm64_sha1_blocks(h, data, blocks);
        return;
    }
#endif
    pkg_portable_sha1_blocks(h, data, blocks);
}

/* ------------------------------------------------------------------ Streaming */

void pkg_sha1_init(pkg_sha1_ctx *ctx)
{
    ctx->h[0] = PKG_SHA1_IV0;
    ctx->h[1] = PKG_SHA1_IV1;
    ctx->h[2] = PKG_SHA1_IV2;
    ctx->h[3] = PKG_SHA1_IV3;
    ctx->h[4] = PKG_SHA1_IV4;
    ctx->buffered = 0;
    ctx->total = 0;
    memset(ctx->buffer, 0, sizeof(ctx->buffer));
}

void pkg_sha1_update(pkg_sha1_ctx *ctx, const uint8_t *data, size_t length)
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
        sha1_blocks(ctx->h, ctx->buffer, 1);
        ctx->buffered = 0;
    }
    const size_t blocks = length / 64;
    if (blocks > 0) {
        sha1_blocks(ctx->h, data, blocks);
        data += blocks * 64;
        length -= blocks * 64;
    }
    if (length != 0) {
        memcpy(ctx->buffer, data, length);
        ctx->buffered = (uint32_t)length;
    }
}

static void sha1_finish(pkg_sha1_ctx *ctx, uint8_t digest[20])
{
    const uint64_t bits = ctx->total * 8;
    uint32_t used = ctx->buffered;
    ctx->buffer[used++] = 0x80;
    if (used > 56) {
        memset(ctx->buffer + used, 0, 64 - used);
        sha1_blocks(ctx->h, ctx->buffer, 1);
        used = 0;
    }
    memset(ctx->buffer + used, 0, 56 - used);
    pkg_store_be64(ctx->buffer + 56, bits);
    sha1_blocks(ctx->h, ctx->buffer, 1);
    for (unsigned i = 0; i < 5; ++i) {
        pkg_store_be32(digest + 4 * i, ctx->h[i]);
    }
}

void pkg_sha1_snapshot(const pkg_sha1_ctx *ctx, uint8_t digest[20])
{
    pkg_sha1_ctx copy = *ctx;
    sha1_finish(&copy, digest);
}

void pkg_sha1_final(pkg_sha1_ctx *ctx, uint8_t digest[20])
{
    sha1_finish(ctx, digest);
    pkg_sha1_init(ctx);
}

void pkg_sha1(const uint8_t *data, size_t length, uint8_t digest[20])
{
    pkg_sha1_ctx ctx;
    pkg_sha1_init(&ctx);
    pkg_sha1_update(&ctx, data, length);
    sha1_finish(&ctx, digest);
}

/* ------------------------------------------------------------------ Keystream Debug */

void pkg_sha1_debug_prepare(const uint8_t qa[16], uint32_t words[16], uint32_t mid[5], uint32_t mid14[5])
{
    uint32_t w[80] = {0};
    w[0] = w[2] = pkg_load_be32(qa);
    w[1] = w[3] = pkg_load_be32(qa + 4);
    w[4] = w[6] = pkg_load_be32(qa + 8);
    w[5] = w[7] = pkg_load_be32(qa + 12);
    memcpy(words, w, 16 * sizeof(uint32_t));
    mid[0] = PKG_SHA1_IV0;
    mid[1] = PKG_SHA1_IV1;
    mid[2] = PKG_SHA1_IV2;
    mid[3] = PKG_SHA1_IV3;
    mid[4] = PKG_SHA1_IV4;
    /* As rodadas 0..11 leem somente as palavras 0..11, fixas durante toda a tarefa. */
    sha1_rounds(mid, w, 0, 12);
    memcpy(mid14, mid, 5 * sizeof(uint32_t));
    sha1_rounds(mid14, w, 12, 14);
}

/* Segundo bloco (padding fixo): agenda W+K pré-calculada em `sha1_pad_wk`. */
static inline void sha1_pad_rounds(uint32_t s[5])
{
    uint32_t a = s[0], b = s[1], c = s[2], d = s[3], e = s[4];
    PKG_UNROLL
    for (unsigned i = 0; i < 20; ++i) {
        SHA1_STEP(F_CH, 0U, sha1_pad_wk[i]);
    }
    PKG_UNROLL
    for (unsigned i = 20; i < 40; ++i) {
        SHA1_STEP(F_PARITY, 0U, sha1_pad_wk[i]);
    }
    PKG_UNROLL
    for (unsigned i = 40; i < 60; ++i) {
        SHA1_STEP(F_MAJ, 0U, sha1_pad_wk[i]);
    }
    PKG_UNROLL
    for (unsigned i = 60; i < 80; ++i) {
        SHA1_STEP(F_PARITY, 0U, sha1_pad_wk[i]);
    }
    s[0] += a;
    s[1] += b;
    s[2] += c;
    s[3] += d;
    s[4] += e;
}

void pkg_portable_debug_xor(const uint32_t words[16], const uint32_t mid14[5], uint64_t block,
                            uint8_t *data, size_t length)
{
    uint32_t w[80];
    memcpy(w, words, 16 * sizeof(uint32_t));
    while (length > 0) {
        w[14] = (uint32_t)(block >> 32);
        w[15] = (uint32_t)block;
        ++block;
        /* As palavras repetidas do digest se cancelam em W16 e W17. */
        w[16] = 0;
        w[17] = ROL(w[14], 1);
        sha1_expand(w, 18);

        uint32_t s[5] = {mid14[0], mid14[1], mid14[2], mid14[3], mid14[4]};
        sha1_rounds(s, w, 14, 80);
        s[0] += PKG_SHA1_IV0;
        s[1] += PKG_SHA1_IV1;
        s[2] += PKG_SHA1_IV2;
        s[3] += PKG_SHA1_IV3;
        s[4] += PKG_SHA1_IV4;
        sha1_pad_rounds(s);

        if (length >= 16) {
            for (unsigned i = 0; i < 4; ++i) {
                pkg_store_be32(data + 4 * i, pkg_load_be32(data + 4 * i) ^ s[i]);
            }
            data += 16;
            length -= 16;
        } else {
            uint8_t stream[16];
            for (unsigned i = 0; i < 4; ++i) {
                pkg_store_be32(stream + 4 * i, s[i]);
            }
            for (size_t i = 0; i < length; ++i) {
                data[i] ^= stream[i];
            }
            length = 0;
        }
    }
}

void pkg_debug_init(struct debug_context *context, const uint8_t qa[16], uint64_t start_block)
{
    context->start_block = start_block;
    pkg_sha1_debug_prepare(qa, context->words, context->mid, context->mid14);
    context->hw = pkg_use_hw_sha1();
    /* NEON só como ressalva: com SHA-1 de hardware ativo, o caminho ARMv8 tem prioridade. */
    context->neon = !context->hw && pkg_use_neon_debug();
}

void pkg_debug_transform(const void *argument, size_t first_block,
                            uint8_t *data, size_t length)
{
    const struct debug_context *context = argument;
    const uint64_t block = context->start_block + first_block;
#if defined(PKG_HAVE_ARM64_UNIT)
    if (context->hw) {
        pkg_arm64_debug_xor(context->words, context->mid, block, data, length);
        return;
    }
#endif
#if defined(PKG_HAVE_NEON_DEBUG)
    if (context->neon) {
        pkg_neon_debug_xor(context->words, context->mid14, block, data, length);
        return;
    }
#endif
    pkg_portable_debug_xor(context->words, context->mid14, block, data, length);
}

void pkg_debug_xor_buffer(const uint8_t qa[16], uint64_t start_block,
                          uint8_t *data, size_t length, unsigned num_threads)
{
    if (length == 0) {
        return;
    }
    struct debug_context context;
    pkg_debug_init(&context, qa, start_block);
    pkg_transform_blocks(pkg_debug_transform, &context, data, length, num_threads);
}
