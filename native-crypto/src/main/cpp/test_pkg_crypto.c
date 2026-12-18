#include "pkg_crypto.h"
#include "pkg_crypto_internal.h"

#include <errno.h>
#include <pthread.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#define CHECK(condition) do { \
    if (!(condition)) { \
        fprintf(stderr, "FALHA %s:%d: %s\n", __FILE__, __LINE__, #condition); \
        return false; \
    } \
} while (0)

static void decode_hex(const char *hex, uint8_t *output, size_t length)
{
    static const char digits[] = "0123456789abcdef";
    for (size_t i = 0; i < length; ++i) {
        unsigned hi = (unsigned)(strchr(digits, hex[2 * i]) - digits);
        unsigned lo = (unsigned)(strchr(digits, hex[2 * i + 1]) - digits);
        output[i] = (uint8_t)((hi << 4) | lo);
    }
}

static bool equals_hex(const uint8_t *actual, size_t length, const char *hex)
{
    static const char digits[] = "0123456789abcdef";
    if (strlen(hex) != length * 2) {
        return false;
    }
    for (size_t i = 0; i < length; ++i) {
        if (hex[i * 2] != digits[actual[i] >> 4] || hex[i * 2 + 1] != digits[actual[i] & 15]) {
            return false;
        }
    }
    return true;
}

static bool test_sha1(void)
{
    static const char message[] = "abcdbcdecdefdefgefghfghighijhijkijkljklmklmnlmnomnopnopq";
    uint8_t digest[20];
    pkg_sha1(NULL, 0, digest);
    CHECK(equals_hex(digest, sizeof(digest), "da39a3ee5e6b4b0d3255bfef95601890afd80709"));
    pkg_sha1((const uint8_t *)"abc", 3, digest);
    CHECK(equals_hex(digest, sizeof(digest), "a9993e364706816aba3e25717850c26c9cd0d89d"));
    pkg_sha1((const uint8_t *)message, strlen(message), digest);
    CHECK(equals_hex(digest, sizeof(digest), "84983e441c3bd26ebaae4aa1f95129e5e54670f1"));
    uint8_t *million = malloc(1000000);
    CHECK(million != NULL);
    memset(million, 'a', 1000000);
    pkg_sha1(million, 1000000, digest);
    free(million);
    CHECK(equals_hex(digest, sizeof(digest), "34aa973cd4c4daa4f61eeb2bdbad27316534016f"));
    puts("OK SHA-1: vazio e três vetores RFC 3174");
    return true;
}

static bool test_sha256(void)
{
    static const char message[] = "abcdbcdecdefdefgefghfghighijhijkijkljklmklmnlmnomnopnopq";
    uint8_t digest[32];
    pkg_sha256(NULL, 0, digest);
    CHECK(equals_hex(digest, sizeof(digest), "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"));
    pkg_sha256((const uint8_t *)"abc", 3, digest);
    CHECK(equals_hex(digest, sizeof(digest), "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"));
    pkg_sha256((const uint8_t *)message, strlen(message), digest);
    CHECK(equals_hex(digest, sizeof(digest), "248d6a61d20638b8e5c026930c3e6039a33ce45964ff2167f6ecedd419db06c1"));

    uint8_t *million = malloc(1000000);
    CHECK(million != NULL);
    memset(million, 'a', 1000000);
    pkg_sha256(million, 1000000, digest);
    free(million);
    CHECK(equals_hex(digest, sizeof(digest), "cdc76e5c9914fb9281a1c7e284d73e67f1809a48a497200e046d39ccc7112cd0"));

    /* Streaming com múltiplos cortes (incluindo limites 55, 56, 63, 64, 65), snapshot e reuso. */
    enum { stream_len = 200000 };
    uint8_t *data = malloc(stream_len);
    CHECK(data != NULL);
    for (size_t i = 0; i < stream_len; ++i) {
        data[i] = (uint8_t)(i * 31 + 17);
    }
    static const size_t cuts[] = {0, 1, 55, 56, 63, 64, 65, 119, 128, 4096, 65537};
    bool ok = true;
    for (size_t c = 0; c < sizeof(cuts) / sizeof(cuts[0]) && ok; ++c) {
        pkg_sha256_ctx ctx;
        pkg_sha256_init(&ctx);
        uint8_t expected_head[32], snapshot[32], expected_full[32], full[32];
        const size_t cut = cuts[c];
        size_t done = 0, step = 1;
        while (done < cut) {
            size_t n = cut - done < step ? cut - done : step;
            pkg_sha256_update(&ctx, data + done, n);
            done += n;
            step = step * 3 + 1;
        }
        pkg_sha256(data, cut, expected_head);
        pkg_sha256_snapshot(&ctx, snapshot);
        ok = ok && memcmp(snapshot, expected_head, 32) == 0;
        pkg_sha256_snapshot(&ctx, snapshot);
        ok = ok && memcmp(snapshot, expected_head, 32) == 0;
        pkg_sha256_update(&ctx, data + cut, stream_len - cut);
        pkg_sha256_final(&ctx, full);
        pkg_sha256(data, stream_len, expected_full);
        ok = ok && memcmp(full, expected_full, 32) == 0;
        /* Após final o contexto continua pronto para reuso. */
        pkg_sha256_update(&ctx, (const uint8_t *)"abc", 3);
        pkg_sha256_final(&ctx, full);
        ok = ok && equals_hex(full, 32, "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad");
    }

    /* Paridade portátil vs despacho padrão/HW em tamanhos variados. */
    static const size_t sizes[] = {0, 55, 56, 64, 128, 4097, stream_len};
    for (size_t i = 0; i < sizeof(sizes) / sizeof(sizes[0]) && ok; ++i) {
        uint8_t d_hw[32], d_sw[32];
        pkg_crypto_force_portable(false);
        pkg_sha256(data, sizes[i], d_hw);
        pkg_crypto_force_portable(true);
        pkg_sha256(data, sizes[i], d_sw);
        pkg_crypto_force_portable(false);
        ok = ok && memcmp(d_hw, d_sw, 32) == 0;
    }
    free(data);
    CHECK(ok);
    puts("OK SHA-256: vetores FIPS 180-4, streaming com snapshot/reuso e paridade HW/portátil");
    return true;
}

