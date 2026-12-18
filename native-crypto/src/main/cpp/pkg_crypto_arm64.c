/*
 * Rotinas ARMv8 Crypto (AES + SHA-1). Esta é a ÚNICA unidade compilada com
 * -march=armv8-a+crypto, e somente em arm64-v8a. Nenhuma função daqui é chamada sem que
 * pkg_cpu.c confirme HWCAP_AES/HWCAP_SHA1 via getauxval e o autoteste passe (evita SIGILL).
 */
#include "pkg_crypto_internal.h"

#if defined(PKG_HAVE_ARM64_UNIT)

#include "pkg_sha1_pad.h"

#include <arm_neon.h>

#if !defined(__ARM_FEATURE_AES) && !defined(__ARM_FEATURE_CRYPTO)
#error "pkg_crypto_arm64.c precisa ser compilado com -march=armv8-a+crypto"
#endif

/* ------------------------------------------------------------------ AES-128 */

static inline void load_round_keys(const uint8_t rk[176], uint8x16_t k[11])
{
    for (unsigned i = 0; i < 11; ++i) {
        k[i] = vld1q_u8(rk + 16 * i);
    }
}

/* vaeseq_u8(s, k) = SubBytes(ShiftRows(s ^ k)); vaesmcq_u8 = MixColumns. */
static inline uint8x16_t encrypt1(uint8x16_t b, const uint8x16_t k[11])
{
    b = vaesmcq_u8(vaeseq_u8(b, k[0]));
    b = vaesmcq_u8(vaeseq_u8(b, k[1]));
    b = vaesmcq_u8(vaeseq_u8(b, k[2]));
    b = vaesmcq_u8(vaeseq_u8(b, k[3]));
    b = vaesmcq_u8(vaeseq_u8(b, k[4]));
    b = vaesmcq_u8(vaeseq_u8(b, k[5]));
    b = vaesmcq_u8(vaeseq_u8(b, k[6]));
    b = vaesmcq_u8(vaeseq_u8(b, k[7]));
    b = vaesmcq_u8(vaeseq_u8(b, k[8]));
    return veorq_u8(vaeseq_u8(b, k[9]), k[10]);
}

#define AES_ROUND4(r) do { \
    b0 = vaesmcq_u8(vaeseq_u8(b0, k[r])); \
    b1 = vaesmcq_u8(vaeseq_u8(b1, k[r])); \
    b2 = vaesmcq_u8(vaeseq_u8(b2, k[r])); \
    b3 = vaesmcq_u8(vaeseq_u8(b3, k[r])); \
} while (0)

void pkg_arm64_aes128_encrypt(const uint8_t rk[176], const uint8_t in[16], uint8_t out[16])
{
    uint8x16_t k[11];
    load_round_keys(rk, k);
    vst1q_u8(out, encrypt1(vld1q_u8(in), k));
}

/* Contador de 128 bits (hi:lo) em bytes big-endian (arm64 Android é little-endian). */
static inline uint8x16_t counter_block(uint64_t hi, uint64_t lo)
{
    return vrev64q_u8(vreinterpretq_u8_u64(vcombine_u64(vcreate_u64(hi), vcreate_u64(lo))));
}

#define COUNTER_NEXT(hi, lo) do { if (++(lo) == 0) ++(hi); } while (0)

