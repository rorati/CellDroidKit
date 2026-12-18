#include "pkg_crypto_internal.h"
#include "pkg_aes_tables.h"

#include <string.h>

/* ------------------------------------------------------------------ Agenda de chaves */

static uint8_t multiply_by_x(uint8_t byte)
{
    return (uint8_t)((byte << 1) ^ (0x1b & -(byte >> 7)));
}

void pkg_aes128_expand(const uint8_t key[16], pkg_aes128_key *schedule)
{
    uint8_t *round_keys = schedule->rk_bytes;
    memcpy(round_keys, key, 16);
    uint8_t round_constant = 1;
    for (unsigned i = 16; i < 176; i += 4) {
        const uint8_t *previous = round_keys + i - 4;
        uint8_t word[4] = {previous[0], previous[1], previous[2], previous[3]};
        if (i % 16 == 0) {
            word[0] = aes_sbox[previous[1]] ^ round_constant;
            word[1] = aes_sbox[previous[2]];
            word[2] = aes_sbox[previous[3]];
            word[3] = aes_sbox[previous[0]];
            round_constant = multiply_by_x(round_constant);
        }
        for (unsigned j = 0; j < 4; ++j) {
            round_keys[i + j] = round_keys[i - 16 + j] ^ word[j];
        }
    }
    for (unsigned i = 0; i < 44; ++i) {
        schedule->rk[i] = pkg_load_be32(round_keys + 4 * i);
    }
}

/* ------------------------------------------------------------------ Bloco com tabelas T */

#define AES_ROUND(t0, t1, t2, t3, s0, s1, s2, s3, k) do { \
    t0 = aes_te0[s0 >> 24] ^ aes_te1[(s1 >> 16) & 0xff] ^ aes_te2[(s2 >> 8) & 0xff] ^ aes_te3[s3 & 0xff] ^ (k)[0]; \
    t1 = aes_te0[s1 >> 24] ^ aes_te1[(s2 >> 16) & 0xff] ^ aes_te2[(s3 >> 8) & 0xff] ^ aes_te3[s0 & 0xff] ^ (k)[1]; \
    t2 = aes_te0[s2 >> 24] ^ aes_te1[(s3 >> 16) & 0xff] ^ aes_te2[(s0 >> 8) & 0xff] ^ aes_te3[s1 & 0xff] ^ (k)[2]; \
    t3 = aes_te0[s3 >> 24] ^ aes_te1[(s0 >> 16) & 0xff] ^ aes_te2[(s1 >> 8) & 0xff] ^ aes_te3[s2 & 0xff] ^ (k)[3]; \
} while (0)

#define AES_FINAL(s0, s1, s2, s3, k) ( \
    ((uint32_t)aes_sbox[s0 >> 24] << 24 | (uint32_t)aes_sbox[(s1 >> 16) & 0xff] << 16 | \
     (uint32_t)aes_sbox[(s2 >> 8) & 0xff] << 8 | aes_sbox[s3 & 0xff]) ^ (k))

/* Cifra o bloco representado por quatro palavras big-endian (colunas do estado). */
static inline void encrypt_words(const uint32_t rk[44], uint32_t s[4])
{
    uint32_t s0 = s[0] ^ rk[0], s1 = s[1] ^ rk[1], s2 = s[2] ^ rk[2], s3 = s[3] ^ rk[3];
    uint32_t t0, t1, t2, t3;
    AES_ROUND(t0, t1, t2, t3, s0, s1, s2, s3, rk + 4);
    AES_ROUND(s0, s1, s2, s3, t0, t1, t2, t3, rk + 8);
    AES_ROUND(t0, t1, t2, t3, s0, s1, s2, s3, rk + 12);
    AES_ROUND(s0, s1, s2, s3, t0, t1, t2, t3, rk + 16);
    AES_ROUND(t0, t1, t2, t3, s0, s1, s2, s3, rk + 20);
    AES_ROUND(s0, s1, s2, s3, t0, t1, t2, t3, rk + 24);
    AES_ROUND(t0, t1, t2, t3, s0, s1, s2, s3, rk + 28);
    AES_ROUND(s0, s1, s2, s3, t0, t1, t2, t3, rk + 32);
    AES_ROUND(t0, t1, t2, t3, s0, s1, s2, s3, rk + 36);
    s[0] = AES_FINAL(t0, t1, t2, t3, rk[40]);
    s[1] = AES_FINAL(t1, t2, t3, t0, rk[41]);
    s[2] = AES_FINAL(t2, t3, t0, t1, rk[42]);
    s[3] = AES_FINAL(t3, t0, t1, t2, rk[43]);
}

