/*
 * Detecção de aceleração por hardware (cache via pthread_once) + autoteste de inicialização:
 * cada recurso só é ativado quando o processador anuncia suporte e produz
 * exatamente os mesmos bytes do caminho portátil em vetores conhecidos.
 */
#include "pkg_crypto_internal.h"

#include <pthread.h>
#if defined(__x86_64__)
#include <cpuid.h>
#endif
#include <stdatomic.h>
#include <string.h>

#if (defined(PKG_HAVE_ARM64_UNIT) || defined(PKG_HAVE_NEON_DEBUG)) && defined(__linux__)
#include <sys/auxv.h>
#ifndef AT_HWCAP
#define AT_HWCAP 16
#endif
#endif
/* Em ARM32 o bit NEON fica em AT_HWCAP (1 << 12); em arm64 o ASIMD é obrigatório no Android. */
#if defined(PKG_HAVE_NEON_DEBUG) && defined(__arm__) && defined(__linux__) && !defined(HWCAP_NEON)
#define HWCAP_NEON (1UL << 12)
#endif

#if defined(PKG_HAVE_ARM64_UNIT) && defined(__linux__)
#ifndef HWCAP_AES
#define HWCAP_AES (1UL << 3)
#endif
#ifndef HWCAP_SHA1
#define HWCAP_SHA1 (1UL << 5)
#endif
#ifndef HWCAP_SHA2
#define HWCAP_SHA2 (1UL << 6)
#endif
#endif

static pthread_once_t features_once = PTHREAD_ONCE_INIT;
static unsigned detected_features;
static unsigned active_features;
static atomic_bool portable_forced;
static bool neon_debug_active;

static unsigned detect_features(void)
{
    unsigned features = 0;
#if defined(PKG_HAVE_ARM64_UNIT) && defined(__linux__)
    const unsigned long hwcap = getauxval(AT_HWCAP);
    if (hwcap & HWCAP_AES) {
        features |= PKG_HW_AES;
    }
    if (hwcap & HWCAP_SHA1) {
        features |= PKG_HW_SHA1;
    }
    if (hwcap & HWCAP_SHA2) {
        features |= PKG_HW_SHA2;
    }
#elif defined(__x86_64__)
    unsigned a, b, c, d;
    if (__get_cpuid(1, &a, &b, &c, &d) && (c & bit_AES) && (c & bit_SSE4_1))
        features |= PKG_HW_AES;
#endif
    return features;
}

#if defined(PKG_AES_FN) || defined(PKG_HAVE_ARM64_UNIT) || defined(PKG_HAVE_NEON_DEBUG)
static void fill_pattern(uint8_t *data, size_t length, uint8_t seed)
{
    uint32_t x = 0x9e3779b9U ^ seed;
    for (size_t i = 0; i < length; ++i) {
        x = x * 1664525U + 1013904223U;
        data[i] = (uint8_t)(x >> 24);
    }
}
#endif