void pkg_arm64_aes128_ctr(const uint8_t rk[176], uint8_t counter[16], uint8_t *data, size_t length)
{
    uint8x16_t k[11];
    load_round_keys(rk, k);
    uint64_t hi = pkg_load_be64(counter), lo = pkg_load_be64(counter + 8);

    while (length >= 128) {
        if (length > 256) __builtin_prefetch(data + 256, 1, 0);
        uint8x16_t b0, b1, b2, b3, b4, b5, b6, b7;
        if (__builtin_expect(lo <= UINT64_MAX - 7, 1)) {
            const uint64x2_t base = {hi, lo};
            const uint64x2_t one = {0, 1}, two = {0, 2}, four = {0, 4};
            const uint64x2_t c1 = vaddq_u64(base, one);
            const uint64x2_t c2 = vaddq_u64(base, two);
            const uint64x2_t c3 = vaddq_u64(c1, two);
            b0 = vrev64q_u8(vreinterpretq_u8_u64(base));
            b1 = vrev64q_u8(vreinterpretq_u8_u64(c1));
            b2 = vrev64q_u8(vreinterpretq_u8_u64(c2));
            b3 = vrev64q_u8(vreinterpretq_u8_u64(c3));
            b4 = vrev64q_u8(vreinterpretq_u8_u64(vaddq_u64(base, four)));
            b5 = vrev64q_u8(vreinterpretq_u8_u64(vaddq_u64(c1, four)));
            b6 = vrev64q_u8(vreinterpretq_u8_u64(vaddq_u64(c2, four)));
            b7 = vrev64q_u8(vreinterpretq_u8_u64(vaddq_u64(c3, four)));
        } else {
            b0 = counter_block(hi, lo);
            b1 = counter_block(hi + (lo + 1 < lo), lo + 1);
            b2 = counter_block(hi + (lo + 2 < lo), lo + 2);
            b3 = counter_block(hi + (lo + 3 < lo), lo + 3);
            b4 = counter_block(hi + (lo + 4 < lo), lo + 4);
            b5 = counter_block(hi + (lo + 5 < lo), lo + 5);
            b6 = counter_block(hi + (lo + 6 < lo), lo + 6);
            b7 = counter_block(hi + (lo + 7 < lo), lo + 7);
        }
        /* Inclui o transporte logo após o oitavo bloco (lo inicial = 2^64 - 8). */
        lo += 8;
        hi += lo < 8;
        for (unsigned r = 0; r < 9; ++r) {
            AES_ROUND4(r);
            b4 = vaesmcq_u8(vaeseq_u8(b4, k[r]));
            b5 = vaesmcq_u8(vaeseq_u8(b5, k[r]));
            b6 = vaesmcq_u8(vaeseq_u8(b6, k[r]));
            b7 = vaesmcq_u8(vaeseq_u8(b7, k[r]));
        }
        b0 = veorq_u8(vaeseq_u8(b0, k[9]), k[10]);
        vst1q_u8(data + 0, veorq_u8(vld1q_u8(data + 0), b0));
        b1 = veorq_u8(vaeseq_u8(b1, k[9]), k[10]);
        vst1q_u8(data + 16, veorq_u8(vld1q_u8(data + 16), b1));
        b2 = veorq_u8(vaeseq_u8(b2, k[9]), k[10]);
        vst1q_u8(data + 32, veorq_u8(vld1q_u8(data + 32), b2));
        b3 = veorq_u8(vaeseq_u8(b3, k[9]), k[10]);
        vst1q_u8(data + 48, veorq_u8(vld1q_u8(data + 48), b3));
        b4 = veorq_u8(vaeseq_u8(b4, k[9]), k[10]);
        vst1q_u8(data + 64, veorq_u8(vld1q_u8(data + 64), b4));
        b5 = veorq_u8(vaeseq_u8(b5, k[9]), k[10]);
        vst1q_u8(data + 80, veorq_u8(vld1q_u8(data + 80), b5));
        b6 = veorq_u8(vaeseq_u8(b6, k[9]), k[10]);
        vst1q_u8(data + 96, veorq_u8(vld1q_u8(data + 96), b6));
        b7 = veorq_u8(vaeseq_u8(b7, k[9]), k[10]);
        vst1q_u8(data + 112, veorq_u8(vld1q_u8(data + 112), b7));
        data += 128;
        length -= 128;
    }
    if (length >= 64) {
        uint8x16_t b0 = counter_block(hi, lo);
        COUNTER_NEXT(hi, lo);
        uint8x16_t b1 = counter_block(hi, lo);
        COUNTER_NEXT(hi, lo);
        uint8x16_t b2 = counter_block(hi, lo);
        COUNTER_NEXT(hi, lo);
        uint8x16_t b3 = counter_block(hi, lo);
        COUNTER_NEXT(hi, lo);
        AES_ROUND4(0);
        AES_ROUND4(1);
        AES_ROUND4(2);
        AES_ROUND4(3);
        AES_ROUND4(4);
        AES_ROUND4(5);
        AES_ROUND4(6);
        AES_ROUND4(7);
        AES_ROUND4(8);
        b0 = veorq_u8(vaeseq_u8(b0, k[9]), k[10]);
        b1 = veorq_u8(vaeseq_u8(b1, k[9]), k[10]);
        b2 = veorq_u8(vaeseq_u8(b2, k[9]), k[10]);
        b3 = veorq_u8(vaeseq_u8(b3, k[9]), k[10]);
        vst1q_u8(data, veorq_u8(vld1q_u8(data), b0));
        vst1q_u8(data + 16, veorq_u8(vld1q_u8(data + 16), b1));
        vst1q_u8(data + 32, veorq_u8(vld1q_u8(data + 32), b2));
        vst1q_u8(data + 48, veorq_u8(vld1q_u8(data + 48), b3));
        data += 64;
        length -= 64;
    }
    while (length >= 16) {
        const uint8x16_t stream = encrypt1(counter_block(hi, lo), k);
        COUNTER_NEXT(hi, lo);
        vst1q_u8(data, veorq_u8(vld1q_u8(data), stream));
        data += 16;
        length -= 16;
    }
    if (length > 0) {
        uint8_t stream[16];
        vst1q_u8(stream, encrypt1(counter_block(hi, lo), k));
        COUNTER_NEXT(hi, lo);
        for (size_t i = 0; i < length; ++i) {
            data[i] ^= stream[i];
        }
    }
    pkg_store_be64(counter, hi);
    pkg_store_be64(counter + 8, lo);
}