void pkg_portable_aes128_encrypt(const uint32_t rk[44], const uint8_t in[16], uint8_t out[16])
{
    uint32_t s[4] = {pkg_load_be32(in), pkg_load_be32(in + 4), pkg_load_be32(in + 8), pkg_load_be32(in + 12)};
    encrypt_words(rk, s);
    for (unsigned i = 0; i < 4; ++i) {
        pkg_store_be32(out + 4 * i, s[i]);
    }
}

void pkg_portable_aes128_ctr(const uint32_t rk[44], uint8_t counter[16], uint8_t *data, size_t length)
{
    uint32_t c0 = pkg_load_be32(counter), c1 = pkg_load_be32(counter + 4);
    uint32_t c2 = pkg_load_be32(counter + 8), c3 = pkg_load_be32(counter + 12);
    while (length > 0) {
        uint32_t s[4] = {c0, c1, c2, c3};
        encrypt_words(rk, s);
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
        if (++c3 == 0 && ++c2 == 0 && ++c1 == 0) {
            ++c0;
        }
    }
    pkg_store_be32(counter, c0);
    pkg_store_be32(counter + 4, c1);
    pkg_store_be32(counter + 8, c2);
    pkg_store_be32(counter + 12, c3);
}

#define AES_INV_ROUND(t0, t1, t2, t3, s0, s1, s2, s3, dk) do { \
    t0 = aes_td0[s0 >> 24] ^ aes_td1[(s3 >> 16) & 0xff] ^ aes_td2[(s2 >> 8) & 0xff] ^ aes_td3[s1 & 0xff] ^ (dk)[0]; \
    t1 = aes_td0[s1 >> 24] ^ aes_td1[(s0 >> 16) & 0xff] ^ aes_td2[(s3 >> 8) & 0xff] ^ aes_td3[s2 & 0xff] ^ (dk)[1]; \
    t2 = aes_td0[s2 >> 24] ^ aes_td1[(s1 >> 16) & 0xff] ^ aes_td2[(s0 >> 8) & 0xff] ^ aes_td3[s3 & 0xff] ^ (dk)[2]; \
    t3 = aes_td0[s3 >> 24] ^ aes_td1[(s2 >> 16) & 0xff] ^ aes_td2[(s1 >> 8) & 0xff] ^ aes_td3[s0 & 0xff] ^ (dk)[3]; \
} while (0)

#define AES_INV_FINAL(s0, s1, s2, s3, k) ( \
    ((uint32_t)aes_inv_sbox[s0 >> 24] << 24 | (uint32_t)aes_inv_sbox[(s3 >> 16) & 0xff] << 16 | \
     (uint32_t)aes_inv_sbox[(s2 >> 8) & 0xff] << 8 | aes_inv_sbox[s1 & 0xff]) ^ (k))

static void derive_decrypt_rk(const uint32_t ek[44], uint32_t dk[44])
{
    for (unsigned i = 0; i < 4; ++i) {
        dk[i] = ek[40 + i];
        dk[40 + i] = ek[i];
    }
    for (unsigned r = 1; r < 10; ++r) {
        for (unsigned c = 0; c < 4; ++c) {
            const uint32_t w = ek[4 * (10 - r) + c];
            dk[4 * r + c] = aes_td0[aes_sbox[w >> 24]] ^
                            aes_td1[aes_sbox[(w >> 16) & 0xff]] ^
                            aes_td2[aes_sbox[(w >> 8) & 0xff]] ^
                            aes_td3[aes_sbox[w & 0xff]];
        }
    }
}