static bool test_cmac(void)
{
    uint8_t key[16], message[64], mac[16];
    decode_hex("2b7e151628aed2a6abf7158809cf4f3c", key, sizeof(key));
    decode_hex("6bc1bee22e409f96e93d7e117393172aae2d8a571e03ac9c9eb76fac45af8e51"
               "30c81c46a35ce411e5fbc1191a0a52eff69f2445df4f9b17ad2b417be66c3710",
               message, sizeof(message));
    pkg_aes128_cmac(key, NULL, 0, mac);
    CHECK(equals_hex(mac, sizeof(mac), "bb1d6929e95937287fa37d129b756746"));
    pkg_aes128_cmac(key, message, 16, mac);
    CHECK(equals_hex(mac, sizeof(mac), "070a16b46b4d4144f79bdd9dd04a287c"));
    pkg_aes128_cmac(key, message, 40, mac);
    CHECK(equals_hex(mac, sizeof(mac), "dfa66747de9ae63030ca32611497c827"));
    pkg_aes128_cmac(key, message, 64, mac);
    CHECK(equals_hex(mac, sizeof(mac), "51f0bebf7e3b9d92fc49741779363cfe"));

    uint8_t header[128];
    decode_hex("7f504b4780000001000000c000000008000000c0000000270000000005defac0"
               "00000000000001800000000005def8e05550323035342d4e5055423330333733"
               "5f30302d4c494d424f47414d455041434b303031000000000000000000000000"
               "7edc1d10095a981d6348afec31375567ce7e0e4f99cdef3ae06b2e4a8dc49de0",
               header, sizeof(header));
    decode_hex("2e7b71d7c9c9a14ea3221f188828b8f8", key, sizeof(key));
    pkg_aes128_cmac(key, header, sizeof(header), mac);
    CHECK(equals_hex(mac, sizeof(mac), "de0ed73506728e700e190fbf2023f8fe"));
    puts("OK AES-128-CMAC: quatro vetores RFC 4493 e CMAC do cabeçalho real");
    return true;
}

static bool test_ctr_vector(void)
{
    uint8_t key[16], iv[16], data[64];
    decode_hex("2b7e151628aed2a6abf7158809cf4f3c", key, sizeof(key));
    decode_hex("f0f1f2f3f4f5f6f7f8f9fafbfcfdfeff", iv, sizeof(iv));
    decode_hex("6bc1bee22e409f96e93d7e117393172aae2d8a571e03ac9c9eb76fac45af8e51"
               "30c81c46a35ce411e5fbc1191a0a52eff69f2445df4f9b17ad2b417be66c3710",
               data, sizeof(data));
    pkg_aes128_ctr_xor(key, iv, 0, data, sizeof(data), 1);
    CHECK(equals_hex(data, sizeof(data),
                     "874d6191b620e3261bef6864990db6ce9806f66b7970fdff8617187bb9fffdff"
                     "5ae4df3edbd5d35e5b4f09020db03eab1e031dda2fbe03d1792170a0f3009cee"));

    memset(iv, 0xff, sizeof(iv));
    memset(data, 0, sizeof(data));
    pkg_aes128_ctr_xor(key, iv, 1, data, 32, 1);
    memset(iv, 0, sizeof(iv));
    pkg_aes128_ctr_xor(key, iv, 0, data, 32, 1);
    CHECK(equals_hex(data, 32, "0000000000000000000000000000000000000000000000000000000000000000"));

    /* The second block crosses bit 63 of the block index. */
    memset(data, 0, sizeof(data));
    pkg_aes128_ctr_xor(key, iv, UINT64_MAX, data, 32, 1);
    iv[7] = 1;
    pkg_aes128_ctr_xor(key, iv, 0, data + 16, 16, 1);
    CHECK(equals_hex(data + 16, 16, "00000000000000000000000000000000"));
    puts("OK AES-128-CTR: vetor NIST SP 800-38A e carry de 64/128 bits");
    return true;
}

static void xor_stream(bool aes, const uint8_t key[16], const uint8_t iv[16],
                       uint64_t first_block, uint8_t *data, size_t length, unsigned threads)
{
    if (aes) {
        pkg_aes128_ctr_xor(key, iv, first_block, data, length, threads);
    } else {
        pkg_debug_xor_buffer(key, first_block, data, length, threads);
    }
}

static bool test_stream(bool aes)
{
    enum { length = 1024 * 1024 + 21, seek = 1337 * 16, excerpt = 37 };
    uint8_t key[16], iv[16], window[excerpt];
    decode_hex("3829e373960d103e1290ac2b12e9e40a", key, sizeof(key));
    decode_hex("30c81c46a35ce411fffffffffffedcba", iv, sizeof(iv));
    uint8_t *buffers = malloc(2 * length);
    CHECK(buffers != NULL);
    uint8_t *single = buffers;
    uint8_t *parallel = buffers + length;
    for (size_t i = 0; i < length; ++i) {
        single[i] = parallel[i] = (uint8_t)(i * 13);
    }
    memcpy(window, single + seek, sizeof(window));
    xor_stream(aes, key, iv, 123, single, length, 1);
    xor_stream(aes, key, iv, 123, parallel, length, 4);
    xor_stream(aes, key, iv, 123 + seek / 16, window, sizeof(window), 4);
    bool same = memcmp(single, parallel, length) == 0 &&
                memcmp(single + seek, window, sizeof(window)) == 0;
    xor_stream(aes, key, iv, 123, parallel, length, 4);
    for (size_t i = 0; i < length; ++i) {
        same = same && parallel[i] == (uint8_t)(i * 13);
    }
    free(buffers);
    CHECK(same);
    printf("OK %s: 1 vs. 4 threads, seek, cauda parcial e round-trip\n",
           aes ? "AES-128-CTR" : "Debug XOR");
    return true;
}

static void fill_bytes(uint8_t *data, size_t length, uint32_t seed)
{
    for (size_t i = 0; i < length; ++i) {
        seed = seed * 1103515245U + 12345U;
        data[i] = (uint8_t)(seed >> 16);
    }
}