#if defined(PKG_AES_FN)
static bool selftest_aes(void)
{
    /* FIPS-197 C.1 */
    static const uint8_t key[16] = {0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15};
    static const uint8_t plain[16] = {
        0x00, 0x11, 0x22, 0x33, 0x44, 0x55, 0x66, 0x77, 0x88, 0x99, 0xaa, 0xbb, 0xcc, 0xdd, 0xee, 0xff,
    };
    static const uint8_t expected[16] = {
        0x69, 0xc4, 0xe0, 0xd8, 0x6a, 0x7b, 0x04, 0x30, 0xd8, 0xcd, 0xb7, 0x80, 0x70, 0xb4, 0xc5, 0x5a,
    };
    pkg_aes128_key schedule;
    pkg_aes128_expand(key, &schedule);
    uint8_t out[16];
    PKG_AES_FN(encrypt)(schedule.rk_bytes, plain, out);
    uint8_t portable[16];
    pkg_portable_aes128_encrypt(schedule.rk, plain, portable);
    if (memcmp(out, expected, sizeof(out)) != 0 || memcmp(out, portable, sizeof(out)) != 0) {
        return false;
    }

    /* CTR: caminhos de 8 e 4 blocos, bloco único e cauda parcial, com carry de 64 bits. */
    enum { ctr_length = 16 * 23 + 5 };
    uint8_t hw_data[ctr_length], sw_data[ctr_length];
    for (unsigned tail = 0xf8; tail <= 0xfa; tail += 2) {
        fill_pattern(hw_data, sizeof(hw_data), 1);
        memcpy(sw_data, hw_data, sizeof(sw_data));
        uint8_t hw_counter[16], sw_counter[16];
        memset(hw_counter, 0xff, sizeof(hw_counter));
        hw_counter[15] = (uint8_t)tail;
        if (tail == 0xfa) hw_counter[3] = 0x5c;
        memcpy(sw_counter, hw_counter, sizeof(sw_counter));
        PKG_AES_FN(ctr)(schedule.rk_bytes, hw_counter, hw_data, sizeof(hw_data));
        pkg_portable_aes128_ctr(schedule.rk, sw_counter, sw_data, sizeof(sw_data));
        if (memcmp(hw_data, sw_data, sizeof(hw_data)) != 0 || memcmp(hw_counter, sw_counter, 16) != 0) {
            return false;
        }
    }

    uint8_t hw_state[16] = {0}, sw_state[16] = {0};
    PKG_AES_FN(cbcmac)(schedule.rk_bytes, hw_state, hw_data, 9);
    pkg_portable_aes128_cbcmac(schedule.rk, sw_state, hw_data, 9);
    if (memcmp(hw_state, sw_state, sizeof(hw_state)) != 0) return false;

    const uint8_t cbc_iv[16] = {1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16};
    uint8_t cbc_hw[9 * 16], cbc_sw[9 * 16];
    memcpy(cbc_hw, hw_data, sizeof(cbc_hw));
    memcpy(cbc_sw, hw_data, sizeof(cbc_sw));
    PKG_AES_FN(cbc_encrypt)(schedule.rk_bytes, cbc_iv, cbc_hw, 9);
    pkg_portable_aes128_cbc_encrypt(schedule.rk, cbc_iv, cbc_sw, 9);
    if (memcmp(cbc_hw, cbc_sw, sizeof(cbc_hw)) != 0) return false;
    PKG_AES_FN(cbc_decrypt)(schedule.rk_bytes, cbc_iv, cbc_hw, 9);
    pkg_portable_aes128_cbc_decrypt(schedule.rk, cbc_iv, cbc_sw, 9);
    return memcmp(cbc_hw, cbc_sw, sizeof(cbc_hw)) == 0 &&
           memcmp(cbc_hw, hw_data, sizeof(cbc_hw)) == 0;
}

#endif

#if defined(PKG_HAVE_ARM64_UNIT)
static bool selftest_sha1(void)
{
    /* SHA-1("abc") em um bloco já preenchido. */
    uint8_t block[64] = {'a', 'b', 'c', 0x80};
    block[63] = 0x18;
    uint32_t h[5] = {PKG_SHA1_IV0, PKG_SHA1_IV1, PKG_SHA1_IV2, PKG_SHA1_IV3, PKG_SHA1_IV4};
    pkg_arm64_sha1_blocks(h, block, 1);
    static const uint32_t expected[5] = {0xa9993e36U, 0x4706816aU, 0xba3e2571U, 0x7850c26cU, 0x9cd0d89dU};
    if (memcmp(h, expected, sizeof(h)) != 0) {
        return false;
    }

    uint8_t data[64 * 3];
    fill_pattern(data, sizeof(data), 2);
    uint32_t hw_h[5] = {1, 2, 3, 4, 5}, sw_h[5] = {1, 2, 3, 4, 5};
    pkg_arm64_sha1_blocks(hw_h, data, 3);
    pkg_portable_sha1_blocks(sw_h, data, 3);
    if (memcmp(hw_h, sw_h, sizeof(hw_h)) != 0) {
        return false;
    }

    uint8_t qa[16];
    fill_pattern(qa, sizeof(qa), 3);
    uint32_t words[16], mid[5], mid14[5];
    pkg_sha1_debug_prepare(qa, words, mid, mid14);
    enum { debug_length = 16 * 15 + 7 };
    uint8_t hw_data[debug_length], sw_data[debug_length];
    fill_pattern(hw_data, sizeof(hw_data), 4);
    memcpy(sw_data, hw_data, sizeof(sw_data));
    const uint64_t block_index = 0x00000001fffffffeULL;
    pkg_arm64_debug_xor(words, mid, block_index, hw_data, sizeof(hw_data));
    pkg_portable_debug_xor(words, mid14, block_index, sw_data, sizeof(sw_data));
    return memcmp(hw_data, sw_data, sizeof(hw_data)) == 0;
}