void pkg_arm64_aes128_cbcmac(const uint8_t rk[176], uint8_t state[16], const uint8_t *data, size_t blocks)
{
    uint8x16_t k[11];
    load_round_keys(rk, k);
    uint8x16_t s = vld1q_u8(state);
    while (blocks-- > 0) {
        if (blocks > 16) __builtin_prefetch(data + 256, 0, 0);
        s = encrypt1(veorq_u8(s, vld1q_u8(data)), k);
        data += 16;
    }
    vst1q_u8(state, s);
}

static inline uint8x16_t decrypt1(uint8x16_t b, const uint8x16_t dk[11])
{
    b = vaesimcq_u8(vaesdq_u8(b, dk[0]));
    b = vaesimcq_u8(vaesdq_u8(b, dk[1]));
    b = vaesimcq_u8(vaesdq_u8(b, dk[2]));
    b = vaesimcq_u8(vaesdq_u8(b, dk[3]));
    b = vaesimcq_u8(vaesdq_u8(b, dk[4]));
    b = vaesimcq_u8(vaesdq_u8(b, dk[5]));
    b = vaesimcq_u8(vaesdq_u8(b, dk[6]));
    b = vaesimcq_u8(vaesdq_u8(b, dk[7]));
    b = vaesimcq_u8(vaesdq_u8(b, dk[8]));
    return veorq_u8(vaesdq_u8(b, dk[9]), dk[10]);
}

void pkg_arm64_aes128_cbc_encrypt(const uint8_t rk[176], const uint8_t iv[16], uint8_t *data, size_t blocks)
{
    uint8x16_t k[11];
    load_round_keys(rk, k);
    uint8x16_t s = vld1q_u8(iv);
    while (blocks-- > 0) {
        s = encrypt1(veorq_u8(s, vld1q_u8(data)), k);
        vst1q_u8(data, s);
        data += 16;
    }
}

void pkg_arm64_aes128_cbc_decrypt(const uint8_t rk[176], const uint8_t iv[16], uint8_t *data, size_t blocks)
{
    uint8x16_t ek[11], dk[11];
    load_round_keys(rk, ek);
    dk[0] = ek[10];
    for (unsigned i = 1; i < 10; ++i) {
        dk[i] = vaesimcq_u8(ek[10 - i]);
    }
    dk[10] = ek[0];
    uint8x16_t prev = vld1q_u8(iv);
    while (blocks >= 4) {
        if (blocks > 16) __builtin_prefetch(data + 256, 1, 0);
        const uint8x16_t c0 = vld1q_u8(data + 0);
        const uint8x16_t c1 = vld1q_u8(data + 16);
        const uint8x16_t c2 = vld1q_u8(data + 32);
        const uint8x16_t c3 = vld1q_u8(data + 48);
        uint8x16_t b0 = c0, b1 = c1, b2 = c2, b3 = c3;
        for (unsigned r = 0; r < 9; ++r) {
            b0 = vaesimcq_u8(vaesdq_u8(b0, dk[r]));
            b1 = vaesimcq_u8(vaesdq_u8(b1, dk[r]));
            b2 = vaesimcq_u8(vaesdq_u8(b2, dk[r]));
            b3 = vaesimcq_u8(vaesdq_u8(b3, dk[r]));
        }
        vst1q_u8(data + 0, veorq_u8(veorq_u8(vaesdq_u8(b0, dk[9]), dk[10]), prev));
        vst1q_u8(data + 16, veorq_u8(veorq_u8(vaesdq_u8(b1, dk[9]), dk[10]), c0));
        vst1q_u8(data + 32, veorq_u8(veorq_u8(vaesdq_u8(b2, dk[9]), dk[10]), c1));
        vst1q_u8(data + 48, veorq_u8(veorq_u8(vaesdq_u8(b3, dk[9]), dk[10]), c2));
        prev = c3;
        data += 64;
        blocks -= 4;
    }
    while (blocks-- > 0) {
        const uint8x16_t c = vld1q_u8(data);
        vst1q_u8(data, veorq_u8(decrypt1(c, dk), prev));
        prev = c;
        data += 16;
    }
}