static bool test_sha1_streaming(void)
{
    enum { length = 200000 };
    uint8_t *data = malloc(length);
    CHECK(data != NULL);
    fill_bytes(data, length, 7);
    static const size_t cuts[] = {0, 1, 63, 64, 65, 127, 128, 1000, 4096, 65537};
    bool ok = true;
    for (size_t c = 0; c < sizeof(cuts) / sizeof(cuts[0]) && ok; ++c) {
        pkg_sha1_ctx ctx;
        pkg_sha1_init(&ctx);
        uint8_t expected_head[20], snapshot[20], expected_full[20], full[20];
        const size_t cut = cuts[c];
        /* Atualizações irregulares até o corte, snapshot no meio, depois o restante. */
        size_t done = 0, step = 1;
        while (done < cut) {
            size_t n = cut - done < step ? cut - done : step;
            pkg_sha1_update(&ctx, data + done, n);
            done += n;
            step = step * 3 + 1;
        }
        pkg_sha1(data, cut, expected_head);
        pkg_sha1_snapshot(&ctx, snapshot);
        ok = ok && memcmp(snapshot, expected_head, 20) == 0;
        pkg_sha1_snapshot(&ctx, snapshot);
        ok = ok && memcmp(snapshot, expected_head, 20) == 0;
        pkg_sha1_update(&ctx, data + cut, length - cut);
        pkg_sha1_final(&ctx, full);
        pkg_sha1(data, length, expected_full);
        ok = ok && memcmp(full, expected_full, 20) == 0;
        /* Após final o contexto é reiniciado e reutilizável. */
        pkg_sha1_update(&ctx, (const uint8_t *)"abc", 3);
        pkg_sha1_final(&ctx, full);
        ok = ok && equals_hex(full, 20, "a9993e364706816aba3e25717850c26c9cd0d89d");
    }
    free(data);
    CHECK(ok);
    puts("OK SHA-1 streaming: cortes irregulares, snapshot no meio, continuação, final e reuso");
    return true;
}

static bool test_cmac_streaming(void)
{
    uint8_t key[16], message[64], mac[16];
    decode_hex("2b7e151628aed2a6abf7158809cf4f3c", key, sizeof(key));
    decode_hex("6bc1bee22e409f96e93d7e117393172aae2d8a571e03ac9c9eb76fac45af8e51"
               "30c81c46a35ce411e5fbc1191a0a52eff69f2445df4f9b17ad2b417be66c3710",
               message, sizeof(message));
    static const struct { size_t length; const char *mac; } vectors[] = {
        {0, "bb1d6929e95937287fa37d129b756746"},
        {16, "070a16b46b4d4144f79bdd9dd04a287c"},
        {40, "dfa66747de9ae63030ca32611497c827"},
        {64, "51f0bebf7e3b9d92fc49741779363cfe"},
    };
    pkg_cmac_ctx ctx;
    pkg_cmac_init(&ctx, key);
    for (size_t v = 0; v < 4; ++v) {
        /* Todos os cortes possíveis em duas partes, cruzando fronteiras de 16 bytes. */
        for (size_t cut = 0; cut <= vectors[v].length; ++cut) {
            pkg_cmac_update(&ctx, message, cut);
            pkg_cmac_update(&ctx, message + cut, vectors[v].length - cut);
            pkg_cmac_final(&ctx, mac);
            CHECK(equals_hex(mac, 16, vectors[v].mac));
        }
        /* Byte a byte. */
        for (size_t i = 0; i < vectors[v].length; ++i) {
            pkg_cmac_update(&ctx, message + i, 1);
        }
        pkg_cmac_final(&ctx, mac);
        CHECK(equals_hex(mac, 16, vectors[v].mac));
    }

    uint8_t header[128];
    decode_hex("7f504b4780000001000000c000000008000000c0000000270000000005defac0"
               "00000000000001800000000005def8e05550323035342d4e5055423330333733"
               "5f30302d4c494d424f47414d455041434b303031000000000000000000000000"
               "7edc1d10095a981d6348afec31375567ce7e0e4f99cdef3ae06b2e4a8dc49de0",
               header, sizeof(header));
    decode_hex("2e7b71d7c9c9a14ea3221f188828b8f8", key, sizeof(key));
    static const size_t pieces[] = {1, 15, 16, 17, 31, 48};
    pkg_cmac_init(&ctx, key);
    size_t done = 0;
    for (size_t i = 0; done < sizeof(header); i = (i + 1) % 6) {
        size_t n = sizeof(header) - done < pieces[i] ? sizeof(header) - done : pieces[i];
        pkg_cmac_update(&ctx, header + done, n);
        done += n;
    }
    pkg_cmac_final(&ctx, mac);
    CHECK(equals_hex(mac, 16, "de0ed73506728e700e190fbf2023f8fe"));

    enum { big = 1 << 20 };
    uint8_t *data = malloc(big + 3);
    CHECK(data != NULL);
    fill_bytes(data, big + 3, 11);
    uint8_t one_shot[16];
    pkg_aes128_cmac(key, data, big + 3, one_shot);
    pkg_cmac_init(&ctx, key);
    for (size_t off = 0, step = 7; off < big + 3; step = step * 2 + 9) {
        size_t n = big + 3 - off < step ? big + 3 - off : step;
        pkg_cmac_update(&ctx, data + off, n);
        off += n;
    }
    pkg_cmac_final(&ctx, mac);
    free(data);
    CHECK(memcmp(mac, one_shot, 16) == 0);
    puts("OK AES-128-CMAC streaming: RFC 4493 em todos os cortes, byte a byte, cabeçalho real e 1 MiB");
    return true;
}

/* Referência direta do keystream Debug: SHA-1 completo do bloco de 64 bytes, sem pré-cálculo. */
static bool test_debug_reference(void)
{
    uint8_t qa[16];
    fill_bytes(qa, sizeof(qa), 5);
    enum { blocks = 41 };
    uint8_t expected[blocks * 16 - 3], actual[blocks * 16 - 3];
    fill_bytes(expected, sizeof(expected), 9);
    memcpy(actual, expected, sizeof(actual));
    const uint64_t first = 0x00000000fffffff0ULL; /* cruza a fronteira de 32 bits do índice */
    uint8_t input[64] = {0}, digest[20];
    memcpy(input, qa, 8);
    memcpy(input + 8, qa, 8);
    memcpy(input + 16, qa + 8, 8);
    memcpy(input + 24, qa + 8, 8);
    for (size_t b = 0; b < blocks; ++b) {
        const uint64_t index = first + b;
        for (unsigned i = 0; i < 8; ++i) {
            input[56 + i] = (uint8_t)(index >> (56 - 8 * i));
        }
        pkg_sha1(input, sizeof(input), digest);
        for (size_t i = 0; i < 16 && b * 16 + i < sizeof(expected); ++i) {
            expected[b * 16 + i] ^= digest[i];
        }
    }
    pkg_crypto_force_portable(true);
    pkg_debug_xor_buffer(qa, first, actual, sizeof(actual), 1);
    pkg_crypto_force_portable(false);
    CHECK(memcmp(actual, expected, sizeof(actual)) == 0);
    puts("OK Debug XOR: palavras/agenda pré-calculadas == SHA-1 de referência por bloco");
    return true;
}

/*
 * Caminho NEON do Debug XOR vs portátil escalar: carry de 32 -> 64 bits dentro e entre grupos de
 * quatro pistas, volta de 64 bits, alinhamentos ímpares, caudas e prioridade do SHA-1 de hardware.
 */
