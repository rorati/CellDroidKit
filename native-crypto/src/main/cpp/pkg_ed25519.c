/*
 * Verificador Ed25519 (RFC 8032 §5.1.7) em C11 estrito e portátil (arm64-v8a, armeabi-v7a, x86_64).
 *
 * - SHA-512 interno (RFC 6234), sem dependências externas.
 * - Corpo F(2^255 - 19) em 16 limbs de 16 bits (int64_t), coordenadas estendidas de Edwards
 *   (X:Y:Z:T) com a fórmula de adição completa (RFC 8032 §5.1.4), válida também para duplicação.
 * - Regras estritas: rejeita S >= L (maleabilidade), codificações não canônicas (y >= p) de A e R,
 *   pontos fora da curva, x = 0 com bit de sinal 1 e pontos de pequena ordem (A ou R com [8]P = O).
 * - Equação sem cofator: aceita somente se encode([S]B - [k]A) == R byte a byte, com
 *   k = SHA-512(R || A || M) mod L. Como A e R já foram validados como canônicos e na curva,
 *   a igualdade das codificações equivale à igualdade dos pontos [S]B == R + [k]A.
 *
 * Todos os dados são públicos (verificação), então desvios dependentes de dados não vazam segredos.
 * Deslocamentos à direita de valores negativos (definidos pela implementação) e à esquerda de
 * negativos (comportamento indefinido) são evitados com floor_shift() e multiplicações explícitas.
 */
#include "pkg_crypto.h"

#include <string.h>

/* ------------------------------------------------------------------ SHA-512 (RFC 6234) */

typedef struct {
    uint64_t state[8];
    uint64_t total; /* bytes processados */
    size_t buffered;
    uint8_t buffer[128];
} sha512_ctx;

