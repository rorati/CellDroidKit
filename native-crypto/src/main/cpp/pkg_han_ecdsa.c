/* SPDX-License-Identifier: GPL-3.0-only */
/* VSH/HAN parameters attributed to PS3Xploit / PS3xploit-resigner. */
#include "pkg_crypto.h"

#include <errno.h>
#include <fcntl.h>
#include <unistd.h>

enum { limbs = 5, scalar_bits = 160 };

/* Little-endian limbs. Modular addition keeps the extra bit in the carry. */
typedef struct { uint32_t word[limbs]; } integer;
typedef struct {
    integer m, one, r2;
    uint32_t n0inv;
} mont_ctx;

typedef struct { integer x, y; } affine_point;
typedef struct { integer x, y, z; } jacobian_point;
typedef struct {
    mont_ctx field, order;
    integer a, b;
    affine_point generator;
    integer private_key;
    affine_point public_key;
} han_curve;

static integer from_bytes(const uint8_t bytes[20])
{
    integer result = {0};
    for (unsigned i = 0; i < 20; ++i) {
        result.word[i / 4] |= (uint32_t)bytes[19 - i] << ((i % 4) * 8);
    }
    return result;
}

static void to_bytes(integer value, uint8_t bytes[20])
{
    for (unsigned i = 0; i < 20; ++i) {
        bytes[19 - i] = (uint8_t)(value.word[i / 4] >> ((i % 4) * 8));
    }
}

static bool is_zero(integer value)
{
    return (value.word[0] | value.word[1] | value.word[2] |
            value.word[3] | value.word[4]) == 0;
}

static int compare(integer a, integer b)
{
    for (unsigned i = limbs; i > 0; --i) {
        if (a.word[i - 1] != b.word[i - 1]) {
            return a.word[i - 1] < b.word[i - 1] ? -1 : 1;
        }
    }
    return 0;
}

static integer subtract(integer a, integer b)
{
    uint64_t borrow = 0;
    for (unsigned i = 0; i < limbs; ++i) {
        uint64_t difference = (uint64_t)a.word[i] - b.word[i] - borrow;
        a.word[i] = (uint32_t)difference;
        borrow = difference >> 63;
    }
    return a;
}

static integer add_mod(integer a, integer b, integer modulus)
{
    uint64_t carry = 0;
    for (unsigned i = 0; i < limbs; ++i) {
        uint64_t sum = (uint64_t)a.word[i] + b.word[i] + carry;
        a.word[i] = (uint32_t)sum;
        carry = sum >> 32;
    }
    return carry != 0 || compare(a, modulus) >= 0 ? subtract(a, modulus) : a;
}

static integer subtract_mod(integer a, integer b, integer modulus)
{
    if (compare(a, b) < 0) {
        return subtract(modulus, subtract(b, a));
    }
    return subtract(a, b);
}

static bool get_bit(integer a, unsigned bit)
{
    return (a.word[bit / 32] >> (bit % 32)) & 1U;
}

/* R = 2^160. For a full-width odd modulus, R mod m is exactly R - m. */
static mont_ctx mont_init(integer m)
{
    uint32_t inverse = 1;
    for (unsigned i = 0; i < 5; ++i) {
        inverse *= 2U - m.word[0] * inverse; /* Double the correct bits each round. */
    }
    const integer one = subtract((integer){0}, m);
    integer r2 = one;
    for (unsigned i = 0; i < scalar_bits; ++i) {
        r2 = add_mod(r2, r2, m);
    }
    return (mont_ctx){m, one, r2, 0U - inverse};
}

/* Inputs < m. Each column fits in 64 bits: (B-1)^2 + 2(B-1) = B^2-1, B = 2^32. */
static integer mont_mul(integer a, integer b, const mont_ctx *ctx)
{
    uint32_t t[2 * limbs] = {0};
    for (unsigned i = 0; i < limbs; ++i) {
        uint64_t carry = 0;
        for (unsigned j = 0; j < limbs; ++j) {
            uint64_t sum = (uint64_t)a.word[i] * b.word[j] + t[i + j] + carry;
            t[i + j] = (uint32_t)sum;
            carry = sum >> 32;
        }
        t[i + limbs] = (uint32_t)carry;
    }

    /* REDC: cancel t[i] with q*m. The extra bit belongs to the next high column. */
    uint32_t high = 0;
    for (unsigned i = 0; i < limbs; ++i) {
        uint32_t q = t[i] * ctx->n0inv;
        uint64_t carry = 0;
        for (unsigned j = 0; j < limbs; ++j) {
            uint64_t sum = (uint64_t)q * ctx->m.word[j] + t[i + j] + carry;
            t[i + j] = (uint32_t)sum;
            carry = sum >> 32;
        }
        uint64_t sum = carry + t[i + limbs] + high;
        t[i + limbs] = (uint32_t)sum;
        high = (uint32_t)(sum >> 32);
    }
    integer result;
    for (unsigned i = 0; i < limbs; ++i) {
        result.word[i] = t[i + limbs];
    }
    /* (a*b + Q*m)/R < 2m, including the possible 161st bit. */
    return high || compare(result, ctx->m) >= 0 ? subtract(result, ctx->m) : result;
}