static bool selftest_sha256(void)
{
    /* SHA-256("abc") em um bloco já preenchido. */
    uint8_t block[64] = {'a', 'b', 'c', 0x80};
    block[63] = 0x18;
    uint32_t h[8] = {
        PKG_SHA256_IV0, PKG_SHA256_IV1, PKG_SHA256_IV2, PKG_SHA256_IV3,
        PKG_SHA256_IV4, PKG_SHA256_IV5, PKG_SHA256_IV6, PKG_SHA256_IV7,
    };
    pkg_arm64_sha256_blocks(h, block, 1);
    static const uint32_t expected[8] = {
        0xba7816bfU, 0x8f01cfeaU, 0x414140deU, 0x5dae2223U,
        0xb00361a3U, 0x96177a9cU, 0xb410ff61U, 0xf20015adU,
    };
    if (memcmp(h, expected, sizeof(h)) != 0) {
        return false;
    }

    uint8_t data[64 * 3];
    fill_pattern(data, sizeof(data), 9);
    uint32_t hw_h[8] = {1, 2, 3, 4, 5, 6, 7, 8};
    uint32_t sw_h[8] = {1, 2, 3, 4, 5, 6, 7, 8};
    pkg_arm64_sha256_blocks(hw_h, data, 3);
    pkg_portable_sha256_blocks(sw_h, data, 3);
    return memcmp(hw_h, sw_h, sizeof(hw_h)) == 0;
}

#endif

#if defined(PKG_HAVE_NEON_DEBUG)
static bool detect_neon(void)
{
#if defined(__aarch64__)
    return true;
#elif defined(__linux__)
    return (getauxval(AT_HWCAP) & HWCAP_NEON) != 0;
#else
    return false;
#endif
}

/*
 * Paridade byte a byte com o caminho portátil: carry de 32 bits dentro de um grupo de quatro
 * pistas e entre grupos (incluindo 0x00000001fffffffe), grupo único, cauda de blocos e parcial.
 */
static bool selftest_neon_debug(void)
{
    uint8_t qa[16];
    fill_pattern(qa, sizeof(qa), 5);
    uint32_t words[16], mid[5], mid14[5];
    pkg_sha1_debug_prepare(qa, words, mid, mid14);
    static const uint64_t starts[] = {0x00000001fffffffeULL, 0x00000000fffffffdULL, UINT64_MAX - 5};
    static const size_t lengths[] = {16 * 15 + 7, 64, 16 * 9};
    enum { capacity = 16 * 15 + 7 };
    uint8_t neon[capacity], portable[capacity];
    for (size_t i = 0; i < sizeof(starts) / sizeof(starts[0]); ++i) {
        fill_pattern(neon, lengths[i], (uint8_t)(6 + i));
        memcpy(portable, neon, lengths[i]);
        pkg_neon_debug_xor(words, mid14, starts[i], neon, lengths[i]);
        pkg_portable_debug_xor(words, mid14, starts[i], portable, lengths[i]);
        if (memcmp(neon, portable, lengths[i]) != 0) {
            return false;
        }
    }
    return true;
}
#endif

static void init_features(void)
{
    detected_features = detect_features();
    unsigned active = 0;
#if defined(PKG_AES_FN)
    if ((detected_features & PKG_HW_AES) && selftest_aes()) {
        active |= PKG_HW_AES;
    }
#endif
#if defined(PKG_HAVE_ARM64_UNIT)
    if ((detected_features & PKG_HW_SHA1) && selftest_sha1()) {
        active |= PKG_HW_SHA1;
    }
    if ((detected_features & PKG_HW_SHA2) && selftest_sha256()) {
        active |= PKG_HW_SHA2;
    }
#endif
    active_features = active;
#if defined(PKG_HAVE_NEON_DEBUG)
    neon_debug_active = detect_neon() && selftest_neon_debug();
#endif
}

unsigned pkg_hw_detected(void)
{
    pthread_once(&features_once, init_features);
    return detected_features;
}

unsigned pkg_hw_features(void)
{
    pthread_once(&features_once, init_features);
    return active_features;
}

void pkg_crypto_force_portable(bool portable)
{
    atomic_store_explicit(&portable_forced, portable, memory_order_relaxed);
}

bool pkg_use_hw_aes(void)
{
    return !atomic_load_explicit(&portable_forced, memory_order_relaxed) &&
           (pkg_hw_features() & PKG_HW_AES) != 0;
}

bool pkg_use_hw_sha1(void)
{
    return !atomic_load_explicit(&portable_forced, memory_order_relaxed) &&
           (pkg_hw_features() & PKG_HW_SHA1) != 0;
}

bool pkg_use_hw_sha2(void)
{
    return !atomic_load_explicit(&portable_forced, memory_order_relaxed) &&
           (pkg_hw_features() & PKG_HW_SHA2) != 0;
}

bool pkg_use_neon_debug(void)
{
    pthread_once(&features_once, init_features);
    return !atomic_load_explicit(&portable_forced, memory_order_relaxed) && neon_debug_active;
}

unsigned pkg_hw_arch(void)
{
    if (!pkg_hw_features()) return PKG_HW_ARCH_NONE;
#if defined(__aarch64__)
    return PKG_HW_ARCH_ARM64;
#elif defined(__x86_64__)
    return PKG_HW_ARCH_X86_64;
#else
    return PKG_HW_ARCH_NONE;
#endif
}