static const uint64_t SHA512_K[80] = {
    UINT64_C(0x428a2f98d728ae22), UINT64_C(0x7137449123ef65cd),
    UINT64_C(0xb5c0fbcfec4d3b2f), UINT64_C(0xe9b5dba58189dbbc),
    UINT64_C(0x3956c25bf348b538), UINT64_C(0x59f111f1b605d019),
    UINT64_C(0x923f82a4af194f9b), UINT64_C(0xab1c5ed5da6d8118),
    UINT64_C(0xd807aa98a3030242), UINT64_C(0x12835b0145706fbe),
    UINT64_C(0x243185be4ee4b28c), UINT64_C(0x550c7dc3d5ffb4e2),
    UINT64_C(0x72be5d74f27b896f), UINT64_C(0x80deb1fe3b1696b1),
    UINT64_C(0x9bdc06a725c71235), UINT64_C(0xc19bf174cf692694),
    UINT64_C(0xe49b69c19ef14ad2), UINT64_C(0xefbe4786384f25e3),
    UINT64_C(0x0fc19dc68b8cd5b5), UINT64_C(0x240ca1cc77ac9c65),
    UINT64_C(0x2de92c6f592b0275), UINT64_C(0x4a7484aa6ea6e483),
    UINT64_C(0x5cb0a9dcbd41fbd4), UINT64_C(0x76f988da831153b5),
    UINT64_C(0x983e5152ee66dfab), UINT64_C(0xa831c66d2db43210),
    UINT64_C(0xb00327c898fb213f), UINT64_C(0xbf597fc7beef0ee4),
    UINT64_C(0xc6e00bf33da88fc2), UINT64_C(0xd5a79147930aa725),
    UINT64_C(0x06ca6351e003826f), UINT64_C(0x142929670a0e6e70),
    UINT64_C(0x27b70a8546d22ffc), UINT64_C(0x2e1b21385c26c926),
    UINT64_C(0x4d2c6dfc5ac42aed), UINT64_C(0x53380d139d95b3df),
    UINT64_C(0x650a73548baf63de), UINT64_C(0x766a0abb3c77b2a8),
    UINT64_C(0x81c2c92e47edaee6), UINT64_C(0x92722c851482353b),
    UINT64_C(0xa2bfe8a14cf10364), UINT64_C(0xa81a664bbc423001),
    UINT64_C(0xc24b8b70d0f89791), UINT64_C(0xc76c51a30654be30),
    UINT64_C(0xd192e819d6ef5218), UINT64_C(0xd69906245565a910),
    UINT64_C(0xf40e35855771202a), UINT64_C(0x106aa07032bbd1b8),
    UINT64_C(0x19a4c116b8d2d0c8), UINT64_C(0x1e376c085141ab53),
    UINT64_C(0x2748774cdf8eeb99), UINT64_C(0x34b0bcb5e19b48a8),
    UINT64_C(0x391c0cb3c5c95a63), UINT64_C(0x4ed8aa4ae3418acb),
    UINT64_C(0x5b9cca4f7763e373), UINT64_C(0x682e6ff3d6b2b8a3),
    UINT64_C(0x748f82ee5defb2fc), UINT64_C(0x78a5636f43172f60),
    UINT64_C(0x84c87814a1f0ab72), UINT64_C(0x8cc702081a6439ec),
    UINT64_C(0x90befffa23631e28), UINT64_C(0xa4506cebde82bde9),
    UINT64_C(0xbef9a3f7b2c67915), UINT64_C(0xc67178f2e372532b),
    UINT64_C(0xca273eceea26619c), UINT64_C(0xd186b8c721c0c207),
    UINT64_C(0xeada7dd6cde0eb1e), UINT64_C(0xf57d4f7fee6ed178),
    UINT64_C(0x06f067aa72176fba), UINT64_C(0x0a637dc5a2c898a6),
    UINT64_C(0x113f9804bef90dae), UINT64_C(0x1b710b35131c471b),
    UINT64_C(0x28db77f523047d84), UINT64_C(0x32caab7b40c72493),
    UINT64_C(0x3c9ebe0a15c9bebc), UINT64_C(0x431d67c49c100d4c),
    UINT64_C(0x4cc5d4becb3e42b6), UINT64_C(0x597f299cfc657e2a),
    UINT64_C(0x5fcb6fab3ad6faec), UINT64_C(0x6c44198c4a475817),
};

static uint64_t rotr64(uint64_t x, unsigned n)
{
    return (x >> n) | (x << (64u - n));
}

static uint64_t load_be64(const uint8_t *p)
{
    return ((uint64_t)p[0] << 56) | ((uint64_t)p[1] << 48) | ((uint64_t)p[2] << 40) |
           ((uint64_t)p[3] << 32) | ((uint64_t)p[4] << 24) | ((uint64_t)p[5] << 16) |
           ((uint64_t)p[6] << 8) | (uint64_t)p[7];
}

static void store_be64(uint8_t *p, uint64_t v)
{
    for (unsigned i = 0; i < 8; ++i) {
        p[i] = (uint8_t)(v >> (56u - 8u * i));
    }
}

static void sha512_compress(uint64_t state[8], const uint8_t block[128])
{
    uint64_t w[80];
    for (unsigned i = 0; i < 16; ++i) {
        w[i] = load_be64(block + 8 * i);
    }
    for (unsigned i = 16; i < 80; ++i) {
        const uint64_t s0 = rotr64(w[i - 15], 1) ^ rotr64(w[i - 15], 8) ^ (w[i - 15] >> 7);
        const uint64_t s1 = rotr64(w[i - 2], 19) ^ rotr64(w[i - 2], 61) ^ (w[i - 2] >> 6);
        w[i] = w[i - 16] + s0 + w[i - 7] + s1;
    }
    uint64_t a = state[0], b = state[1], c = state[2], d = state[3];
    uint64_t e = state[4], f = state[5], g = state[6], h = state[7];
    for (unsigned i = 0; i < 80; ++i) {
        const uint64_t s1 = rotr64(e, 14) ^ rotr64(e, 18) ^ rotr64(e, 41);
        const uint64_t ch = (e & f) ^ (~e & g);
        const uint64_t t1 = h + s1 + ch + SHA512_K[i] + w[i];
        const uint64_t s0 = rotr64(a, 28) ^ rotr64(a, 34) ^ rotr64(a, 39);
        const uint64_t maj = (a & b) ^ (a & c) ^ (b & c);
        const uint64_t t2 = s0 + maj;
        h = g;
        g = f;
        f = e;
        e = d + t1;
        d = c;
        c = b;
        b = a;
        a = t1 + t2;
    }
    state[0] += a;
    state[1] += b;
    state[2] += c;
    state[3] += d;
    state[4] += e;
    state[5] += f;
    state[6] += g;
    state[7] += h;
}