static integer mont_sqr(integer a, const mont_ctx *ctx)
{
    return mont_mul(a, a, ctx);
}

static integer to_mont(integer a, const mont_ctx *ctx)
{
    return mont_mul(a, ctx->r2, ctx);
}

static integer from_mont(integer a, const mont_ctx *ctx)
{
    return mont_mul(a, (integer){{1}}, ctx);
}

/* Fermat inversion stays in Montgomery form for both prime moduli. */
static integer invert(integer a, const mont_ctx *ctx)
{
    const integer exponent = subtract(ctx->m, (integer){{2}});
    integer result = ctx->one;
    for (unsigned i = scalar_bits; i > 0; --i) {
        result = mont_sqr(result, ctx);
        if (get_bit(exponent, i - 1)) {
            result = mont_mul(result, a, ctx);
        }
    }
    return result;
}

/* P and N have their top bit set, so reduction takes at most one subtraction. */
static integer reduce(integer value, integer modulus)
{
    return compare(value, modulus) < 0 ? value : subtract(value, modulus);
}

static jacobian_point point_double(jacobian_point point, const han_curve *curve)
{
    const mont_ctx *field = &curve->field;
    const integer p = field->m;
    const integer y2 = mont_sqr(point.y, field);
    const integer x2 = mont_sqr(point.x, field);
    const integer z2 = mont_sqr(point.z, field);
    const integer z4 = mont_sqr(z2, field);
    integer slope = add_mod(add_mod(x2, x2, p), x2, p);
    slope = add_mod(slope, mont_mul(curve->a, z4, field), p);

    integer scaled_x = mont_mul(point.x, y2, field);
    scaled_x = add_mod(scaled_x, scaled_x, p);
    scaled_x = add_mod(scaled_x, scaled_x, p);
    integer y4_times_eight = mont_sqr(y2, field);
    for (unsigned i = 0; i < 3; ++i) {
        y4_times_eight = add_mod(y4_times_eight, y4_times_eight, p);
    }

    jacobian_point result;
    result.x = subtract_mod(mont_sqr(slope, field),
                            add_mod(scaled_x, scaled_x, p), p);
    result.y = subtract_mod(mont_mul(slope, subtract_mod(scaled_x, result.x, p), field),
                            y4_times_eight, p);
    result.z = mont_mul(add_mod(point.y, point.y, p), point.z, field);
    return result;
}

static jacobian_point point_add_affine(jacobian_point left, affine_point right,
                                       const han_curve *curve)
{
    if (is_zero(left.z)) {
        return (jacobian_point){right.x, right.y, curve->field.one};
    }

    const mont_ctx *field = &curve->field;
    const integer p = field->m;
    const integer z2 = mont_sqr(left.z, field);
    const integer scaled_x = mont_mul(right.x, z2, field);
    const integer scaled_y = mont_mul(right.y, mont_mul(z2, left.z, field), field);
    const integer dx = subtract_mod(scaled_x, left.x, p);
    const integer dy = subtract_mod(scaled_y, left.y, p);
    if (is_zero(dx)) {
        if (is_zero(dy)) {
            return point_double(left, curve);
        }
        return (jacobian_point){0};
    }

    const integer dx2 = mont_sqr(dx, field);
    const integer dx3 = mont_mul(dx2, dx, field);
    const integer left_x = mont_mul(left.x, dx2, field);
    jacobian_point result;
    result.x = subtract_mod(mont_sqr(dy, field), add_mod(dx3, add_mod(left_x, left_x, p), p), p);
    result.y = subtract_mod(mont_mul(dy, subtract_mod(left_x, result.x, p), field),
                            mont_mul(left.y, dx3, field), p);
    result.z = mont_mul(left.z, dx, field);
    return result;
}

static jacobian_point point_multiply(affine_point point, integer scalar, const han_curve *curve)
{
    jacobian_point result = {0};
    for (unsigned i = scalar_bits; i > 0; --i) {
        result = point_double(result, curve);
        if (get_bit(scalar, i - 1)) {
            result = point_add_affine(result, point, curve);
        }
    }
    return result;
}

static affine_point to_affine(jacobian_point point, const mont_ctx *field)
{
    const integer inverse_z = invert(point.z, field);
    const integer inverse_z2 = mont_sqr(inverse_z, field);
    return (affine_point){
        mont_mul(point.x, inverse_z2, field),
        mont_mul(point.y, mont_mul(inverse_z2, inverse_z, field), field)
    };
}

static bool load_point(affine_point *point, const han_curve *curve)
{
    const mont_ctx *field = &curve->field;
    const integer p = field->m;
    if (compare(point->x, p) >= 0 || compare(point->y, p) >= 0) {
        return false;
    }
    point->x = to_mont(point->x, field);
    point->y = to_mont(point->y, field);
    const integer x2 = mont_sqr(point->x, field);
    const integer rhs = add_mod(mont_mul(add_mod(x2, curve->a, p), point->x, field), curve->b, p);
    return compare(mont_sqr(point->y, field), rhs) == 0;
}