static bool test_neon_debug(void)
{
#if defined(PKG_HAVE_NEON_DEBUG)
    uint8_t qa[16];
    fill_bytes(qa, sizeof(qa), 61);
    uint32_t words[16], mid[5], mid14[5];
    pkg_sha1_debug_prepare(qa, words, mid, mid14);
    static const uint64_t starts[] = {
        0, 0x00000001fffffffeULL, 0x00000000fffffffcULL, 0x00000000fffffffdULL, 0x00000000ffffffffULL,
        0x7fffffffffffffffULL, UINT64_MAX - 2,
    };
    static const size_t sizes[] = {0, 1, 15, 16, 17, 48, 63, 64, 65, 127, 128, 129, 191, 256, 4096 + 7, 65536 + 33};
    enum { capacity = 65536 + 33 + 8 };
    uint8_t *neon = malloc(capacity), *portable = malloc(capacity);
    CHECK(neon && portable);
    bool ok = true;
    for (size_t s = 0; s < sizeof(starts) / sizeof(*starts) && ok; ++s) {
        for (size_t n = 0; n < sizeof(sizes) / sizeof(*sizes) && ok; ++n) {
            for (unsigned align = 0; align < 4 && ok; ++align) {
                const size_t length = sizes[n];
                fill_bytes(neon, length + 8, (uint32_t)(s * 131 + n));
                memcpy(portable, neon, length + 8);
                pkg_neon_debug_xor(words, mid14, starts[s], neon + 1 + align, length);
                pkg_portable_debug_xor(words, mid14, starts[s], portable + 1 + align, length);
                ok = memcmp(neon, portable, length + 8) == 0;
            }
        }
    }
    free(neon);
    free(portable);
    CHECK(ok);

    /* Despacho: SHA-1 de hardware tem prioridade; force_portable desliga o NEON. */
    struct debug_context context;
    pkg_debug_init(&context, qa, 0);
    CHECK(!(context.hw && context.neon));
    CHECK(context.neon == (!pkg_use_hw_sha1() && pkg_use_neon_debug()));
    pkg_crypto_force_portable(true);
    CHECK(!pkg_use_neon_debug());
    pkg_debug_init(&context, qa, 0);
    CHECK(!context.hw && !context.neon);
    pkg_crypto_force_portable(false);
    printf("OK Debug XOR NEON == portátil (carry 32/64 bits, alinhamentos, caudas); ativo=%d, despacho=%s\n",
           pkg_use_neon_debug(), pkg_use_hw_sha1() ? "SHA-1 HW" : pkg_use_neon_debug() ? "NEON" : "portátil");
#else
    CHECK(!pkg_use_neon_debug());
    puts("IGNORADO Debug XOR NEON: ABI sem NEON (paridade coberta pelo despacho portátil)");
#endif
    return true;
}

static bool test_aes_carry(void)
{
#if defined(__x86_64__)
    CHECK(pkg_hw_features() == (pkg_hw_detected() & PKG_HW_AES));
    CHECK(pkg_hw_arch() == (pkg_hw_features() ? PKG_HW_ARCH_X86_64 : PKG_HW_ARCH_NONE));
#endif
    uint8_t key[16], iv[16], data[2][16 * 23 + 5], enc[2][16], mac[2][16];
    fill_bytes(key, sizeof(key), 91);
    pkg_aes128_key schedule;
    pkg_aes128_expand(key, &schedule);
    for (unsigned wrap = 0; wrap < 4; ++wrap) {
        memset(iv, 0xff, sizeof(iv));
        if (!(wrap & 1)) iv[7] = 0x34;
        iv[15] = (wrap & 2) ? 0xf8 : 0xfa;
        for (unsigned i = 0; i < 2; ++i) {
            pkg_crypto_force_portable(i == 0);
            fill_bytes(data[i], sizeof(data[i]), 17);
            pkg_aes128_encrypt(&schedule, iv, enc[i]);
            pkg_aes128_cmac(key, data[i], sizeof(data[i]), mac[i]);
            pkg_aes128_ctr_xor(key, iv, 0, data[i], sizeof(data[i]), 1);
        }
        CHECK(!memcmp(enc[0], enc[1], sizeof(enc[0])));
        CHECK(!memcmp(mac[0], mac[1], sizeof(mac[0])));
        CHECK(!memcmp(data[0], data[1], sizeof(data[0])));
    }
    puts("OK AES, CMAC e CTR com carry de 64 e 128 bits");
    return true;
}

static bool test_cbc_sectors(void)
{
    static const uint8_t key[16] = {
        0x2b, 0x7e, 0x15, 0x16, 0x28, 0xae, 0xd2, 0xa6,
        0xab, 0xf7, 0x15, 0x88, 0x09, 0xcf, 0x4f, 0x3c
    };
    pkg_aes128_key schedule;
    pkg_aes128_expand(key, &schedule);

    enum { sectors = 70, bytes = sectors * 2048 };
    const uint64_t start_lba = 0x102030ULL;
    uint8_t *plain = malloc(bytes);
    uint8_t *work1 = malloc(bytes);
    uint8_t *work4 = malloc(bytes);
    uint8_t *ref = malloc(bytes);
    CHECK(plain && work1 && work4 && ref);
    fill_bytes(plain, bytes, 0xA55A0123U);
    memcpy(work1, plain, bytes);
    memcpy(work4, plain, bytes);

    /* Referência CBC setor a setor via AES-128 bloco único. */
    for (size_t s = 0; s < sectors; ++s) {
        uint8_t iv[16] = {0};
        const uint64_t lba = start_lba + (uint64_t)s;
        for (unsigned i = 0; i < 8; ++i) {
            iv[8 + i] = (uint8_t)(lba >> ((7 - i) * 8));
        }
        uint8_t prev[16];
        memcpy(prev, iv, 16);
        for (size_t b = 0; b < 128; ++b) {
            const size_t off = s * 2048 + b * 16;
            uint8_t block[16];
            for (unsigned i = 0; i < 16; ++i) {
                block[i] = plain[off + i] ^ prev[i];
            }
            pkg_aes128_encrypt(&schedule, block, ref + off);
            memcpy(prev, ref + off, 16);
        }
    }

    pkg_crypto_force_portable(false);
    pkg_aes128_cbc_sectors(key, start_lba, work1, sectors, true, 1);
    pkg_aes128_cbc_sectors(key, start_lba, work4, sectors, true, 4);
    CHECK(!memcmp(work1, ref, bytes));
    CHECK(!memcmp(work4, ref, bytes));

    pkg_aes128_cbc_sectors(key, start_lba, work1, sectors, false, 1);
    pkg_aes128_cbc_sectors(key, start_lba, work4, sectors, false, 4);
    CHECK(!memcmp(work1, plain, bytes));
    CHECK(!memcmp(work4, plain, bytes));

    /* Paridade explícita HW x portátil. */
    pkg_crypto_force_portable(true);
    memcpy(work1, plain, bytes);
    pkg_aes128_cbc_sectors(key, start_lba, work1, sectors, true, 1);
    CHECK(!memcmp(work1, ref, bytes));
    pkg_aes128_cbc_sectors(key, start_lba, work1, sectors, false, 4);
    CHECK(!memcmp(work1, plain, bytes));
    pkg_crypto_force_portable(false);

    free(plain);
    free(work1);
    free(work4);
    free(ref);
    puts("OK AES-128-CBC por setor (referencia, 1 vs 4 threads, HW vs portatil)");
    return true;
}