static void sha512_init(sha512_ctx *ctx)
{
    static const uint64_t initial[8] = {
        UINT64_C(0x6a09e667f3bcc908), UINT64_C(0xbb67ae8584caa73b),
        UINT64_C(0x3c6ef372fe94f82b), UINT64_C(0xa54ff53a5f1d36f1),
        UINT64_C(0x510e527fade682d1), UINT64_C(0x9b05688c2b3e6c1f),
        UINT64_C(0x1f83d9abfb41bd6b), UINT64_C(0x5be0cd19137e2179),
    };
    memcpy(ctx->state, initial, sizeof(initial));
    ctx->total = 0;
    ctx->buffered = 0;
}

static void sha512_update(sha512_ctx *ctx, const uint8_t *data, size_t length)
{
    if (length == 0) {
        return; /* memcpy com ponteiro nulo é indefinido mesmo com tamanho 0 */
    }
    ctx->total += (uint64_t)length;
    if (ctx->buffered != 0) {
        const size_t take = length < 128 - ctx->buffered ? length : 128 - ctx->buffered;
        memcpy(ctx->buffer + ctx->buffered, data, take);
        ctx->buffered += take;
        data += take;
        length -= take;
        if (ctx->buffered < 128) {
            return;
        }
        sha512_compress(ctx->state, ctx->buffer);
        ctx->buffered = 0;
    }
    while (length >= 128) {
        sha512_compress(ctx->state, data);
        data += 128;
        length -= 128;
    }
    if (length != 0) {
        memcpy(ctx->buffer, data, length);
        ctx->buffered = length;
    }
}

static void sha512_final(sha512_ctx *ctx, uint8_t digest[64])
{
    const uint64_t high_bits = ctx->total >> 61;
    const uint64_t low_bits = ctx->total << 3;
    size_t used = ctx->buffered;
    ctx->buffer[used++] = 0x80;
    if (used > 112) {
        memset(ctx->buffer + used, 0, 128 - used);
        sha512_compress(ctx->state, ctx->buffer);
        used = 0;
    }
    memset(ctx->buffer + used, 0, 112 - used);
    store_be64(ctx->buffer + 112, high_bits);
    store_be64(ctx->buffer + 120, low_bits);
    sha512_compress(ctx->state, ctx->buffer);
    for (unsigned i = 0; i < 8; ++i) {
        store_be64(digest + 8 * i, ctx->state[i]);
    }
    memset(ctx, 0, sizeof(*ctx));
}

/* ------------------------------------------------------------------ Aritmética em F(2^255 - 19) */

typedef int64_t fe[16];

/* floor(v / 2^bits) sem depender do deslocamento aritmético de negativos. */
static int64_t floor_shift(int64_t v, unsigned bits)
{
    if (v >= 0) {
        return v >> bits;
    }
    return -(int64_t)((uint64_t)(-(v + 1)) >> bits) - 1;
}

