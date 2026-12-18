#include "pkg_crypto_internal.h"

#if defined(__x86_64__)
#include <wmmintrin.h>
#include <smmintrin.h>

static inline __m128i load128(const uint8_t *p)
{
    return _mm_loadu_si128((const __m128i *)p);
}

static inline void store128(uint8_t *p, __m128i v)
{
    _mm_storeu_si128((__m128i *)p, v);
}

static inline void load_round_keys(const uint8_t rk[176], __m128i k[11])
{
    for (unsigned i = 0; i < 11; ++i)
        k[i] = load128(rk + 16 * i);
}

static inline __m128i encrypt1(const __m128i k[11], __m128i v)
{
    v = _mm_xor_si128(v, k[0]);
    for (unsigned r = 1; r < 10; ++r)
        v = _mm_aesenc_si128(v, k[r]);
    return _mm_aesenclast_si128(v, k[10]);
}

static inline __m128i decrypt1(const __m128i dk[11], __m128i v)
{
    v = _mm_xor_si128(v, dk[0]);
    for (unsigned r = 1; r < 10; ++r)
        v = _mm_aesdec_si128(v, dk[r]);
    return _mm_aesdeclast_si128(v, dk[10]);
}

void pkg_x86_aes128_encrypt(const uint8_t rk[176], const uint8_t in[16], uint8_t out[16])
{
    __m128i k[11];
    load_round_keys(rk, k);
    store128(out, encrypt1(k, load128(in)));
}

void pkg_x86_aes128_cbc_encrypt(const uint8_t rk[176], const uint8_t iv[16], uint8_t *data, size_t blocks)
{
    __m128i k[11];
    load_round_keys(rk, k);
    __m128i s = load128(iv);
    while (blocks-- > 0) {
        s = encrypt1(k, _mm_xor_si128(s, load128(data)));
        store128(data, s);
        data += 16;
    }
}

void pkg_x86_aes128_cbc_decrypt(const uint8_t rk[176], const uint8_t iv[16], uint8_t *data, size_t blocks)
{
    __m128i ek[11], dk[11];
    load_round_keys(rk, ek);
    dk[0] = ek[10];
    for (unsigned r = 1; r < 10; ++r)
        dk[r] = _mm_aesimc_si128(ek[10 - r]);
    dk[10] = ek[0];

    __m128i prev = load128(iv);
    while (blocks >= 4) {
        const __m128i c0 = load128(data + 0);
        const __m128i c1 = load128(data + 16);
        const __m128i c2 = load128(data + 32);
        const __m128i c3 = load128(data + 48);
        __m128i b0 = _mm_xor_si128(c0, dk[0]);
        __m128i b1 = _mm_xor_si128(c1, dk[0]);
        __m128i b2 = _mm_xor_si128(c2, dk[0]);
        __m128i b3 = _mm_xor_si128(c3, dk[0]);
        for (unsigned r = 1; r < 10; ++r) {
            b0 = _mm_aesdec_si128(b0, dk[r]);
            b1 = _mm_aesdec_si128(b1, dk[r]);
            b2 = _mm_aesdec_si128(b2, dk[r]);
            b3 = _mm_aesdec_si128(b3, dk[r]);
        }
        store128(data + 0, _mm_xor_si128(_mm_aesdeclast_si128(b0, dk[10]), prev));
        store128(data + 16, _mm_xor_si128(_mm_aesdeclast_si128(b1, dk[10]), c0));
        store128(data + 32, _mm_xor_si128(_mm_aesdeclast_si128(b2, dk[10]), c1));
        store128(data + 48, _mm_xor_si128(_mm_aesdeclast_si128(b3, dk[10]), c2));
        prev = c3;
        data += 64;
        blocks -= 4;
    }
    while (blocks-- > 0) {
        const __m128i c = load128(data);
        store128(data, _mm_xor_si128(decrypt1(dk, c), prev));
        prev = c;
        data += 16;
    }
}

void pkg_x86_aes128_cbcmac(const uint8_t rk[176], uint8_t state[16], const uint8_t *data, size_t blocks)
{
    __m128i k[11];
    load_round_keys(rk, k);
    __m128i s = load128(state);
    while (blocks-- > 0) {
        if (blocks > 16) _mm_prefetch((const char *)(data + 256), _MM_HINT_T0);
        s = encrypt1(k, _mm_xor_si128(s, load128(data)));
        data += 16;
    }
    store128(state, s);
}

static inline __m128i counter_block(uint64_t hi, uint64_t lo)
{
    return _mm_set_epi64x(__builtin_bswap64(lo), __builtin_bswap64(hi));
}

void pkg_x86_aes128_ctr(const uint8_t rk[176], uint8_t counter[16], uint8_t *data, size_t length)
{
    __m128i k[11];
    load_round_keys(rk, k);
    uint64_t hi = pkg_load_be64(counter), lo = pkg_load_be64(counter + 8);
    while (length >= 128) {
        if (length > 256) _mm_prefetch((const char *)(data + 256), _MM_HINT_T0);
        __m128i b[8];
        if (__builtin_expect(lo <= UINT64_MAX - 7, 1)) {
            const int64_t hi_be = (int64_t)__builtin_bswap64(hi);
            for (unsigned i = 0; i < 8; ++i)
                b[i] = _mm_xor_si128(_mm_set_epi64x((int64_t)__builtin_bswap64(lo + i), hi_be), k[0]);
        } else {
            for (unsigned i = 0; i < 8; ++i) {
                const uint64_t low = lo + i;
                b[i] = _mm_xor_si128(counter_block(hi + (low < lo), low), k[0]);
            }
        }
        /* Inclui o transporte logo após o oitavo bloco (lo inicial = 2^64 - 8). */
        lo += 8;
        hi += lo < 8;
        for (unsigned r = 1; r < 10; ++r) {
            const __m128i key = k[r];
            for (unsigned i = 0; i < 8; ++i)
                b[i] = _mm_aesenc_si128(b[i], key);
        }
        for (unsigned i = 0; i < 8; ++i) {
            const __m128i stream = _mm_aesenclast_si128(b[i], k[10]);
            store128(data, _mm_xor_si128(load128(data), stream));
            data += 16;
        }
        length -= 128;
    }
    while (length) {
        const __m128i stream = encrypt1(k, counter_block(hi, lo));
        if (++lo == 0) ++hi;
        if (length < 16) {
            uint8_t tail[16];
            store128(tail, stream);
            for (size_t i = 0; i < length; ++i) data[i] ^= tail[i];
            break;
        }
        store128(data, _mm_xor_si128(load128(data), stream));
        data += 16;
        length -= 16;
    }
    pkg_store_be64(counter, hi);
    pkg_store_be64(counter + 8, lo);
}
#endif