static inline void decrypt_words(const uint32_t dk[44], uint32_t s[4])
{
    uint32_t s0 = s[0] ^ dk[0], s1 = s[1] ^ dk[1], s2 = s[2] ^ dk[2], s3 = s[3] ^ dk[3];
    uint32_t t0, t1, t2, t3;
    AES_INV_ROUND(t0, t1, t2, t3, s0, s1, s2, s3, dk + 4);
    AES_INV_ROUND(s0, s1, s2, s3, t0, t1, t2, t3, dk + 8);
    AES_INV_ROUND(t0, t1, t2, t3, s0, s1, s2, s3, dk + 12);
    AES_INV_ROUND(s0, s1, s2, s3, t0, t1, t2, t3, dk + 16);
    AES_INV_ROUND(t0, t1, t2, t3, s0, s1, s2, s3, dk + 20);
    AES_INV_ROUND(s0, s1, s2, s3, t0, t1, t2, t3, dk + 24);
    AES_INV_ROUND(t0, t1, t2, t3, s0, s1, s2, s3, dk + 28);
    AES_INV_ROUND(s0, s1, s2, s3, t0, t1, t2, t3, dk + 32);
    AES_INV_ROUND(t0, t1, t2, t3, s0, s1, s2, s3, dk + 36);
    s[0] = AES_INV_FINAL(t0, t1, t2, t3, dk[40]);
    s[1] = AES_INV_FINAL(t1, t2, t3, t0, dk[41]);
    s[2] = AES_INV_FINAL(t2, t3, t0, t1, dk[42]);
    s[3] = AES_INV_FINAL(t3, t0, t1, t2, dk[43]);
}

void pkg_portable_aes128_cbc_encrypt(const uint32_t rk[44], const uint8_t iv[16], uint8_t *data, size_t blocks)
{
    uint32_t s[4] = {pkg_load_be32(iv), pkg_load_be32(iv + 4), pkg_load_be32(iv + 8), pkg_load_be32(iv + 12)};
    while (blocks-- > 0) {
        for (unsigned i = 0; i < 4; ++i) {
            s[i] ^= pkg_load_be32(data + 4 * i);
        }
        encrypt_words(rk, s);
        for (unsigned i = 0; i < 4; ++i) {
            pkg_store_be32(data + 4 * i, s[i]);
        }
        data += 16;
    }
}

void pkg_portable_aes128_cbc_decrypt(const uint32_t ek[44], const uint8_t iv[16], uint8_t *data, size_t blocks)
{
    uint32_t dk[44];
    derive_decrypt_rk(ek, dk);
    uint32_t p0 = pkg_load_be32(iv), p1 = pkg_load_be32(iv + 4);
    uint32_t p2 = pkg_load_be32(iv + 8), p3 = pkg_load_be32(iv + 12);
    while (blocks-- > 0) {
        const uint32_t c0 = pkg_load_be32(data), c1 = pkg_load_be32(data + 4);
        const uint32_t c2 = pkg_load_be32(data + 8), c3 = pkg_load_be32(data + 12);
        uint32_t s[4] = {c0, c1, c2, c3};
        decrypt_words(dk, s);
        pkg_store_be32(data, s[0] ^ p0);
        pkg_store_be32(data + 4, s[1] ^ p1);
        pkg_store_be32(data + 8, s[2] ^ p2);
        pkg_store_be32(data + 12, s[3] ^ p3);
        p0 = c0;
        p1 = c1;
        p2 = c2;
        p3 = c3;
        data += 16;
    }
}

void pkg_portable_aes128_cbcmac(const uint32_t rk[44], uint8_t state[16], const uint8_t *data, size_t blocks)
{
    uint32_t s[4] = {pkg_load_be32(state), pkg_load_be32(state + 4), pkg_load_be32(state + 8), pkg_load_be32(state + 12)};
    while (blocks-- > 0) {
        for (unsigned i = 0; i < 4; ++i) {
            s[i] ^= pkg_load_be32(data + 4 * i);
        }
        encrypt_words(rk, s);
        data += 16;
    }
    for (unsigned i = 0; i < 4; ++i) {
        pkg_store_be32(state + 4 * i, s[i]);
    }
}

/* ------------------------------------------------------------------ Despacho */

void pkg_aes128_encrypt(const pkg_aes128_key *schedule, const uint8_t in[16], uint8_t out[16])
{
#if defined(PKG_AES_FN)
    if (pkg_use_hw_aes()) {
        PKG_AES_FN(encrypt)(schedule->rk_bytes, in, out);
        return;
    }
#endif
    pkg_portable_aes128_encrypt(schedule->rk, in, out);
}

static void cbc_mac(const pkg_aes128_key *schedule, bool hw, uint8_t state[16],
                    const uint8_t *data, size_t blocks)
{
#if defined(PKG_AES_FN)
    if (hw) {
        PKG_AES_FN(cbcmac)(schedule->rk_bytes, state, data, blocks);
        return;
    }
#else
    (void)hw;
#endif
    pkg_portable_aes128_cbcmac(schedule->rk, state, data, blocks);
}

/* ------------------------------------------------------------------ AES-128-CTR */