static bool test_dual(void)
{
    const size_t sizes[] = {0, 1, 15, 16, 31, 4095, 4096, 4097, 16383, 16384, 16385, 300 * 1024 + 39};
    const size_t capacity = sizes[sizeof(sizes) / sizeof(*sizes) - 1] + 2;
    uint8_t *actual = malloc(capacity), *expected = malloc(capacity);
    CHECK(actual && expected);
    uint8_t a[16], b[16], iv[16], other[16];
    fill_bytes(a, 16, 71);
    fill_bytes(b, 16, 72);
    memset(iv, 0xff, 16);
    fill_bytes(other, 16, 73);
    const uint64_t start = UINT64_MAX - 256;
    for (unsigned mode = 0; mode < 4; ++mode) {
        const uint8_t *src = mode & 1 ? iv : NULL;
        const uint8_t *dst = mode & 2 ? other : NULL;
        for (size_t i = 0; i < sizeof(sizes) / sizeof(*sizes); ++i) {
            const size_t n = sizes[i];
            fill_bytes(expected, n + 2, 19);
            xor_stream(src != NULL, a, src, start, expected + 1, n, 1);
            xor_stream(dst != NULL, b, dst, start, expected + 1, n, 1);
            for (unsigned threads = 1; threads <= 4; threads += 3) {
                fill_bytes(actual, n + 2, 19);
                pkg_dual_xor_buffer(a, src, b, dst, start, actual + 1, n, threads);
                CHECK(!memcmp(actual, expected, n + 2));
                pkg_dual_xor_buffer(a, src, a, src, start, actual + 1, n, threads);
                CHECK(!memcmp(actual, expected, n + 2));
            }
        }
    }
    free(actual);
    free(expected);
    puts("OK Dual-XOR, quatro combinações, identidade, seek, caudas e paralelismo");
    return true;
}

static bool test_hw_parity(void)
{
    const unsigned features = pkg_hw_features();
    printf("INFO aceleração por hardware: detectada=0x%x ativa=0x%x\n", pkg_hw_detected(), features);
    enum { length = 3 * 1024 * 1024 + 9 };
    uint8_t *buffers = malloc(4 * (size_t)length);
    CHECK(buffers != NULL);
    uint8_t *hw = buffers, *sw = buffers + length, *hw_debug = buffers + 2 * length, *sw_debug = buffers + 3 * length;
    fill_bytes(hw, length, 21);
    memcpy(sw, hw, length);
    memcpy(hw_debug, hw, length);
    memcpy(sw_debug, hw, length);
    uint8_t key[16], iv[16], hw_digest[20], sw_digest[20], hw_mac[16], sw_mac[16];
    fill_bytes(key, 16, 1);
    fill_bytes(iv, 16, 2);
    memset(iv + 8, 0xff, 7);

    pkg_crypto_force_portable(false);
    pkg_aes128_ctr_xor(key, iv, 77, hw, length, 4);
    pkg_debug_xor_buffer(key, 77, hw_debug, length, 4);
    pkg_sha1(hw, length, hw_digest);
    pkg_aes128_cmac(key, hw, length, hw_mac);

    pkg_crypto_force_portable(true);
    pkg_aes128_ctr_xor(key, iv, 77, sw, length, 4);
    pkg_debug_xor_buffer(key, 77, sw_debug, length, 4);
    pkg_sha1(sw, length, sw_digest);
    pkg_aes128_cmac(key, sw, length, sw_mac);
    pkg_crypto_force_portable(false);

    bool same = memcmp(hw, sw, length) == 0 && memcmp(hw_debug, sw_debug, length) == 0 &&
                memcmp(hw_digest, sw_digest, 20) == 0 && memcmp(hw_mac, sw_mac, 16) == 0;
    free(buffers);
    CHECK(same);
    if (features != 0) {
        puts("OK paridade portátil vs hardware: CTR, Debug XOR, SHA-1 e CMAC idênticos em 3 MiB");
    } else {
        puts("OK paridade portátil vs despacho padrão (sem aceleração neste host)");
    }
    return true;
}

struct concurrent_job {
    const uint8_t *expected;
    size_t length;
    bool aes;
    bool ok;
};

static void *concurrent_worker(void *argument)
{
    struct concurrent_job *job = argument;
    uint8_t key[16], iv[16];
    fill_bytes(key, 16, 31);
    fill_bytes(iv, 16, 32);
    uint8_t *data = malloc(job->length);
    job->ok = data != NULL;
    for (unsigned round = 0; round < 6 && job->ok; ++round) {
        memset(data, 0, job->length);
        if (job->aes) {
            pkg_aes128_ctr_xor(key, iv, 5, data, job->length, 4 + round % 3);
        } else {
            pkg_debug_xor_buffer(key, 5, data, job->length, 4 + round % 3);
        }
        job->ok = memcmp(data, job->expected, job->length) == 0;
    }
    free(data);
    return NULL;
}

