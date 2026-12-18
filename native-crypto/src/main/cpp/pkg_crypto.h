#ifndef PKG_CRYPTO_H
#define PKG_CRYPTO_H

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

/* ------------------------------------------------------------------ API de uso único */

void pkg_sha1(const uint8_t *data, size_t length, uint8_t digest[20]);
void pkg_sha256(const uint8_t *data, size_t length, uint8_t digest[32]);
void pkg_debug_xor_buffer(const uint8_t qa[16], uint64_t start_block,
                          uint8_t *data, size_t length, unsigned num_threads);
void pkg_aes128_ctr_xor(const uint8_t key[16], const uint8_t iv[16],
                        uint64_t start_block, uint8_t *data, size_t length,
                        unsigned num_threads);
/* AES-128-CBC por setor de 2048 B com IV = LBA big-endian (bytes 8..15). */
void pkg_aes128_cbc_sectors(const uint8_t key[16], uint64_t start_lba,
                            uint8_t *data, size_t sector_count, bool encrypt,
                            unsigned num_threads);
/* IV nulo seleciona Debug XOR em cada uma das duas etapas. */
void pkg_dual_xor_buffer(const uint8_t src_key_or_qa[16], const uint8_t *src_iv,
                         const uint8_t dst_key_or_qa[16], const uint8_t *dst_iv,
                         uint64_t start_block, uint8_t *data, size_t length,
                         unsigned num_threads);
void pkg_aes128_cmac(const uint8_t key[16], const uint8_t *data, size_t length,
                     uint8_t mac[16]);

/* Curve parameters in P, A, B, N, Gx, Gy, d, Qx, Qy order, each big-endian. */
enum { PKG_HAN_PARAMETERS_SIZE = 9 * 20 };
bool pkg_han_ecdsa_sign(const uint8_t parameters[PKG_HAN_PARAMETERS_SIZE],
                        const uint8_t hash[20], uint8_t signature[40]);
bool pkg_han_ecdsa_verify(const uint8_t parameters[PKG_HAN_PARAMETERS_SIZE],
                          const uint8_t hash[20], const uint8_t signature[40]);

/*
 * Ed25519 puro (RFC 8032 §5.1.7), somente verificação. Rejeita S >= L, codificações não canônicas
 * (y >= p) de A e R, pontos fora da curva e pontos de pequena ordem. `message` pode ser NULL
 * quando `message_len` é 0.
 */
bool pkg_ed25519_verify(const uint8_t public_key[32], const uint8_t *message, size_t message_len,
                        const uint8_t signature[64]);

/* ------------------------------------------------------------------ Streaming */

typedef struct {
    uint32_t h[5];
    uint32_t buffered;
    uint64_t total;
    uint8_t buffer[64];
} pkg_sha1_ctx;

void pkg_sha1_init(pkg_sha1_ctx *ctx);
void pkg_sha1_update(pkg_sha1_ctx *ctx, const uint8_t *data, size_t length);
/* Finaliza uma cópia do estado: o contexto continua aceitando update(). */
void pkg_sha1_snapshot(const pkg_sha1_ctx *ctx, uint8_t digest[20]);
/* Finaliza e reinicia o contexto. */
void pkg_sha1_final(pkg_sha1_ctx *ctx, uint8_t digest[20]);

typedef struct {
    uint32_t h[8];
    uint32_t buffered;
    uint64_t total;
    uint8_t buffer[64];
} pkg_sha256_ctx;

void pkg_sha256_init(pkg_sha256_ctx *ctx);
void pkg_sha256_update(pkg_sha256_ctx *ctx, const uint8_t *data, size_t length);
/* Finaliza uma cópia do estado: o contexto continua aceitando update(). */
void pkg_sha256_snapshot(const pkg_sha256_ctx *ctx, uint8_t digest[32]);
/* Finaliza e reinicia o contexto. */
void pkg_sha256_final(pkg_sha256_ctx *ctx, uint8_t digest[32]);

/* Agenda de chaves AES-128: palavras big-endian (tabelas T) e bytes (instruções de hardware). */
typedef struct {
    uint32_t rk[44];
    uint8_t rk_bytes[176];
} pkg_aes128_key;

void pkg_aes128_expand(const uint8_t key[16], pkg_aes128_key *schedule);
void pkg_aes128_encrypt(const pkg_aes128_key *schedule, const uint8_t in[16], uint8_t out[16]);

typedef struct {
    pkg_aes128_key key;
    uint8_t k1[16];
    uint8_t k2[16];
    uint8_t state[16];
    uint8_t pending[16];
    uint32_t pending_length;
} pkg_cmac_ctx;

void pkg_cmac_init(pkg_cmac_ctx *ctx, const uint8_t key[16]);
void pkg_cmac_update(pkg_cmac_ctx *ctx, const uint8_t *data, size_t length);
void pkg_cmac_final(pkg_cmac_ctx *ctx, uint8_t mac[16]);

/* ------------------------------------------------------------------ Aceleração por hardware */

enum {
    PKG_HW_AES = 1u << 0,
    PKG_HW_SHA1 = 1u << 1,
    PKG_HW_SHA2 = 1u << 2,
};

/*
 * Recursos de hardware ativos (detectados por getauxval ou CPUID e validados por autoteste na primeira
 * chamada). Retorna 0 quando apenas o caminho portátil está em uso.
 */
unsigned pkg_hw_features(void);
enum { PKG_HW_ARCH_NONE = 0, PKG_HW_ARCH_ARM64 = 1, PKG_HW_ARCH_X86_64 = 2 };
unsigned pkg_hw_arch(void);
/* Recursos anunciados pelo processador, antes do autoteste (diagnóstico/testes). */
unsigned pkg_hw_detected(void);
/* Força o caminho portátil (testes de paridade); false volta a usar o hardware validado. */
void pkg_crypto_force_portable(bool portable);

/* ------------------------------------------------------------------ Paralelismo */

/* Particionador de blocos de 16 bytes compartilhado pelas duas cifras de fluxo. */
typedef void (*pkg_block_transform)(const void *context, size_t first_block,
                                    uint8_t *data, size_t length);
void pkg_transform_blocks(pkg_block_transform transform, const void *context,
                          uint8_t *data, size_t length, unsigned num_threads);
typedef void (*pkg_sector_transform)(const void *context, size_t first_sector,
                                     uint8_t *data, size_t sector_count);
void pkg_transform_sectors(pkg_sector_transform transform, const void *context,
                           uint8_t *data, size_t sector_count, unsigned num_threads);
/* Encerra os workers persistentes (somente quando nenhuma chamada está em andamento). */
void pkg_thread_pool_shutdown(void);

#endif