static void add_counter(uint8_t counter[16], uint64_t addend)
{
    if (addend == 0) return;
    const uint64_t low = pkg_load_be64(counter + 8) + addend;
    pkg_store_be64(counter + 8, low);
    if (low < addend) pkg_store_be64(counter, pkg_load_be64(counter) + 1);
}

struct ctr_context {
    pkg_aes128_key key;
    uint8_t initial_counter[16];
    bool hw;
};

static void ctr_transform(const void *argument, size_t first_block,
                          uint8_t *data, size_t length)
{
    const struct ctr_context *context = argument;
    uint8_t counter[16];
    memcpy(counter, context->initial_counter, sizeof(counter));
    add_counter(counter, first_block);
#if defined(PKG_AES_FN)
    if (context->hw) {
        PKG_AES_FN(ctr)(context->key.rk_bytes, counter, data, length);
        return;
    }
#endif
    pkg_portable_aes128_ctr(context->key.rk, counter, data, length);
}

static void ctr_init(struct ctr_context *context, const uint8_t key[16], const uint8_t iv[16],
                     uint64_t start_block)
{
    pkg_aes128_expand(key, &context->key);
    memcpy(context->initial_counter, iv, sizeof(context->initial_counter));
    add_counter(context->initial_counter, start_block);
    context->hw = pkg_use_hw_aes();
}

void pkg_aes128_ctr_xor(const uint8_t key[16], const uint8_t iv[16],
                        uint64_t start_block, uint8_t *data, size_t length,
                        unsigned num_threads)
{
    if (length == 0) {
        return;
    }
    struct ctr_context context;
    ctr_init(&context, key, iv, start_block);
    pkg_transform_blocks(ctr_transform, &context, data, length, num_threads);
}

/* ------------------------------------------------------------------ AES-128-CBC por setor */

struct cbc_sector_context {
    pkg_aes128_key key;
    uint64_t start_lba;
    bool encrypt;
    bool hw;
};

static void cbc_sector_transform(const void *argument, size_t first_sector,
                                 uint8_t *data, size_t sector_count)
{
    const struct cbc_sector_context *ctx = argument;
    uint8_t iv[16] = {0};
    for (size_t s = 0; s < sector_count; ++s) {
        const uint64_t lba = ctx->start_lba + (uint64_t)first_sector + (uint64_t)s;
        pkg_store_be64(iv + 8, lba);
        uint8_t *sector = data + s * 2048;
#if defined(PKG_AES_FN)
        if (ctx->hw) {
            if (ctx->encrypt) {
                PKG_AES_FN(cbc_encrypt)(ctx->key.rk_bytes, iv, sector, 128);
            } else {
                PKG_AES_FN(cbc_decrypt)(ctx->key.rk_bytes, iv, sector, 128);
            }
            continue;
        }
#endif
        if (ctx->encrypt) {
            pkg_portable_aes128_cbc_encrypt(ctx->key.rk, iv, sector, 128);
        } else {
            pkg_portable_aes128_cbc_decrypt(ctx->key.rk, iv, sector, 128);
        }
    }
}

void pkg_aes128_cbc_sectors(const uint8_t key[16], uint64_t start_lba,
                            uint8_t *data, size_t sector_count, bool encrypt,
                            unsigned num_threads)
{
    if (sector_count == 0) {
        return;
    }
    struct cbc_sector_context context;
    pkg_aes128_expand(key, &context.key);
    context.start_lba = start_lba;
    context.encrypt = encrypt;
    context.hw = pkg_use_hw_aes();
    pkg_transform_sectors(cbc_sector_transform, &context, data, sector_count, num_threads);
}

/* ------------------------------------------------------------------ AES-128-CMAC (RFC 4493) */

static void double_cmac_subkey(const uint8_t in[16], uint8_t out[16])
{
    unsigned high_bit = in[0] >> 7;
    for (unsigned i = 0; i < 15; ++i) {
        out[i] = (uint8_t)((in[i] << 1) | (in[i + 1] >> 7));
    }
    out[15] = (uint8_t)((in[15] << 1) ^ (0x87 & (0U - high_bit)));
}

void pkg_cmac_init(pkg_cmac_ctx *ctx, const uint8_t key[16])
{
    uint8_t l[16] = {0};
    pkg_aes128_expand(key, &ctx->key);
    pkg_aes128_encrypt(&ctx->key, l, l);
    double_cmac_subkey(l, ctx->k1);
    double_cmac_subkey(ctx->k1, ctx->k2);
    memset(ctx->state, 0, sizeof(ctx->state));
    memset(ctx->pending, 0, sizeof(ctx->pending));
    ctx->pending_length = 0;
}

