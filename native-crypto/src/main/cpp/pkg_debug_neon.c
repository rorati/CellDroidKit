/*
 * Keystream Debug em NEON padrão (sem instruções SHA-1 de hardware): quatro blocos por vez, um
 * por pista de 32 bits. Atende armeabi-v7a com NEON e arm64-v8a sem HWCAP_SHA1. Nunca é chamado
 * sem que pkg_cpu.c confirme NEON e o autoteste de paridade com o caminho portátil passe.
 */
#include "pkg_crypto_internal.h"

#if defined(PKG_HAVE_NEON_DEBUG)

#include "pkg_sha1_pad.h"

#include <arm_neon.h>

#define VROL(x, n) vsriq_n_u32(vshlq_n_u32((x), (n)), (x), 32 - (n))

#define F_CH vbslq_u32(b, c, d)
#define F_PARITY veorq_u32(veorq_u32(b, c), d)
#define F_MAJ vbslq_u32(veorq_u32(b, c), d, b)

/* `wk` já traz W + K; e + wk e f ficam fora da cadeia crítica que passa por ROL(a, 5). */
#define STEP(f, wk) do { \
    const uint32x4_t next = vaddq_u32(vaddq_u32(vaddq_u32(e, (wk)), (f)), VROL(a, 5)); \
    e = d; \
    d = c; \
    c = VROL(b, 30); \
    b = a; \
    a = next; \
} while (0)

#if defined(__clang__)
#define NEON_UNROLL _Pragma("clang loop unroll(full)")
#elif defined(__GNUC__)
#define NEON_UNROLL _Pragma("GCC unroll 80")
#else
#define NEON_UNROLL
#endif

static inline __attribute__((always_inline)) uint32x4_t sha1_k(unsigned i)
{
    return vdupq_n_u32(i < 20 ? 0x5a827999U : i < 40 ? 0x6ed9eba1U : i < 60 ? 0x8f1bbcdcU : 0xca62c1d6U);
}

void pkg_neon_debug_xor(const uint32_t words[16], const uint32_t mid14[5], uint64_t block,
                        uint8_t *data, size_t length)
{
    static const uint32_t lane_offsets[4] = {0, 1, 2, 3};
    const uint32x4_t offsets = vld1q_u32(lane_offsets);

    while (length >= 64) {
        /* Índices block..block+3: o carry da metade baixa sobe para a alta por pista. */
        const uint32x4_t lo_base = vdupq_n_u32((uint32_t)block);
        const uint32x4_t lo = vaddq_u32(lo_base, offsets);
        const uint32x4_t hi = vsubq_u32(vdupq_n_u32((uint32_t)(block >> 32)), vcltq_u32(lo, lo_base));

        /* Janela circular da agenda: as palavras 0..13 são fixas e iguais em todas as pistas. */
        uint32x4_t w[16];
        NEON_UNROLL
        for (unsigned i = 0; i < 14; ++i) {
            w[i] = vdupq_n_u32(words[i]);
        }
        w[14] = hi;
        w[15] = lo;

        uint32x4_t a = vdupq_n_u32(mid14[0]), b = vdupq_n_u32(mid14[1]), c = vdupq_n_u32(mid14[2]);
        uint32x4_t d = vdupq_n_u32(mid14[3]), e = vdupq_n_u32(mid14[4]);
        NEON_UNROLL
        for (unsigned i = 14; i < 80; ++i) {
            if (i >= 16) {
                const uint32x4_t x = veorq_u32(veorq_u32(w[(i - 3) & 15], w[(i - 8) & 15]),
                                               veorq_u32(w[(i - 14) & 15], w[i & 15]));
                w[i & 15] = VROL(x, 1);
            }
            const uint32x4_t wk = vaddq_u32(w[i & 15], sha1_k(i));
            if (i < 20) {
                STEP(F_CH, wk);
            } else if (i < 40 || i >= 60) {
                STEP(F_PARITY, wk);
            } else {
                STEP(F_MAJ, wk);
            }
        }

        /* Segundo bloco: padding fixo de mensagem com 64 bytes, W + K pré-calculado. */
        a = vaddq_u32(a, vdupq_n_u32(PKG_SHA1_IV0));
        b = vaddq_u32(b, vdupq_n_u32(PKG_SHA1_IV1));
        c = vaddq_u32(c, vdupq_n_u32(PKG_SHA1_IV2));
        d = vaddq_u32(d, vdupq_n_u32(PKG_SHA1_IV3));
        e = vaddq_u32(e, vdupq_n_u32(PKG_SHA1_IV4));
        const uint32x4_t a1 = a, b1 = b, c1 = c, d1 = d;
        NEON_UNROLL
        for (unsigned i = 0; i < 80; ++i) {
            const uint32x4_t wk = vdupq_n_u32(sha1_pad_wk[i]);
            if (i < 20) {
                STEP(F_CH, wk);
            } else if (i < 40 || i >= 60) {
                STEP(F_PARITY, wk);
            } else {
                STEP(F_MAJ, wk);
            }
        }
        a = vaddq_u32(a, a1);
        b = vaddq_u32(b, b1);
        c = vaddq_u32(c, c1);
        d = vaddq_u32(d, d1);

        /* Transposição 4x4: cada pista vira um bloco de 16 bytes (palavras big-endian). */
        const uint32x4x2_t ab = vtrnq_u32(a, b), cd = vtrnq_u32(c, d);
        const uint32x4_t out[4] = {
            vcombine_u32(vget_low_u32(ab.val[0]), vget_low_u32(cd.val[0])),
            vcombine_u32(vget_low_u32(ab.val[1]), vget_low_u32(cd.val[1])),
            vcombine_u32(vget_high_u32(ab.val[0]), vget_high_u32(cd.val[0])),
            vcombine_u32(vget_high_u32(ab.val[1]), vget_high_u32(cd.val[1])),
        };
        NEON_UNROLL
        for (unsigned i = 0; i < 4; ++i) {
            const uint8x16_t stream = vrev32q_u8(vreinterpretq_u8_u32(out[i]));
            vst1q_u8(data + 16 * i, veorq_u8(vld1q_u8(data + 16 * i), stream));
        }

        block += 4;
        data += 64;
        length -= 64;
    }
    if (length != 0) {
        pkg_portable_debug_xor(words, mid14, block, data, length);
    }
}

#endif