/* ------------------------------------------------------------------ SHA-1 */

#if defined(__clang__)
#define UNROLL_FULL _Pragma("clang loop unroll(full)")
#else
#define UNROLL_FULL
#endif

static inline uint32x4_t sha1_k(unsigned group)
{
    static const uint32_t k[4] = {0x5a827999U, 0x6ed9eba1U, 0x8f1bbcdcU, 0xca62c1d6U};
    return vdupq_n_u32(k[group / 5]);
}

static inline uint32x4_t sha1_quad(uint32x4_t abcd, uint32_t e, uint32x4_t wk, unsigned group)
{
    if (group < 5) {
        return vsha1cq_u32(abcd, e, wk);
    }
    if (group < 10 || group >= 15) {
        return vsha1pq_u32(abcd, e, wk);
    }
    return vsha1mq_u32(abcd, e, wk);
}

static inline __attribute__((always_inline)) void sha1_group(
    uint32x4_t *abcd, uint32_t *e, uint32x4_t w[4], unsigned g)
{
    if (g >= 4) {
        w[g & 3] = vsha1su1q_u32(vsha1su0q_u32(w[g & 3], w[(g + 1) & 3], w[(g + 2) & 3]), w[(g + 3) & 3]);
    }
    const uint32x4_t wk = vaddq_u32(w[g & 3], sha1_k(g));
    const uint32_t e_next = vsha1h_u32(vgetq_lane_u32(*abcd, 0));
    *abcd = sha1_quad(*abcd, *e, wk, g);
    *e = e_next;
}

/*
 * Grupos de 4 rodadas [first, 20). `w` é um anel com as 4 últimas palavras da agenda
 * (w[g & 3] = W[4g..4g+3]); para g >= 4 a agenda vem de SHA1SU0/SHA1SU1.
 */
static inline void sha1_groups(uint32x4_t *abcd, uint32_t *e, uint32x4_t w[4], const unsigned first)
{
    UNROLL_FULL
    for (unsigned g = first; g < 20; ++g) {
        sha1_group(abcd, e, w, g);
    }
}

static inline uint32x4_t load_words_be(const uint8_t *p)
{
    return vreinterpretq_u32_u8(vrev32q_u8(vld1q_u8(p)));
}

void pkg_arm64_sha1_blocks(uint32_t h[5], const uint8_t *data, size_t blocks)
{
    uint32x4_t abcd = vld1q_u32(h);
    uint32_t e = h[4];
    while (blocks-- > 0) {
        if (blocks > 4) __builtin_prefetch(data + 256, 0, 0);
        const uint32x4_t saved_abcd = abcd;
        const uint32_t saved_e = e;
        uint32x4_t w[4] = {
            load_words_be(data), load_words_be(data + 16), load_words_be(data + 32), load_words_be(data + 48),
        };
        sha1_groups(&abcd, &e, w, 0);
        abcd = vaddq_u32(abcd, saved_abcd);
        e += saved_e;
        data += 64;
    }
    vst1q_u32(h, abcd);
    h[4] = e;
}

/* ------------------------------------------------------------------ SHA-256 */

