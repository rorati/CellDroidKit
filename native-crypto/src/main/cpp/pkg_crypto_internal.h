#ifndef PKG_CRYPTO_INTERNAL_H
#define PKG_CRYPTO_INTERNAL_H

/* Interfaces internas entre o caminho portátil, as unidades aceleradas e a detecção de CPU. */

#include "pkg_crypto.h"

#define PKG_SHA1_IV0 0x67452301U
#define PKG_SHA1_IV1 0xefcdab89U
#define PKG_SHA1_IV2 0x98badcfeU
#define PKG_SHA1_IV3 0x10325476U
#define PKG_SHA1_IV4 0xc3d2e1f0U

#define PKG_SHA256_IV0 0x6a09e667U
#define PKG_SHA256_IV1 0xbb67ae85U
#define PKG_SHA256_IV2 0x3c6ef372U
#define PKG_SHA256_IV3 0xa54ff53aU
#define PKG_SHA256_IV4 0x510e527fU
#define PKG_SHA256_IV5 0x9b05688cU
#define PKG_SHA256_IV6 0x1f83d9abU
#define PKG_SHA256_IV7 0x5be0cd19U

extern const uint32_t pkg_sha256_k[64];

static inline uint32_t pkg_load_be32(const uint8_t *p)
{
    return (uint32_t)p[0] << 24 | (uint32_t)p[1] << 16 | (uint32_t)p[2] << 8 | p[3];
}

static inline void pkg_store_be32(uint8_t *p, uint32_t v)
{
    p[0] = (uint8_t)(v >> 24);
    p[1] = (uint8_t)(v >> 16);
    p[2] = (uint8_t)(v >> 8);
    p[3] = (uint8_t)v;
}

static inline uint64_t pkg_load_be64(const uint8_t *p)
{
    return (uint64_t)pkg_load_be32(p) << 32 | pkg_load_be32(p + 4);
}

static inline void pkg_store_be64(uint8_t *p, uint64_t v)
{
    pkg_store_be32(p, (uint32_t)(v >> 32));
    pkg_store_be32(p + 4, (uint32_t)v);
}

/* ---- Caminho portátil (C11 puro, todas as ABIs) */

/* XOR em modo CTR; `counter` (big-endian, 128 bits) avança ceil(length / 16) blocos. */
void pkg_portable_aes128_ctr(const uint32_t rk[44], uint8_t counter[16], uint8_t *data, size_t length);
/* CBC-MAC sobre `blocks` blocos completos, acumulando em `state`. */
void pkg_portable_aes128_cbcmac(const uint32_t rk[44], uint8_t state[16], const uint8_t *data, size_t blocks);
void pkg_portable_aes128_cbc_encrypt(const uint32_t rk[44], const uint8_t iv[16], uint8_t *data, size_t blocks);
void pkg_portable_aes128_cbc_decrypt(const uint32_t ek[44], const uint8_t iv[16], uint8_t *data, size_t blocks);
void pkg_portable_aes128_encrypt(const uint32_t rk[44], const uint8_t in[16], uint8_t out[16]);
void pkg_portable_sha1_blocks(uint32_t h[5], const uint8_t *data, size_t blocks);
void pkg_portable_sha256_blocks(uint32_t h[8], const uint8_t *data, size_t blocks);

/*
 * Keystream Debug: SHA-1 de um bloco de 64 bytes cujas palavras 0..13 são fixas por tarefa e
 * 14..15 carregam o índice do bloco. `words` traz as 16 palavras (14 e 15 ignoradas) e `mid` o
 * estado após as rodadas 0..11, e mid14 após 0..13 no caminho portátil.
 */
void pkg_sha1_debug_prepare(const uint8_t qa[16], uint32_t words[16], uint32_t mid[5], uint32_t mid14[5]);
void pkg_portable_debug_xor(const uint32_t words[16], const uint32_t mid14[5], uint64_t block,
                            uint8_t *data, size_t length);

/* ---- Unidade ARMv8 Crypto (compilada com +crypto apenas em arm64; protegida em runtime) */

#if defined(__aarch64__)
#define PKG_HAVE_ARM64_UNIT 1
void pkg_arm64_aes128_encrypt(const uint8_t rk[176], const uint8_t in[16], uint8_t out[16]);
void pkg_arm64_aes128_ctr(const uint8_t rk[176], uint8_t counter[16], uint8_t *data, size_t length);
void pkg_arm64_aes128_cbcmac(const uint8_t rk[176], uint8_t state[16], const uint8_t *data, size_t blocks);
void pkg_arm64_aes128_cbc_encrypt(const uint8_t rk[176], const uint8_t iv[16], uint8_t *data, size_t blocks);
void pkg_arm64_aes128_cbc_decrypt(const uint8_t rk[176], const uint8_t iv[16], uint8_t *data, size_t blocks);
void pkg_arm64_sha1_blocks(uint32_t h[5], const uint8_t *data, size_t blocks);
void pkg_arm64_sha256_blocks(uint32_t h[8], const uint8_t *data, size_t blocks);
void pkg_arm64_debug_xor(const uint32_t words[16], const uint32_t mid[5], uint64_t block,
                         uint8_t *data, size_t length);
#endif

/*
 * ---- Keystream Debug em NEON padrão (armeabi-v7a com NEON e arm64-v8a sem HWCAP_SHA1).
 * Mesma assinatura de pkg_portable_debug_xor; protegido por detecção + autoteste em pkg_cpu.c.
 */
#if defined(__ARM_NEON) && (defined(__arm__) || defined(__aarch64__))
#define PKG_HAVE_NEON_DEBUG 1
void pkg_neon_debug_xor(const uint32_t words[16], const uint32_t mid14[5], uint64_t block,
                        uint8_t *data, size_t length);
#endif

#if defined(__x86_64__)
void pkg_x86_aes128_encrypt(const uint8_t rk[176], const uint8_t in[16], uint8_t out[16]);
void pkg_x86_aes128_ctr(const uint8_t rk[176], uint8_t counter[16], uint8_t *data, size_t length);
void pkg_x86_aes128_cbcmac(const uint8_t rk[176], uint8_t state[16], const uint8_t *data, size_t blocks);
void pkg_x86_aes128_cbc_encrypt(const uint8_t rk[176], const uint8_t iv[16], uint8_t *data, size_t blocks);
void pkg_x86_aes128_cbc_decrypt(const uint8_t rk[176], const uint8_t iv[16], uint8_t *data, size_t blocks);
#endif

/* ---- Despacho */
#if defined(__aarch64__)
#define PKG_AES_FN(op) pkg_arm64_aes128_##op
#elif defined(__x86_64__)
#define PKG_AES_FN(op) pkg_x86_aes128_##op
#endif

struct debug_context {
    uint32_t words[16];
    uint32_t mid[5], mid14[5];
    uint64_t start_block;
    bool hw;
    bool neon;
};

void pkg_debug_init(struct debug_context *context, const uint8_t qa[16], uint64_t start_block);
void pkg_debug_transform(const void *argument, size_t first_block, uint8_t *data, size_t length);

bool pkg_use_hw_aes(void);
bool pkg_use_hw_sha1(void);
bool pkg_use_hw_sha2(void);
/* Caminho NEON do Debug XOR validado e não forçado ao portátil (diagnóstico interno, fora do JNI). */
bool pkg_use_neon_debug(void);

#endif