static const fe FE_D = {
    0x78a3, 0x1359, 0x4dca, 0x75eb, 0xd8ab, 0x4141, 0x0a4d, 0x0070,
    0xe898, 0x7779, 0x4079, 0x8cc7, 0xfe73, 0x2b6f, 0x6cee, 0x5203,
};
static const fe FE_D2 = {
    0xf159, 0x26b2, 0x9b94, 0xebd6, 0xb156, 0x8283, 0x149a, 0x00e0,
    0xd130, 0xeef3, 0x80f2, 0x198e, 0xfce7, 0x56df, 0xd9dc, 0x2406,
};
static const fe FE_SQRTM1 = {
    0xa0b0, 0x4a0e, 0x1b27, 0xc4ee, 0xe478, 0xad2f, 0x1806, 0x2f43,
    0xd7a7, 0x3dfb, 0x0099, 0x2b4d, 0xdf0b, 0x4fc1, 0x2480, 0x2b83,
};
static const fe FE_BASE_X = {
    0xd51a, 0x8f25, 0x2d60, 0xc956, 0xa7b2, 0x9525, 0xc760, 0x692c,
    0xdc5c, 0xfdd6, 0xe231, 0xc0a4, 0x53fe, 0xcd6e, 0x36d3, 0x2169,
};
static const fe FE_BASE_Y = {
    0x6658, 0x6666, 0x6666, 0x6666, 0x6666, 0x6666, 0x6666, 0x6666,
    0x6666, 0x6666, 0x6666, 0x6666, 0x6666, 0x6666, 0x6666, 0x6666,
};

static void fe_copy(fe r, const fe a)
{
    for (unsigned i = 0; i < 16; ++i) {
        r[i] = a[i];
    }
}

static void fe_set_small(fe r, int64_t value)
{
    for (unsigned i = 0; i < 16; ++i) {
        r[i] = 0;
    }
    r[0] = value;
}

/* Propaga os carries; 2^256 ≡ 38 (mod p). Preserva o valor módulo p. */
static void fe_carry(fe o)
{
    for (unsigned i = 0; i < 16; ++i) {
        const int64_t c = floor_shift(o[i], 16);
        o[i] -= c * 65536;
        if (i < 15) {
            o[i + 1] += c;
        } else {
            o[0] += 38 * c;
        }
    }
}

/* Deixa todos os limbs em [0, 2^16), ou seja, o valor em [0, 2^256). */
static void fe_normalize(fe o)
{
    for (unsigned pass = 0; pass < 8; ++pass) {
        fe_carry(o);
        bool in_range = true;
        for (unsigned i = 0; i < 16; ++i) {
            in_range = in_range && o[i] >= 0 && o[i] < 65536;
        }
        if (in_range && pass >= 1) {
            return;
        }
    }
}

static void fe_add(fe o, const fe a, const fe b)
{
    for (unsigned i = 0; i < 16; ++i) {
        o[i] = a[i] + b[i];
    }
}

static void fe_sub(fe o, const fe a, const fe b)
{
    for (unsigned i = 0; i < 16; ++i) {
        o[i] = a[i] - b[i];
    }
}

static void fe_mul(fe o, const fe a, const fe b)
{
    int64_t t[31];
    for (unsigned i = 0; i < 31; ++i) {
        t[i] = 0;
    }
    for (unsigned i = 0; i < 16; ++i) {
        for (unsigned j = 0; j < 16; ++j) {
            t[i + j] += a[i] * b[j];
        }
    }
    for (unsigned i = 0; i < 15; ++i) {
        t[i] += 38 * t[i + 16];
    }
    for (unsigned i = 0; i < 16; ++i) {
        o[i] = t[i];
    }
    fe_carry(o);
    fe_carry(o);
}

static void fe_sq(fe o, const fe a)
{
    fe_mul(o, a, a);
}