void pkg_arm64_sha256_blocks(uint32_t h[8], const uint8_t *data, size_t blocks)
{
    uint32x4_t abcd = vld1q_u32(h);
    uint32x4_t efgh = vld1q_u32(h + 4);
    while (blocks-- > 0) {
        if (blocks > 4) __builtin_prefetch(data + 256, 0, 0);
        const uint32x4_t saved_abcd = abcd;
        const uint32x4_t saved_efgh = efgh;
        uint32x4_t w[4] = {
            load_words_be(data), load_words_be(data + 16), load_words_be(data + 32), load_words_be(data + 48),
        };
        UNROLL_FULL
        for (unsigned g = 0; g < 16; ++g) {
            if (g >= 4) {
                w[g & 3] = vsha256su1q_u32(
                    vsha256su0q_u32(w[g & 3], w[(g + 1) & 3]),
                    w[(g + 2) & 3], w[(g + 3) & 3]);
            }
            const uint32x4_t wk = vaddq_u32(w[g & 3], vld1q_u32(pkg_sha256_k + 4 * g));
            const uint32x4_t prev_abcd = abcd;
            abcd = vsha256hq_u32(abcd, efgh, wk);
            efgh = vsha256h2q_u32(efgh, prev_abcd, wk);
        }
        abcd = vaddq_u32(abcd, saved_abcd);
        efgh = vaddq_u32(efgh, saved_efgh);
        data += 64;
    }
    vst1q_u32(h, abcd);
    vst1q_u32(h + 4, efgh);
}