static bool test_thread_pool(void)
{
    enum { length = 1024 * 1024 + 7, workers = 6 };
    uint8_t key[16], iv[16];
    fill_bytes(key, 16, 31);
    fill_bytes(iv, 16, 32);
    uint8_t *aes = calloc(1, length), *debug = calloc(1, length), *scratch = malloc(length);
    CHECK(aes != NULL && debug != NULL && scratch != NULL);
    pkg_aes128_ctr_xor(key, iv, 5, aes, length, 1);
    pkg_debug_xor_buffer(key, 5, debug, length, 1);

    /* Chamadas seguidas reutilizando o pool, com quantidades de threads variadas e queda brusca. */
    bool ok = true;
    for (unsigned i = 0; i < 40 && ok; ++i) {
        memset(scratch, 0, length);
        pkg_aes128_ctr_xor(key, iv, 5, scratch, length, 1 + i % 16);
        ok = memcmp(scratch, aes, length) == 0;
    }
    static const unsigned schedule[] = {8, 1, 4, 2, 8, 2, 1, 6, 3, 8};
    for (size_t i = 0; i < sizeof(schedule) / sizeof(schedule[0]) && ok; ++i) {
        memset(scratch, 0, length);
        pkg_debug_xor_buffer(key, 5, scratch, length, schedule[i]);
        ok = ok && memcmp(scratch, debug, length) == 0;
    }
    CHECK(ok);

    /* Reentrância: chamadas concorrentes disputam o pool (as excedentes usam threads temporárias). */
    pthread_t threads[workers];
    struct concurrent_job jobs[workers];
    for (unsigned i = 0; i < workers; ++i) {
        jobs[i] = (struct concurrent_job) {i % 2 ? debug : aes, length, i % 2 == 0, false};
        CHECK(pthread_create(&threads[i], NULL, concurrent_worker, &jobs[i]) == 0);
    }
    for (unsigned i = 0; i < workers; ++i) {
        pthread_join(threads[i], NULL);
        ok = ok && jobs[i].ok;
    }
    pkg_thread_pool_shutdown();
    /* Shutdown repetido é idempotente (não reativa o pool no meio de outro encerramento). */
    pkg_thread_pool_shutdown();
    /* O pool é recriado sob demanda após o encerramento. */
    memset(scratch, 0, length);
    pkg_debug_xor_buffer(key, 5, scratch, length, 8);
    ok = ok && memcmp(scratch, debug, length) == 0;
    /* num_threads 0 e 1 executam inline, sem tocar no pool. */
    for (unsigned threads_inline = 0; threads_inline <= 1; ++threads_inline) {
        memset(scratch, 0, length);
        pkg_aes128_ctr_xor(key, iv, 5, scratch, length, threads_inline);
        ok = ok && memcmp(scratch, aes, length) == 0;
    }
    /* Shutdowns concorrentes com chamadas em andamento: sem deadlock nem slots corrompidos. */
    for (unsigned i = 0; i < workers; ++i) {
        jobs[i] = (struct concurrent_job) {i % 2 ? debug : aes, length, i % 2 == 0, false};
        CHECK(pthread_create(&threads[i], NULL, concurrent_worker, &jobs[i]) == 0);
    }
    for (unsigned i = 0; i < 8; ++i) {
        pkg_thread_pool_shutdown();
    }
    for (unsigned i = 0; i < workers; ++i) {
        pthread_join(threads[i], NULL);
        ok = ok && jobs[i].ok;
    }
    pkg_thread_pool_shutdown();
    free(aes);
    free(debug);
    free(scratch);
    CHECK(ok);
    puts("OK pool de threads: 40 chamadas seguidas, 6 chamadores concorrentes, shutdowns concorrentes e recriação");
    return true;
}

static uint64_t load_be64(const uint8_t *bytes)
{
    uint64_t result = 0;
    for (size_t i = 0; i < 8; ++i) {
        result = (result << 8) | bytes[i];
    }
    return result;
}

static bool test_pkg_file(const char *path, bool aes)
{
    FILE *file = fopen(path, "rb");
    if (file == NULL && errno == ENOENT) {
        printf("IGNORADO PKG local ausente: %s\n", path);
        return true;
    }
    CHECK(file != NULL);
    uint8_t header[144], data[45];
    bool read_ok = fread(header, 1, sizeof(header), file) == sizeof(header);
    if (read_ok) {
        uint64_t start = load_be64(header + 0x20);
        read_ok = start >= sizeof(header) && start <= 0x7fffffff &&
                  fseek(file, (long)start, SEEK_SET) == 0 &&
                  fread(data, 1, sizeof(data), file) == sizeof(data);
    }
    fclose(file);
    CHECK(read_ok);
    CHECK(memcmp(header, "\x7f" "PKG", 4) == 0);
    if (aes) {
        uint8_t key[16], mac[16];
        decode_hex("2e7b71d7c9c9a14ea3221f188828b8f8", key, sizeof(key));
        pkg_aes128_cmac(key, header, 0x80, mac);
        CHECK(equals_hex(mac, sizeof(mac), "de0ed73506728e700e190fbf2023f8fe"));
        CHECK(memcmp(mac, header + 0x80, sizeof(mac)) == 0);
        pkg_aes128_ctr_xor(key, header + 0x70, 0, data, sizeof(data), 4);
        CHECK(equals_hex(data, sizeof(data),
                         "000004e00000000b0000000000000a0000000000000014008000000300000000"
                         "000004f0000000090000000000"));
    } else {
        pkg_debug_xor_buffer(header + 0x60, 0, data, sizeof(data), 4);
        CHECK(equals_hex(data, sizeof(data),
                         "000000800000000900000000000000c000000000000036c38000000300000000"
                         "00000090000000090000000000"));
    }
    printf("OK PKG real: %s (%s)\n", aes ? "jogo" : "ps3mio.pkg",
           aes ? "CMAC e primeiros 45 bytes via CTR" : "cabeçalho e primeiros 45 bytes via Debug XOR");
    return true;
}