/* Codificação canônica little-endian de 32 bytes (valor reduzido em [0, p)). */
static void fe_pack(uint8_t out[32], const fe a)
{
    fe t;
    fe_copy(t, a);
    fe_normalize(t);
    /* t < 2^256 < 3p: no máximo duas subtrações de p. */
    for (unsigned round = 0; round < 2; ++round) {
        fe m;
        int64_t borrow = 0;
        for (unsigned i = 0; i < 16; ++i) {
            const int64_t prime_limb = i == 0 ? 0xffed : (i == 15 ? 0x7fff : 0xffff);
            m[i] = t[i] - prime_limb - borrow;
            borrow = m[i] < 0 ? 1 : 0;
            m[i] += borrow * 65536;
        }
        if (borrow == 0) {
            fe_copy(t, m);
        }
    }
    for (unsigned i = 0; i < 16; ++i) {
        out[2 * i] = (uint8_t)(t[i] & 0xff);
        out[2 * i + 1] = (uint8_t)((t[i] >> 8) & 0xff);
    }
}

/* Lê 255 bits little-endian (o bit 255 é ignorado: é o sinal de x na codificação de pontos). */
static void fe_unpack(fe o, const uint8_t in[32])
{
    for (unsigned i = 0; i < 16; ++i) {
        o[i] = (int64_t)in[2 * i] + (int64_t)in[2 * i + 1] * 256;
    }
    o[15] &= 0x7fff;
}

static bool fe_is_zero(const fe a)
{
    uint8_t bytes[32];
    fe_pack(bytes, a);
    unsigned acc = 0;
    for (unsigned i = 0; i < 32; ++i) {
        acc |= bytes[i];
    }
    return acc == 0;
}

static bool fe_equal(const fe a, const fe b)
{
    uint8_t x[32], y[32];
    fe_pack(x, a);
    fe_pack(y, b);
    return memcmp(x, y, sizeof(x)) == 0;
}

static unsigned fe_parity(const fe a)
{
    uint8_t bytes[32];
    fe_pack(bytes, a);
    return bytes[0] & 1u;
}

static void fe_neg(fe o, const fe a)
{
    for (unsigned i = 0; i < 16; ++i) {
        o[i] = -a[i];
    }
}

/* in^(p - 2) = in^(2^255 - 21). */
static void fe_invert(fe o, const fe in)
{
    fe c;
    fe_copy(c, in);
    for (int a = 253; a >= 0; --a) {
        fe_sq(c, c);
        if (a != 2 && a != 4) {
            fe_mul(c, c, in);
        }
    }
    fe_copy(o, c);
}

/* in^((p - 5) / 8) = in^(2^252 - 3). */
static void fe_pow2523(fe o, const fe in)
{
    fe c;
    fe_copy(c, in);
    for (int a = 250; a >= 0; --a) {
        fe_sq(c, c);
        if (a != 1) {
            fe_mul(c, c, in);
        }
    }
    fe_copy(o, c);
}

/* ------------------------------------------------------------------ Grupo de Edwards (X:Y:Z:T) */

typedef struct {
    fe x;
    fe y;
    fe z;
    fe t;
} ge_point;

static void ge_identity(ge_point *p)
{
    fe_set_small(p->x, 0);
    fe_set_small(p->y, 1);
    fe_set_small(p->z, 1);
    fe_set_small(p->t, 0);
}

static void ge_base(ge_point *p)
{
    fe_copy(p->x, FE_BASE_X);
    fe_copy(p->y, FE_BASE_Y);
    fe_set_small(p->z, 1);
    fe_mul(p->t, FE_BASE_X, FE_BASE_Y);
}

/* Adição completa para a = -1 (RFC 8032 §5.1.4); r pode coincidir com p e/ou q. */
static void ge_add(ge_point *r, const ge_point *p, const ge_point *q)
{
    fe a, b, c, d, e, f, g, h, tmp;
    fe_sub(a, p->y, p->x);
    fe_sub(tmp, q->y, q->x);
    fe_mul(a, a, tmp);
    fe_add(b, p->y, p->x);
    fe_add(tmp, q->y, q->x);
    fe_mul(b, b, tmp);
    fe_mul(c, p->t, q->t);
    fe_mul(c, c, FE_D2);
    fe_mul(d, p->z, q->z);
    fe_add(d, d, d);
    fe_sub(e, b, a);
    fe_sub(f, d, c);
    fe_add(g, d, c);
    fe_add(h, b, a);
    fe_mul(r->x, e, f);
    fe_mul(r->y, h, g);
    fe_mul(r->z, g, f);
    fe_mul(r->t, e, h);
}