void pkg_arm64_debug_xor(const uint32_t words[16], const uint32_t mid[5], uint64_t block,
                         uint8_t *data, size_t length)
{
    static const uint32_t iv[4] = {PKG_SHA1_IV0, PKG_SHA1_IV1, PKG_SHA1_IV2, PKG_SHA1_IV3};
    const uint32x4_t iv_abcd = vld1q_u32(iv);
    const uint32x4_t w0 = vld1q_u32(words), w1 = vld1q_u32(words + 4), w2 = vld1q_u32(words + 8);
    const uint32x4_t w3_base = vld1q_u32(words + 12);
    const uint32x4_t mid_abcd = vld1q_u32(mid);
    const uint32_t mid_e = mid[4];

    /* Uma leitura do ponteiro por iteração impede o Clang de içar os 20 vetores de
     * padding para a pilha. Só o ponteiro é volátil, a agenda permanece constante. */
    const uint32_t *volatile padding = sha1_pad_wk;

    /* Quatro agendas independentes. As 12 primeiras rodadas e o padding são comuns. */
    while (length >= 64) {
        if (length > 256) __builtin_prefetch(data + 256, 1, 0);
        uint32x4_t w[4][4], abcd[4], pad[4];
        uint32_t e[4];
        UNROLL_FULL
        for (unsigned i = 0; i < 4; ++i) {
            const uint64_t index = block + i;
            w[i][0] = w0;
            w[i][1] = w1;
            w[i][2] = w2;
            w[i][3] = vsetq_lane_u32((uint32_t)index,
                vsetq_lane_u32((uint32_t)(index >> 32), w3_base, 2), 3);
            abcd[i] = mid_abcd;
            e[i] = mid_e;
        }
        UNROLL_FULL
        for (unsigned g = 3; g < 20; ++g) {
            UNROLL_FULL
            for (unsigned i = 0; i < 4; ++i) sha1_group(&abcd[i], &e[i], w[i], g);
        }
        UNROLL_FULL
        for (unsigned i = 0; i < 4; ++i) {
            abcd[i] = vaddq_u32(abcd[i], iv_abcd);
            pad[i] = abcd[i];
            e[i] += PKG_SHA1_IV4;
        }
        const uint32_t *pad_words = padding;
        UNROLL_FULL
        for (unsigned g = 0; g < 20; ++g) {
            const uint32x4_t wk = vld1q_u32(pad_words + 4 * g);
            UNROLL_FULL
            for (unsigned i = 0; i < 4; ++i) {
                const uint32_t next = vsha1h_u32(vgetq_lane_u32(pad[i], 0));
                pad[i] = sha1_quad(pad[i], e[i], wk, g);
                e[i] = next;
            }
        }
        UNROLL_FULL
        for (unsigned i = 0; i < 4; ++i) {
            const uint8x16_t stream = vrev32q_u8(vreinterpretq_u8_u32(vaddq_u32(pad[i], abcd[i])));
            vst1q_u8(data + 16 * i, veorq_u8(vld1q_u8(data + 16 * i), stream));
        }
        data += 64;
        length -= 64;
        block += 4;
    }

    if (length >= 32) {
        if (length > 256) __builtin_prefetch(data + 256, 1, 0);
        const uint64_t next = block + 1;
        uint32x4_t wa[4] = {w0, w1, w2,
            vsetq_lane_u32((uint32_t)block, vsetq_lane_u32((uint32_t)(block >> 32), w3_base, 2), 3)};
        uint32x4_t wb[4] = {w0, w1, w2,
            vsetq_lane_u32((uint32_t)next, vsetq_lane_u32((uint32_t)(next >> 32), w3_base, 2), 3)};
        uint32x4_t abcd0 = mid_abcd, abcd1 = mid_abcd;
        uint32_t e0 = mid_e, e1 = mid_e;
        UNROLL_FULL
        for (unsigned g = 3; g < 20; ++g) {
            sha1_group(&abcd0, &e0, wa, g);
            sha1_group(&abcd1, &e1, wb, g);
        }
        abcd0 = vaddq_u32(abcd0, iv_abcd);
        abcd1 = vaddq_u32(abcd1, iv_abcd);
        e0 += PKG_SHA1_IV4;
        e1 += PKG_SHA1_IV4;
        uint32x4_t pad0 = abcd0, pad1 = abcd1;
        UNROLL_FULL
        for (unsigned g = 0; g < 20; ++g) {
            const uint32x4_t wk = vld1q_u32(sha1_pad_wk + 4 * g);
            const uint32_t next0 = vsha1h_u32(vgetq_lane_u32(pad0, 0));
            const uint32_t next1 = vsha1h_u32(vgetq_lane_u32(pad1, 0));
            pad0 = sha1_quad(pad0, e0, wk, g);
            pad1 = sha1_quad(pad1, e1, wk, g);
            e0 = next0;
            e1 = next1;
        }
        const uint8x16_t s0 = vrev32q_u8(vreinterpretq_u8_u32(vaddq_u32(pad0, abcd0)));
        const uint8x16_t s1 = vrev32q_u8(vreinterpretq_u8_u32(vaddq_u32(pad1, abcd1)));
        vst1q_u8(data, veorq_u8(vld1q_u8(data), s0));
        vst1q_u8(data + 16, veorq_u8(vld1q_u8(data + 16), s1));
        data += 32;
        length -= 32;
        block += 2;
    }

    while (length > 0) {
        /* Bloco 1: palavras 0..13 fixas; 14..15 = índice big-endian. Rodadas 0..11 já em `mid`. */
        uint32x4_t w[4] = {
            w0, w1, w2,
            vsetq_lane_u32((uint32_t)block, vsetq_lane_u32((uint32_t)(block >> 32), w3_base, 2), 3),
        };
        ++block;
        uint32x4_t abcd = mid_abcd;
        uint32_t e = mid_e;
        sha1_groups(&abcd, &e, w, 3);
        abcd = vaddq_u32(abcd, iv_abcd);
        e += PKG_SHA1_IV4;

        /* Bloco 2: padding constante, agenda W+K pré-calculada. Só h0..h3 são usados. */
        uint32x4_t pad = abcd;
        uint32_t pad_e = e;
        UNROLL_FULL
        for (unsigned g = 0; g < 20; ++g) {
            const uint32_t e_next = vsha1h_u32(vgetq_lane_u32(pad, 0));
            pad = sha1_quad(pad, pad_e, vld1q_u32(sha1_pad_wk + 4 * g), g);
            pad_e = e_next;
        }
        const uint8x16_t stream = vrev32q_u8(vreinterpretq_u8_u32(vaddq_u32(pad, abcd)));

        if (length >= 16) {
            vst1q_u8(data, veorq_u8(vld1q_u8(data), stream));
            data += 16;
            length -= 16;
        } else {
            uint8_t tail[16];
            vst1q_u8(tail, stream);
            for (size_t i = 0; i < length; ++i) {
                data[i] ^= tail[i];
            }
            length = 0;
        }
    }
}

#else

/* Unidade vazia fora de arm64: mantém o arquivo compilável em todas as ABIs. */
typedef int pkg_crypto_arm64_unused;

#endif