static bool test_ecdsa(void)
{
    uint8_t curve[PKG_HAN_PARAMETERS_SIZE], hash[20], signature[40];
    decode_hex("ffffffffffffffff00000001ffffffffffffffff"
               "ffffffffffffffff00000001fffffffffffffffc"
               "a68bedc33418029c1d3ce33b9a321fccbb9e0f0b"
               "fffffffffffffffeffffb5ae3c523e63944f2127"
               "128ec4256487fd8fdf64e2437bc0a1f6d5afde2c"
               "5958557eb1db001260425524dbc379d5ac5f4adf"
               "bf21224b041f29549db25e9aade19e720a1fe0f1"
               "948da13e8cafd5ba0e90ce434461bb327fe7e080"
               "475eaa0ad3ad4f5b6247a7fda86df69790196773", curve, sizeof(curve));
    pkg_sha1((const uint8_t *)"abc", 3, hash);
    decode_hex("241e5b27c77aa6727db0194d0a40f396b1fad4f3"
               "a59aa9aa70807df8371a6abc150ae48f0b572a8c", signature, sizeof(signature));
    CHECK(pkg_han_ecdsa_verify(curve, hash, signature));
    CHECK(pkg_han_ecdsa_sign(curve, hash, signature));
    CHECK(pkg_han_ecdsa_verify(curve, hash, signature));
    hash[0] ^= 1;
    CHECK(!pkg_han_ecdsa_verify(curve, hash, signature));
    hash[0] ^= 1;
    signature[39] ^= 1;
    CHECK(!pkg_han_ecdsa_verify(curve, hash, signature));
    signature[39] ^= 1;
    for (unsigned offset = 0; offset <= 20; offset += 20) {
        uint8_t invalid[40];
        memcpy(invalid, signature, sizeof(invalid));
        memset(invalid + offset, 0, 20);
        CHECK(!pkg_han_ecdsa_verify(curve, hash, invalid));
        memcpy(invalid + offset, curve + 60, 20);
        CHECK(!pkg_han_ecdsa_verify(curve, hash, invalid));
        memset(invalid + offset, 0xff, 20);
        CHECK(!pkg_han_ecdsa_verify(curve, hash, invalid));
    }
    uint8_t bad[PKG_HAN_PARAMETERS_SIZE];
    memcpy(bad, curve, sizeof(bad));
    memset(bad + 120, 0, 20);
    CHECK(!pkg_han_ecdsa_sign(bad, hash, signature));
    memcpy(bad + 120, curve + 60, 20);
    CHECK(!pkg_han_ecdsa_sign(bad, hash, signature));
    const unsigned flips[] = {0, 19, 60, 79, 99, 159};
    for (unsigned i = 0; i < sizeof(flips) / sizeof(flips[0]); ++i) {
        memcpy(bad, curve, sizeof(bad));
        bad[flips[i]] ^= flips[i] % 20 == 0 ? 0x80 : 1;
        CHECK(!pkg_han_ecdsa_verify(bad, hash, signature));
        CHECK(!pkg_han_ecdsa_sign(bad, hash, signature));
    }
    for (unsigned i = 0; i < 128; ++i) {
        uint8_t seed = (uint8_t)i;
        pkg_sha1(&seed, 1, hash);
        if (i == 0) memset(hash, 0, 20);
        if (i == 1) memset(hash, 0xff, 20);
        if (i == 2) memcpy(hash, curve + 60, 20);
        CHECK(pkg_han_ecdsa_sign(curve, hash, signature));
        CHECK(pkg_han_ecdsa_verify(curve, hash, signature));
        hash[19] ^= 1;
        CHECK(!pkg_han_ecdsa_verify(curve, hash, signature));
    }
    puts("OK HAN ECDSA: vetor independente, 128 hashes, adulteração, curvas e escalares inválidos");
    return true;
}

/* Mesmo fatiamento usado pela ponte JNI nos métodos *Array (buffer de trabalho de 256 KiB). */
static bool test_sliced_work_buffer(void)
{
    enum { work = 256 * 1024, length = 3 * work + 12345, sectors = 300 };
    uint8_t key[16], iv[16];
    fill_bytes(key, 16, 41);
    memset(iv, 0xff, sizeof(iv));
    iv[15] = 0xf0; /* carry de 128 bits entre fatias */
    uint8_t *whole = malloc(length), *sliced = malloc(length), *work_buffer = malloc(work);
    uint8_t *cbc_whole = malloc((size_t)sectors * 2048), *cbc_sliced = malloc((size_t)sectors * 2048);
    CHECK(whole != NULL && sliced != NULL && work_buffer != NULL && cbc_whole != NULL && cbc_sliced != NULL);
    fill_bytes(whole, length, 42);
    memcpy(sliced, whole, length);
    bool ok = true;
    for (unsigned aes = 0; aes <= 1 && ok; ++aes) {
        if (aes) {
            pkg_aes128_ctr_xor(key, iv, 3, whole, length, 4);
        } else {
            pkg_debug_xor_buffer(key, 3, whole, length, 4);
        }
        uint64_t block = 3;
        for (size_t done = 0; done < length;) {
            const size_t count = length - done < work ? length - done : work;
            memcpy(work_buffer, sliced + done, count);
            if (aes) {
                pkg_aes128_ctr_xor(key, iv, block, work_buffer, count, 4);
            } else {
                pkg_debug_xor_buffer(key, block, work_buffer, count, 4);
            }
            memcpy(sliced + done, work_buffer, count);
            block += count / 16;
            done += count;
        }
        ok = memcmp(whole, sliced, length) == 0;
    }
    fill_bytes(cbc_whole, (size_t)sectors * 2048, 43);
    memcpy(cbc_sliced, cbc_whole, (size_t)sectors * 2048);
    pkg_aes128_cbc_sectors(key, 0x1234, cbc_whole, sectors, true, 4);
    uint64_t lba = 0x1234;
    for (size_t done = 0; done < (size_t)sectors * 2048;) {
        const size_t remaining = (size_t)sectors * 2048 - done;
        const size_t count = remaining < work ? remaining : work;
        memcpy(work_buffer, cbc_sliced + done, count);
        pkg_aes128_cbc_sectors(key, lba, work_buffer, count / 2048, true, 4);
        memcpy(cbc_sliced + done, work_buffer, count);
        lba += count / 2048;
        done += count;
    }
    ok = ok && memcmp(cbc_whole, cbc_sliced, (size_t)sectors * 2048) == 0;
    free(whole);
    free(sliced);
    free(work_buffer);
    free(cbc_whole);
    free(cbc_sliced);
    CHECK(ok);
    puts("OK fatias de 256 KiB: CTR/Debug XOR e CBC por setor idênticos ao processamento em uma passada");
    return true;
}

static void flip_bit(uint8_t *bytes, unsigned bit)
{
    bytes[bit / 8] ^= (uint8_t)(1u << (bit % 8));
}