static void ge_negate(ge_point *p)
{
    fe_neg(p->x, p->x);
    fe_neg(p->t, p->t);
}

/* Decodificação RFC 8032 §5.1.3 com rejeição de y >= p, de pontos fora da curva e de x = 0 com sinal 1. */
static bool ge_decode(ge_point *p, const uint8_t s[32])
{
    uint8_t canonical[32];
    fe u, v, v3, vxx, check;

    fe_unpack(p->y, s);
    fe_pack(canonical, p->y);
    if (memcmp(canonical, s, 31) != 0 || canonical[31] != (uint8_t)(s[31] & 0x7f)) {
        return false; /* y >= p */
    }
    fe_set_small(p->z, 1);
    fe_sq(u, p->y);
    fe_mul(v, u, FE_D);
    fe_sub(u, u, p->z); /* u = y^2 - 1 */
    fe_add(v, v, p->z); /* v = d*y^2 + 1 */

    fe_sq(v3, v);
    fe_mul(v3, v3, v); /* v^3 */
    fe_sq(p->x, v3);
    fe_mul(p->x, p->x, v);
    fe_mul(p->x, p->x, u); /* u*v^7 */
    fe_pow2523(p->x, p->x);
    fe_mul(p->x, p->x, v3);
    fe_mul(p->x, p->x, u); /* x = u*v^3 * (u*v^7)^((p-5)/8) */

    fe_sq(vxx, p->x);
    fe_mul(vxx, vxx, v);
    if (!fe_equal(vxx, u)) {
        fe_add(check, vxx, u);
        if (!fe_is_zero(check)) {
            return false; /* u/v não é quadrado: ponto fora da curva */
        }
        fe_mul(p->x, p->x, FE_SQRTM1);
    }
    const unsigned sign = (unsigned)(s[31] >> 7);
    if (sign != 0 && fe_is_zero(p->x)) {
        return false;
    }
    if (fe_parity(p->x) != sign) {
        fe_neg(p->x, p->x);
    }
    fe_mul(p->t, p->x, p->y);
    return true;
}

static void ge_encode(uint8_t out[32], const ge_point *p)
{
    fe inverse, x, y;
    fe_invert(inverse, p->z);
    fe_mul(x, p->x, inverse);
    fe_mul(y, p->y, inverse);
    fe_pack(out, y);
    out[31] = (uint8_t)(out[31] | (fe_parity(x) << 7));
}

/* [8]P == O: em pontos válidos, X = 0 após três duplicações identifica a identidade. */
static bool ge_has_small_order(const ge_point *p)
{
    ge_point q = *p;
    ge_add(&q, &q, &q);
    ge_add(&q, &q, &q);
    ge_add(&q, &q, &q);
    return fe_is_zero(q.x);
}

/* r = [a]P + [b]Q (Straus/Shamir, escalares de 256 bits little-endian, dados públicos). */
static void ge_double_scalarmult(ge_point *r, const uint8_t a[32], const ge_point *p,
                                 const uint8_t b[32], const ge_point *q)
{
    ge_point table[4];
    ge_identity(&table[0]);
    table[1] = *p;
    table[2] = *q;
    ge_add(&table[3], p, q);
    ge_point acc;
    ge_identity(&acc);
    for (int i = 255; i >= 0; --i) {
        ge_add(&acc, &acc, &acc);
        const unsigned bit_a = ((unsigned)a[i >> 3] >> (i & 7)) & 1u;
        const unsigned bit_b = ((unsigned)b[i >> 3] >> (i & 7)) & 1u;
        const unsigned index = bit_a | (bit_b << 1);
        if (index != 0) {
            ge_add(&acc, &acc, &table[index]);
        }
    }
    *r = acc;
}