static bool load_curve(han_curve *curve, const uint8_t bytes[PKG_HAN_PARAMETERS_SIZE])
{
    const integer p = from_bytes(bytes), n = from_bytes(bytes + 60);
    const integer a = from_bytes(bytes + 20), b = from_bytes(bytes + 40);
    if (!get_bit(p, 159) || !get_bit(n, 159) || !get_bit(p, 0) || !get_bit(n, 0) ||
        compare(a, p) >= 0 || compare(b, p) >= 0) {
        return false;
    }
    curve->field = mont_init(p);
    curve->order = mont_init(n);
    curve->a = to_mont(a, &curve->field);
    curve->b = to_mont(b, &curve->field);
    curve->generator = (affine_point){from_bytes(bytes + 80), from_bytes(bytes + 100)};
    curve->private_key = from_bytes(bytes + 120);
    curve->public_key = (affine_point){from_bytes(bytes + 140), from_bytes(bytes + 160)};
    return load_point(&curve->generator, curve) && load_point(&curve->public_key, curve);
}

static bool valid_scalar(integer value, integer order)
{
    return !is_zero(value) && compare(value, order) < 0;
}

static bool verify(const han_curve *curve, integer digest, integer r, integer s)
{
    const mont_ctx *order = &curve->order;
    const integer n = order->m;
    if (!valid_scalar(r, n) || !valid_scalar(s, n)) {
        return false;
    }

    const integer inverse_s = invert(to_mont(s, order), order);
    /* A normal scalar times a Montgomery inverse yields a normal scalar. */
    const integer u1 = mont_mul(digest, inverse_s, order);
    const integer u2 = mont_mul(r, inverse_s, order);
    /* Interleave the two public scalars to share doublings and avoid an inversion. */
    jacobian_point result = {0};
    for (unsigned i = scalar_bits; i > 0; --i) {
        result = point_double(result, curve);
        if (get_bit(u1, i - 1)) result = point_add_affine(result, curve->generator, curve);
        if (get_bit(u2, i - 1)) result = point_add_affine(result, curve->public_key, curve);
    }
    if (is_zero(result.z)) return false;
    const integer x = from_mont(to_affine(result, &curve->field).x, &curve->field);
    return compare(reduce(x, n), r) == 0;
}

bool pkg_han_ecdsa_verify(const uint8_t parameters[PKG_HAN_PARAMETERS_SIZE],
                          const uint8_t hash[20], const uint8_t signature[40])
{
    han_curve curve;
    return load_curve(&curve, parameters) &&
           verify(&curve, reduce(from_bytes(hash), curve.order.m),
                  from_bytes(signature), from_bytes(signature + 20));
}

static bool random_scalar(int fd, integer *scalar)
{
    uint8_t bytes[20];
    size_t offset = 0;
    while (offset < sizeof(bytes)) {
        ssize_t count = read(fd, bytes + offset, sizeof(bytes) - offset);
        if (count < 0 && errno == EINTR) {
            continue;
        }
        if (count <= 0) {
            return false;
        }
        offset += (size_t)count;
    }
    *scalar = from_bytes(bytes);
    return true;
}

bool pkg_han_ecdsa_sign(const uint8_t parameters[PKG_HAN_PARAMETERS_SIZE],
                        const uint8_t hash[20], uint8_t signature[40])
{
    han_curve curve;
    if (!load_curve(&curve, parameters) || !valid_scalar(curve.private_key, curve.order.m)) {
        return false;
    }

    int fd;
    do {
        fd = open("/dev/urandom", O_RDONLY);
    } while (fd < 0 && errno == EINTR);
    if (fd < 0) {
        return false;
    }

    bool signed_hash = false;
    const integer digest = reduce(from_bytes(hash), curve.order.m);
    for (unsigned attempt = 0; attempt < 128; ++attempt) {
        integer nonce;
        if (!random_scalar(fd, &nonce)) {
            break;
        }
        if (!valid_scalar(nonce, curve.order.m)) {
            continue;
        }
        const jacobian_point point = point_multiply(curve.generator, nonce, &curve);
        if (is_zero(point.z)) {
            continue;
        }
        const mont_ctx *order = &curve.order;
        const integer x = from_mont(to_affine(point, &curve.field).x, &curve.field);
        const integer r = reduce(x, order->m);
        const integer product = mont_mul(to_mont(r, order), curve.private_key, order);
        const integer sum = add_mod(digest, product, order->m);
        const integer s = mont_mul(invert(to_mont(nonce, order), order), sum, order);
        if (!valid_scalar(r, curve.order.m) || !valid_scalar(s, curve.order.m)) {
            continue;
        }
        if (verify(&curve, digest, r, s)) {
            to_bytes(r, signature);
            to_bytes(s, signature + 20);
            signed_hash = true;
        }
        break;
    }
    close(fd);
    return signed_hash;
}