void pkg_cmac_update(pkg_cmac_ctx *ctx, const uint8_t *data, size_t length)
{
    if (length == 0) {
        return;
    }
    if (ctx->pending_length < 16) {
        size_t count = 16 - ctx->pending_length;
        if (count > length) {
            count = length;
        }
        memcpy(ctx->pending + ctx->pending_length, data, count);
        ctx->pending_length += (uint32_t)count;
        data += count;
        length -= count;
        if (length == 0) {
            return;
        }
    }
    /* O bloco pendente só é absorvido quando há mais dados: o último recebe K1/K2. */
    const bool hw = pkg_use_hw_aes();
    cbc_mac(&ctx->key, hw, ctx->state, ctx->pending, 1);
    const size_t blocks = (length - 1) / 16;
    if (blocks > 0) {
        cbc_mac(&ctx->key, hw, ctx->state, data, blocks);
        data += blocks * 16;
        length -= blocks * 16;
    }
    memcpy(ctx->pending, data, length);
    ctx->pending_length = (uint32_t)length;
}

void pkg_cmac_final(pkg_cmac_ctx *ctx, uint8_t mac[16])
{
    uint8_t last[16] = {0};
    if (ctx->pending_length == 16) {
        for (unsigned i = 0; i < 16; ++i) {
            last[i] = ctx->pending[i] ^ ctx->k1[i];
        }
    } else {
        memcpy(last, ctx->pending, ctx->pending_length);
        last[ctx->pending_length] = 0x80;
        for (unsigned i = 0; i < 16; ++i) {
            last[i] ^= ctx->k2[i];
        }
    }
    cbc_mac(&ctx->key, pkg_use_hw_aes(), ctx->state, last, 1);
    memcpy(mac, ctx->state, 16);
    /* Reinicia para reutilização com a mesma chave. */
    memset(ctx->state, 0, sizeof(ctx->state));
    memset(ctx->pending, 0, sizeof(ctx->pending));
    ctx->pending_length = 0;
}

void pkg_aes128_cmac(const uint8_t key[16], const uint8_t *data, size_t length,
                     uint8_t mac[16])
{
    pkg_cmac_ctx ctx;
    pkg_cmac_init(&ctx, key);
    if (length != 0) {
        pkg_cmac_update(&ctx, data, length);
    }
    pkg_cmac_final(&ctx, mac);
}

/* Cada tarefa reutiliza as duas agendas preparadas antes do despacho. */
struct stream_context {
    pkg_block_transform transform;
    union {
        struct ctr_context ctr;
        struct debug_context debug;
    } state;
};

static void stream_init(struct stream_context *ctx, const uint8_t key[16], const uint8_t *iv,
                        uint64_t start_block)
{
    if (iv) {
        ctx->transform = ctr_transform;
        ctr_init(&ctx->state.ctr, key, iv, start_block);
    } else {
        ctx->transform = pkg_debug_transform;
        pkg_debug_init(&ctx->state.debug, key, start_block);
    }
}

static void dual_transform(const void *argument, size_t first_block, uint8_t *data, size_t length)
{
    const struct stream_context *streams = argument;
    while (length) {
        /* Ambas as agendas já estão expandidas. A segunda passagem reutiliza o mesmo tile. */
        enum { tile_bytes = 16 * 1024 };
        const size_t tile = length < tile_bytes ? length : tile_bytes;
        for (unsigned i = 0; i < 2; ++i)
            streams[i].transform(&streams[i].state, first_block, data, tile);
        first_block += tile / 16;
        data += tile;
        length -= tile;
    }
}

void pkg_dual_xor_buffer(const uint8_t src_key_or_qa[16], const uint8_t *src_iv,
                         const uint8_t dst_key_or_qa[16], const uint8_t *dst_iv,
                         uint64_t start_block, uint8_t *data, size_t length,
                         unsigned num_threads)
{
    if (!length || ((src_iv == NULL) == (dst_iv == NULL) &&
                    !memcmp(src_key_or_qa, dst_key_or_qa, 16) &&
                    (!src_iv || !memcmp(src_iv, dst_iv, 16)))) return;

    struct stream_context streams[2];
    stream_init(&streams[0], src_key_or_qa, src_iv, start_block);
    stream_init(&streams[1], dst_key_or_qa, dst_iv, start_block);
    pkg_transform_blocks(dual_transform, streams, data, length, num_threads);
}