/* ------------------------------------------------------------------ Escalares módulo L */

/* L = 2^252 + 27742317777372353535851937790883648493, little-endian. */
static const uint8_t ED25519_L[32] = {
    0xed, 0xd3, 0xf5, 0x5c, 0x1a, 0x63, 0x12, 0x58, 0xd6, 0x9c, 0xf7, 0xa2, 0xde, 0xf9, 0xde, 0x14,
    0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x10,
};

/* S < L (RFC 8032 §5.1.7 passo 1: rejeita S não canônico / maleável). */
static bool scalar_is_canonical(const uint8_t s[32])
{
    for (int i = 31; i >= 0; --i) {
        if (s[i] < ED25519_L[i]) {
            return true;
        }
        if (s[i] > ED25519_L[i]) {
            return false;
        }
    }
    return false; /* S == L */
}

/* r = x mod L, com x em 64 limbs de 8 bits (entrada de 512 bits). */
static void scalar_reduce(uint8_t r[32], int64_t x[64])
{
    int64_t carry;
    for (int i = 63; i >= 32; --i) {
        int j;
        carry = 0;
        for (j = i - 32; j < i - 12; ++j) {
            x[j] += carry - 16 * x[i] * (int64_t)ED25519_L[j - (i - 32)];
            carry = floor_shift(x[j] + 128, 8);
            x[j] -= carry * 256;
        }
        x[j] += carry;
        x[i] = 0;
    }
    carry = 0;
    for (int j = 0; j < 32; ++j) {
        x[j] += carry - floor_shift(x[31], 4) * (int64_t)ED25519_L[j];
        carry = floor_shift(x[j], 8);
        x[j] -= carry * 256;
    }
    for (int j = 0; j < 32; ++j) {
        x[j] -= carry * (int64_t)ED25519_L[j];
    }
    for (int i = 0; i < 32; ++i) {
        const int64_t high = floor_shift(x[i], 8);
        x[i + 1] += high;
        r[i] = (uint8_t)(x[i] - high * 256);
    }
}

/* ------------------------------------------------------------------ Verificação */

bool pkg_ed25519_verify(const uint8_t public_key[32], const uint8_t *message, size_t message_len,
                        const uint8_t signature[64])
{
    if (public_key == NULL || signature == NULL || (message == NULL && message_len != 0)) {
        return false;
    }
    const uint8_t *const s = signature + 32;
    if (!scalar_is_canonical(s)) {
        return false;
    }

    ge_point a, r;
    if (!ge_decode(&a, public_key) || !ge_decode(&r, signature)) {
        return false;
    }
    if (ge_has_small_order(&a) || ge_has_small_order(&r)) {
        return false;
    }

    uint8_t digest[64];
    sha512_ctx hash;
    sha512_init(&hash);
    sha512_update(&hash, signature, 32);
    sha512_update(&hash, public_key, 32);
    sha512_update(&hash, message, message_len);
    sha512_final(&hash, digest);

    int64_t wide[64];
    for (unsigned i = 0; i < 64; ++i) {
        wide[i] = digest[i];
    }
    uint8_t k[32];
    scalar_reduce(k, wide);

    /* [S]B + [k](-A) deve ser exatamente R. */
    ge_point base, check;
    ge_base(&base);
    ge_negate(&a);
    ge_double_scalarmult(&check, s, &base, k, &a);

    uint8_t encoded[32];
    ge_encode(encoded, &check);
    unsigned diff = 0;
    for (unsigned i = 0; i < 32; ++i) {
        diff |= (unsigned)(encoded[i] ^ signature[i]);
    }
    return diff == 0;
}