static bool test_ed25519(void)
{
    static const struct {
        const char *public_key;
        const char *message;
        const char *signature;
    } vectors[] = {
        { /* RFC 8032 §7.1 TEST 1 */
            "d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a", "",
            "e5564300c360ac729086e2cc806e828a84877f1eb8e5d974d873e06522490155"
            "5fb8821590a33bacc61e39701cf9b46bd25bf5f0595bbe24655141438e7a100b",
        },
        { /* TEST 2 */
            "3d4017c3e843895a92b70aa74d1b7ebc9c982ccf2ec4968cc0cd55f12af4660c", "72",
            "92a009a9f0d4cab8720e820b5f642540a2b27b5416503f8fb3762223ebdb69da"
            "085ac1e43e15996e458f3613d0f11d8c387b2eaeb4302aeeb00d291612bb0c00",
        },
        { /* TEST 3 */
            "fc51cd8e6218a1a38da47ed00230f0580816ed13ba3303ac5deb911548908025", "af82",
            "6291d657deec24024827e69c3abe01a30ce548a284743a445e3680d7db5ac3ac"
            "18ff9b538d16f290ae67f760984dc6594a7c15e9716ed28dc027beceea1ec40a",
        },
        { /* TEST SHA(abc) */
            "ec172b93ad5e563bf4932c70e1245034c35467ef2efd4d64ebf819683467e2bf",
            "ddaf35a193617abacc417349ae20413112e6fa4e89a97ea20a9eeee64b55d39a"
            "2192992a274fc1a836ba3c23a3feebbd454d4423643ce80e2a9ac94fa54ca49f",
            "dc2a4459e7369633a52b1bf277839a00201009a3efbf3ecb69bea2186c26b589"
            "09351fc9ac90b3ecfdfbc7c66431e0303dca179c138ac17ad9bef1177331a704",
        },
    };
    /* L = 2^252 + 27742317777372353535851937790883648493, little-endian. */
    static const uint8_t order[32] = {
        0xed, 0xd3, 0xf5, 0x5c, 0x1a, 0x63, 0x12, 0x58, 0xd6, 0x9c, 0xf7, 0xa2, 0xde, 0xf9, 0xde, 0x14,
        0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0x10,
    };
    for (size_t v = 0; v < sizeof(vectors) / sizeof(vectors[0]); ++v) {
        uint8_t public_key[32], message[64], signature[64];
        const size_t message_len = strlen(vectors[v].message) / 2;
        decode_hex(vectors[v].public_key, public_key, 32);
        decode_hex(vectors[v].message, message, message_len);
        decode_hex(vectors[v].signature, signature, 64);
        CHECK(pkg_ed25519_verify(public_key, message_len ? message : NULL, message_len, signature));
        for (unsigned bit = 0; bit < 256; ++bit) {
            flip_bit(public_key, bit);
            CHECK(!pkg_ed25519_verify(public_key, message, message_len, signature));
            flip_bit(public_key, bit);
        }
        for (unsigned bit = 0; bit < 512; ++bit) {
            flip_bit(signature, bit);
            CHECK(!pkg_ed25519_verify(public_key, message, message_len, signature));
            flip_bit(signature, bit);
        }
        for (unsigned bit = 0; bit < message_len * 8; ++bit) {
            flip_bit(message, bit);
            CHECK(!pkg_ed25519_verify(public_key, message, message_len, signature));
            flip_bit(message, bit);
        }
        CHECK(pkg_ed25519_verify(public_key, message, message_len, signature));

        /* Maleabilidade: S + L (ainda válido módulo L) e S = L precisam ser rejeitados. */
        uint8_t malleable[64];
        memcpy(malleable, signature, 64);
        unsigned carry = 0;
        for (unsigned i = 0; i < 32; ++i) {
            const unsigned sum = malleable[32 + i] + order[i] + carry;
            malleable[32 + i] = (uint8_t)sum;
            carry = sum >> 8;
        }
        CHECK(carry == 0);
        CHECK(!pkg_ed25519_verify(public_key, message, message_len, malleable));
        memcpy(malleable + 32, order, 32);
        CHECK(!pkg_ed25519_verify(public_key, message, message_len, malleable));
        memset(malleable + 32, 0xff, 32);
        CHECK(!pkg_ed25519_verify(public_key, message, message_len, malleable));
    }

    /* Codificações não canônicas y = p + k (k < 19), com e sem bit de sinal, em A e em R. */
    uint8_t public_key[32], signature[64];
    decode_hex(vectors[0].public_key, public_key, 32);
    decode_hex(vectors[0].signature, signature, 64);
    for (unsigned k = 0; k < 19; ++k) {
        for (unsigned sign = 0; sign <= 1; ++sign) {
            uint8_t encoded[32], forged[64];
            memset(encoded, 0xff, sizeof(encoded));
            encoded[0] = (uint8_t)(0xed + k);
            encoded[31] = (uint8_t)(0x7f | (sign << 7));
            CHECK(!pkg_ed25519_verify(encoded, NULL, 0, signature));
            memcpy(forged, encoded, 32);
            memcpy(forged + 32, signature + 32, 32);
            CHECK(!pkg_ed25519_verify(public_key, NULL, 0, forged));
        }
    }
    /* Pontos de pequena ordem: A = identidade com R = identidade e S = 0 satisfaria a equação. */
    uint8_t identity[32] = {1};
    uint8_t trivial[64] = {1};
    CHECK(!pkg_ed25519_verify(identity, (const uint8_t *)"qualquer", 8, trivial));
    uint8_t order_two[32]; /* y = -1 */
    memset(order_two, 0xff, sizeof(order_two));
    order_two[0] = 0xec;
    order_two[31] = 0x7f;
    CHECK(!pkg_ed25519_verify(order_two, (const uint8_t *)"a", 1, trivial));
    CHECK(!pkg_ed25519_verify(public_key, NULL, 1, signature));
    CHECK(!pkg_ed25519_verify(NULL, NULL, 0, signature));
    CHECK(!pkg_ed25519_verify(public_key, NULL, 0, NULL));
    puts("OK Ed25519: 4 vetores RFC 8032, mutação de cada bit, S >= L, y >= p e pequena ordem");
    return true;
}

int main(void)
{
    bool ok = test_sha1();
    ok = test_sha256() && ok;
    ok = test_stream(false) && ok;
    ok = test_cmac() && ok;
    ok = test_ctr_vector() && ok;
    ok = test_stream(true) && ok;
    ok = test_pkg_file("/home/rorati/Documentos/ps3mio.pkg", false) && ok;
    ok = test_pkg_file("/home/rorati/Documentos/"
                       "GiUrIooWcueOdoRXJVdKUGHvGSGStHinlGUqDYZdoAukvrWOwfhukwTehThOlLnKHMyAOLPtdOkvIOIheQdfFQcgglVJnmSsTBeWy.pkg",
                       true) && ok;
    ok = test_ecdsa() && ok;
    ok = test_sha1_streaming() && ok;
    ok = test_cmac_streaming() && ok;
    ok = test_debug_reference() && ok;
    ok = test_neon_debug() && ok;
    ok = test_aes_carry() && ok;
    ok = test_cbc_sectors() && ok;
    ok = test_dual() && ok;
    ok = test_hw_parity() && ok;
    ok = test_thread_pool() && ok;
    ok = test_sliced_work_buffer() && ok;
    ok = test_ed25519() && ok;
    pkg_thread_pool_shutdown();
    puts(ok ? "RESULTADO: todos os testes passaram" : "RESULTADO: FALHAS detectadas");
    return ok ? 0 : 1;
}
