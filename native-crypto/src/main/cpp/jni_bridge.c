#include "pkg_crypto.h"

#include <jni.h>
#include <limits.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>

/* Classe Kotlin cujos métodos `external` são registrados em JNI_OnLoad (RegisterNatives). */
#define JNI_BRIDGE_CLASS "dev/celldroid/kit/crypto/NativeCryptoBridge"

/* ------------------------------------------------------------------ Cache de IDs (JNI_OnLoad) */

static jmethodID buffer_is_read_only;
static jmethodID buffer_limit;

/* ------------------------------------------------------------------ Validação */

static void throw_exception(JNIEnv *env, const char *type, const char *message)
{
    if (!(*env)->ExceptionCheck(env)) {
        jclass exception = (*env)->FindClass(env, type);
        if (exception != NULL) {
            (*env)->ThrowNew(env, exception, message);
        }
    }
}

static bool invalid(JNIEnv *env, const char *message)
{
    throw_exception(env, "java/lang/IllegalArgumentException", message);
    return false;
}

static bool read_fixed(JNIEnv *env, jbyteArray input, uint8_t *output, jsize size)
{
    if (input == NULL || (*env)->GetArrayLength(env, input) != size) {
        return invalid(env, "Tamanho inválido para o parâmetro criptográfico.");
    }
    (*env)->GetByteArrayRegion(env, input, 0, size, (jbyte *)output);
    return !(*env)->ExceptionCheck(env);
}

static jbyteArray make_array(JNIEnv *env, const uint8_t *data, jsize size)
{
    jbyteArray result = (*env)->NewByteArray(env, size);
    if (result != NULL) {
        (*env)->SetByteArrayRegion(env, result, 0, size, (const jbyte *)data);
    }
    return result;
}

static bool valid_range(JNIEnv *env, jbyteArray data, jint offset, jint length)
{
    if (data != NULL && offset >= 0 && length >= 0 &&
        (jlong)offset + length <= (*env)->GetArrayLength(env, data)) {
        return true;
    }
    return invalid(env, "Intervalo fora dos limites do array.");
}

static bool valid_stream(JNIEnv *env, jlong start_block, jint threads)
{
    return (start_block >= 0 && threads > 0) ||
           invalid(env, "Bloco inicial ou número de threads inválido.");
}

/* Valida [offset, offset + length) contra capacidade e limit; `writable` exige buffer gravável. */
static uint8_t *direct_range(JNIEnv *env, jobject buffer, jint offset, jint length, bool writable)
{
    if (buffer == NULL || offset < 0 || length < 0 ||
        (jlong)offset + length > (*env)->GetDirectBufferCapacity(env, buffer)) {
        invalid(env, "O intervalo exige um buffer direto com capacidade suficiente.");
        return NULL;
    }
    if (writable) {
        const jboolean read_only = (*env)->CallBooleanMethod(env, buffer, buffer_is_read_only);
        if ((*env)->ExceptionCheck(env)) {
            return NULL;
        }
        if (read_only) {
            invalid(env, "O buffer direto precisa permitir escrita.");
            return NULL;
        }
    }
    const jint limit = (*env)->CallIntMethod(env, buffer, buffer_limit);
    if ((*env)->ExceptionCheck(env)) {
        return NULL;
    }
    if ((jlong)offset + length > limit) {
        invalid(env, "Intervalo fora dos limites do buffer direto.");
        return NULL;
    }
    uint8_t *bytes = (*env)->GetDirectBufferAddress(env, buffer);
    if (bytes == NULL) {
        invalid(env, "Endereço do buffer direto indisponível.");
        return NULL;
    }
    return bytes + offset;
}

/* ------------------------------------------------------------------ Cifras de fluxo */

static void xor_stream(const uint8_t key[16], const uint8_t iv[16], bool aes,
                       uint64_t start_block, uint8_t *data, size_t length, jint threads)
{
    if (aes) {
        pkg_aes128_ctr_xor(key, iv, start_block, data, length, (unsigned)threads);
    } else {
        pkg_debug_xor_buffer(key, start_block, data, length, (unsigned)threads);
    }
}

/*
 * Fatia de trabalho dos métodos sobre ByteArray: 256 KiB é múltiplo exato de 16 B (blocos CTR/XOR)
 * e de 2048 B (128 setores CBC). Os workers pthread operam somente nesse buffer nativo, nunca sobre
 * a memória do heap Java: sem GetPrimitiveArrayCritical (que bloquearia o GC enquanto outras threads
 * trabalham). O caminho zero-copy paralelo fica nos métodos *Direct.
 */
enum { ARRAY_WORK_BYTES = 256 * 1024 };

static uint8_t *alloc_work_buffer(JNIEnv *env, jlong total_bytes)
{
    const size_t size = total_bytes < ARRAY_WORK_BYTES ? (size_t)total_bytes : (size_t)ARRAY_WORK_BYTES;
    uint8_t *work = malloc(size);
    if (work == NULL) {
        throw_exception(env, "java/lang/OutOfMemoryError", "Memória insuficiente para o buffer de trabalho nativo.");
    }
    return work;
}

static void JNICALL jni_xorArray(JNIEnv *env, jobject self,
    jbyteArray key_or_digest, jbyteArray iv_array, jlong start_block,
    jbyteArray data, jint offset, jint length, jint threads)
{
    (void)self;
    uint8_t key[16], iv[16];
    memset(iv, 0, sizeof(iv));
    if (!valid_stream(env, start_block, threads) || !valid_range(env, data, offset, length) ||
        !read_fixed(env, key_or_digest, key, sizeof(key)) ||
        (iv_array != NULL && !read_fixed(env, iv_array, iv, sizeof(iv)))) {
        return;
    }
    if (length == 0) {
        return;
    }
    uint8_t *work = alloc_work_buffer(env, length);
    if (work == NULL) {
        return;
    }
    /* Altera somente [offset, offset + length); faixas disjuntas do mesmo array podem ser processadas
     * em paralelo por chamadores diferentes. Cada fatia é múltipla de 16 B, então o bloco inicial
     * avança exatamente slice / 16 e o resultado é idêntico ao processamento em uma única passada. */
    uint64_t block = (uint64_t)start_block;
    jint done = 0;
    while (done < length) {
        const jint remaining = length - done;
        const jint count = remaining < ARRAY_WORK_BYTES ? remaining : ARRAY_WORK_BYTES;
        (*env)->GetByteArrayRegion(env, data, offset + done, count, (jbyte *)work);
        if ((*env)->ExceptionCheck(env)) {
            break;
        }
        xor_stream(key, iv, iv_array != NULL, block, work, (size_t)count, threads);
        (*env)->SetByteArrayRegion(env, data, offset + done, count, (const jbyte *)work);
        if ((*env)->ExceptionCheck(env)) {
            break;
        }
        block += (uint64_t)count / 16;
        done += count;
    }
    free(work);
}

static void JNICALL jni_xorDirect(JNIEnv *env, jobject self,
    jbyteArray key_or_digest, jbyteArray iv_array, jlong start_block,
    jobject buffer, jint offset, jint length, jint threads)
{
    (void)self;
    uint8_t key[16], iv[16];
    memset(iv, 0, sizeof(iv));
    if (!valid_stream(env, start_block, threads)) {
        return;
    }
    uint8_t *bytes = direct_range(env, buffer, offset, length, true);
    if (bytes == NULL ||
        !read_fixed(env, key_or_digest, key, sizeof(key)) ||
        (iv_array != NULL && !read_fixed(env, iv_array, iv, sizeof(iv)))) {
        return;
    }
    if (length == 0) {
        return;
    }
    xor_stream(key, iv, iv_array != NULL, (uint64_t)start_block, bytes, (size_t)length, threads);
}

/* ------------------------------------------------------------------ Digests de uso único */

static jbyteArray JNICALL jni_digest(JNIEnv *env, jobject self,
    jbyteArray key_array, jbyteArray data, jint offset, jint length)
{
    (void)self;
    uint8_t key[16], result[20];
    if (!valid_range(env, data, offset, length) ||
        (key_array != NULL && !read_fixed(env, key_array, key, sizeof(key)))) {
        return NULL;
    }
    jbyte *bytes = NULL;
    const uint8_t *input = NULL;
    if (length != 0) {
        bytes = (*env)->GetPrimitiveArrayCritical(env, data, NULL);
        if (bytes == NULL) {
            throw_exception(env, "java/lang/OutOfMemoryError", "Memória insuficiente para processar o array.");
            return NULL;
        }
        input = (const uint8_t *)bytes + offset;
    }
    if (key_array != NULL) {
        pkg_aes128_cmac(key, input, (size_t)length, result);
    } else {
        pkg_sha1(input, (size_t)length, result);
    }
    if (bytes != NULL) {
        (*env)->ReleasePrimitiveArrayCritical(env, data, bytes, JNI_ABORT);
    }
    return make_array(env, result, key_array == NULL ? 20 : 16);
}

static jbyteArray JNICALL jni_sha256(JNIEnv *env, jobject self,
    jbyteArray data, jint offset, jint length)
{
    (void)self;
    uint8_t result[32];
    if (!valid_range(env, data, offset, length)) {
        return NULL;
    }
    jbyte *bytes = NULL;
    const uint8_t *input = NULL;
    if (length != 0) {
        bytes = (*env)->GetPrimitiveArrayCritical(env, data, NULL);
        if (bytes == NULL) {
            throw_exception(env, "java/lang/OutOfMemoryError", "Memória insuficiente para processar o array.");
            return NULL;
        }
        input = (const uint8_t *)bytes + offset;
    }
    pkg_sha256(input, (size_t)length, result);
    if (bytes != NULL) {
        (*env)->ReleasePrimitiveArrayCritical(env, data, bytes, JNI_ABORT);
    }
    return make_array(env, result, 32);
}

/* ------------------------------------------------------------------ Streaming (SHA-1 / SHA-256 / CMAC) */

enum {
    STREAM_MAGIC_SHA1 = 0x53484131,    /* "SHA1" */
    STREAM_MAGIC_SHA256 = 0x53483235,  /* "SH25" */
    STREAM_MAGIC_CMAC = 0x434d4143,    /* "CMAC" */
    STREAM_ALIGN = 16,
    ARRAY_CHUNK = 1024 * 1024,
};

typedef struct {
    uint32_t magic;
    uint32_t reserved;
    union {
        pkg_sha1_ctx sha1;
        pkg_sha256_ctx sha256;
        pkg_cmac_ctx cmac;
    } u;
} stream_ctx;

/*
 * O estado vive em um ByteBuffer direto pertencente ao objeto Kotlin: sem malloc/free e sem
 * vazamento de memória nativa mesmo sem close(). A memória do buffer direto não se move.
 */
static stream_ctx *stream_from(JNIEnv *env, jobject holder, bool require_initialized)
{
    if (holder == NULL ||
        (*env)->GetDirectBufferCapacity(env, holder) < (jlong)(sizeof(stream_ctx) + STREAM_ALIGN)) {
        invalid(env, "Contexto de streaming inválido.");
        return NULL;
    }
    uint8_t *raw = (*env)->GetDirectBufferAddress(env, holder);
    if (raw == NULL) {
        invalid(env, "Contexto de streaming inválido.");
        return NULL;
    }
    stream_ctx *ctx = (stream_ctx *)(((uintptr_t)raw + STREAM_ALIGN - 1) & ~(uintptr_t)(STREAM_ALIGN - 1));
    if (require_initialized &&
        ctx->magic != STREAM_MAGIC_SHA1 &&
        ctx->magic != STREAM_MAGIC_SHA256 &&
        ctx->magic != STREAM_MAGIC_CMAC) {
        invalid(env, "Contexto de streaming não inicializado.");
        return NULL;
    }
    return ctx;
}

static void stream_update(stream_ctx *ctx, const uint8_t *data, size_t length)
{
    if (ctx->magic == STREAM_MAGIC_SHA1) {
        pkg_sha1_update(&ctx->u.sha1, data, length);
    } else if (ctx->magic == STREAM_MAGIC_SHA256) {
        pkg_sha256_update(&ctx->u.sha256, data, length);
    } else {
        pkg_cmac_update(&ctx->u.cmac, data, length);
    }
}

static jint JNICALL jni_streamContextSize(JNIEnv *env, jobject self)
{
    (void)env;
    (void)self;
    return (jint)(sizeof(stream_ctx) + STREAM_ALIGN);
}

static void JNICALL jni_streamInit(JNIEnv *env, jobject self, jobject holder, jbyteArray key_array)
{
    (void)self;
    uint8_t key[16];
    stream_ctx *ctx = stream_from(env, holder, false);
    if (ctx == NULL || (key_array != NULL && !read_fixed(env, key_array, key, sizeof(key)))) {
        return;
    }
    memset(ctx, 0, sizeof(*ctx));
    if (key_array != NULL) {
        pkg_cmac_init(&ctx->u.cmac, key);
        ctx->magic = STREAM_MAGIC_CMAC;
        memset(key, 0, sizeof(key));
    } else {
        pkg_sha1_init(&ctx->u.sha1);
        ctx->magic = STREAM_MAGIC_SHA1;
    }
}

static void JNICALL jni_streamInitSha256(JNIEnv *env, jobject self, jobject holder)
{
    (void)self;
    stream_ctx *ctx = stream_from(env, holder, false);
    if (ctx == NULL) {
        return;
    }
    memset(ctx, 0, sizeof(*ctx));
    pkg_sha256_init(&ctx->u.sha256);
    ctx->magic = STREAM_MAGIC_SHA256;
}

static void JNICALL jni_streamUpdateArray(JNIEnv *env, jobject self, jobject holder,
    jbyteArray data, jint offset, jint length)
{
    (void)self;
    stream_ctx *ctx = stream_from(env, holder, true);
    if (ctx == NULL || !valid_range(env, data, offset, length)) {
        return;
    }
    /* Em fatias para limitar o tempo em região crítica (sem bloquear o GC por muito tempo). */
    while (length > 0) {
        const jint count = length < ARRAY_CHUNK ? length : ARRAY_CHUNK;
        jbyte *bytes = (*env)->GetPrimitiveArrayCritical(env, data, NULL);
        if (bytes == NULL) {
            throw_exception(env, "java/lang/OutOfMemoryError", "Memória insuficiente para processar o array.");
            return;
        }
        stream_update(ctx, (const uint8_t *)bytes + offset, (size_t)count);
        (*env)->ReleasePrimitiveArrayCritical(env, data, bytes, JNI_ABORT);
        offset += count;
        length -= count;
    }
}

static void JNICALL jni_streamUpdateDirect(JNIEnv *env, jobject self, jobject holder,
    jobject buffer, jint offset, jint length)
{
    (void)self;
    stream_ctx *ctx = stream_from(env, holder, true);
    if (ctx == NULL) {
        return;
    }
    /* Somente leitura: aceita buffers diretos read-only. Zero cópia a partir do endereço nativo. */
    const uint8_t *bytes = direct_range(env, buffer, offset, length, false);
    if (bytes == NULL || length == 0) {
        return;
    }
    stream_update(ctx, bytes, (size_t)length);
}

static jbyteArray JNICALL jni_streamFinal(JNIEnv *env, jobject self, jobject holder,
    jboolean keep_state)
{
    (void)self;
    stream_ctx *ctx = stream_from(env, holder, true);
    if (ctx == NULL) {
        return NULL;
    }
    uint8_t result[32];
    if (ctx->magic == STREAM_MAGIC_SHA1) {
        if (keep_state) {
            pkg_sha1_snapshot(&ctx->u.sha1, result);
        } else {
            pkg_sha1_final(&ctx->u.sha1, result);
        }
        return make_array(env, result, 20);
    }
    if (ctx->magic == STREAM_MAGIC_SHA256) {
        if (keep_state) {
            pkg_sha256_snapshot(&ctx->u.sha256, result);
        } else {
            pkg_sha256_final(&ctx->u.sha256, result);
        }
        return make_array(env, result, 32);
    }
    if (keep_state) {
        pkg_cmac_ctx copy = ctx->u.cmac;
        pkg_cmac_final(&copy, result);
        memset(&copy, 0, sizeof(copy));
    } else {
        pkg_cmac_final(&ctx->u.cmac, result);
    }
    return make_array(env, result, 16);
}

/* ------------------------------------------------------------------ Diagnóstico */

static jint JNICALL jni_hardwareFeatures(JNIEnv *env, jobject self)
{
    (void)env;
    (void)self;
    return (jint)pkg_hw_features();
}

/* ------------------------------------------------------------------ ECDSA HAN */

static jbyteArray JNICALL jni_hanSign(JNIEnv *env, jobject self,
    jbyteArray parameters, jbyteArray hash_array)
{
    (void)self;
    uint8_t curve[PKG_HAN_PARAMETERS_SIZE], hash[20], signature[40];
    if (!read_fixed(env, parameters, curve, sizeof(curve)) ||
        !read_fixed(env, hash_array, hash, sizeof(hash))) {
        return NULL;
    }
    if (!pkg_han_ecdsa_sign(curve, hash, signature)) {
        return NULL;
    }
    return make_array(env, signature, sizeof(signature));
}

static jboolean JNICALL jni_hanVerify(JNIEnv *env, jobject self,
    jbyteArray parameters, jbyteArray hash_array, jbyteArray signature_array)
{
    (void)self;
    uint8_t curve[PKG_HAN_PARAMETERS_SIZE], hash[20], signature[40];
    return read_fixed(env, parameters, curve, sizeof(curve)) &&
           read_fixed(env, hash_array, hash, sizeof(hash)) &&
           read_fixed(env, signature_array, signature, sizeof(signature)) &&
           pkg_han_ecdsa_verify(curve, hash, signature) ? JNI_TRUE : JNI_FALSE;
}

static jint JNICALL jni_hardwareArch(JNIEnv *env, jobject self)
{
    (void)env;
    (void)self;
    return (jint)pkg_hw_arch();
}

static void JNICALL jni_xorDualDirect(JNIEnv *env, jobject self,
    jbyteArray src_array, jbyteArray src_iv_array, jbyteArray dst_array, jbyteArray dst_iv_array,
    jlong start_block, jobject buffer, jint offset, jint length, jint threads)
{
    (void)self;
    uint8_t src[16], src_iv[16], dst[16], dst_iv[16];
    if (!valid_stream(env, start_block, threads)) return;
    uint8_t *bytes = direct_range(env, buffer, offset, length, true);
    if (bytes == NULL ||
        !read_fixed(env, src_array, src, sizeof(src)) ||
        (src_iv_array && !read_fixed(env, src_iv_array, src_iv, sizeof(src_iv))) ||
        !read_fixed(env, dst_array, dst, sizeof(dst)) ||
        (dst_iv_array && !read_fixed(env, dst_iv_array, dst_iv, sizeof(dst_iv)))) {
        return;
    }
    if (length == 0) return;
    pkg_dual_xor_buffer(src, src_iv_array ? src_iv : NULL, dst, dst_iv_array ? dst_iv : NULL,
                        (uint64_t)start_block, bytes, (size_t)length, (unsigned)threads);
}


/* ------------------------------------------------------------------ AES-128-CBC por setor (2048 B) */

enum { SECTOR_BYTES = 2048 };

/* Parâmetros comuns: LBA não negativo, setores não negativos, total em bytes <= INT_MAX e threads > 0. */
static bool valid_sectors(JNIEnv *env, jlong start_lba, jint sector_count, jint threads)
{
    if (start_lba < 0 || sector_count < 0 || threads < 1) {
        return invalid(env, "LBA inicial, quantidade de setores ou número de threads inválido.");
    }
    if ((jlong)sector_count * SECTOR_BYTES > (jlong)INT_MAX) {
        return invalid(env, "Quantidade de setores excede o tamanho máximo suportado.");
    }
    return true;
}

static void JNICALL jni_aes128CbcSectorsArray(JNIEnv *env, jobject self,
    jbyteArray key_array, jlong start_lba, jbyteArray data_array, jint offset,
    jint sector_count, jboolean encrypt, jint threads)
{
    (void)self;
    uint8_t key[16];
    if (!valid_sectors(env, start_lba, sector_count, threads) ||
        !valid_range(env, data_array, offset, sector_count * SECTOR_BYTES) ||
        !read_fixed(env, key_array, key, sizeof(key))) {
        return;
    }
    if (sector_count == 0) {
        return;
    }
    const jint total = sector_count * SECTOR_BYTES;
    uint8_t *work = alloc_work_buffer(env, total);
    if (work == NULL) {
        return;
    }
    /* Cada fatia contém setores inteiros (até 128); o IV de cada setor depende apenas do seu LBA. */
    uint64_t lba = (uint64_t)start_lba;
    jint done = 0;
    while (done < total) {
        const jint remaining = total - done;
        const jint count = remaining < ARRAY_WORK_BYTES ? remaining : ARRAY_WORK_BYTES;
        const size_t sectors = (size_t)count / SECTOR_BYTES;
        (*env)->GetByteArrayRegion(env, data_array, offset + done, count, (jbyte *)work);
        if ((*env)->ExceptionCheck(env)) {
            break;
        }
        pkg_aes128_cbc_sectors(key, lba, work, sectors, encrypt != JNI_FALSE, (unsigned)threads);
        (*env)->SetByteArrayRegion(env, data_array, offset + done, count, (const jbyte *)work);
        if ((*env)->ExceptionCheck(env)) {
            break;
        }
        lba += (uint64_t)sectors;
        done += count;
    }
    free(work);
    memset(key, 0, sizeof(key));
}

static void JNICALL jni_aes128CbcSectorsDirect(JNIEnv *env, jobject self,
    jbyteArray key_array, jlong start_lba, jobject buffer, jint offset,
    jint sector_count, jboolean encrypt, jint threads)
{
    (void)self;
    uint8_t key[16];
    if (!valid_sectors(env, start_lba, sector_count, threads)) {
        return;
    }
    /* Valida isReadOnly(), limit(), capacidade e endereço direto (zero cópia, paralelo in-place). */
    uint8_t *bytes = direct_range(env, buffer, offset, sector_count * SECTOR_BYTES, true);
    if (bytes == NULL || !read_fixed(env, key_array, key, sizeof(key))) {
        return;
    }
    if (sector_count == 0) {
        return;
    }
    pkg_aes128_cbc_sectors(key, (uint64_t)start_lba, bytes, (size_t)sector_count,
                           encrypt != JNI_FALSE, (unsigned)threads);
    memset(key, 0, sizeof(key));
}

/* ------------------------------------------------------------------ Ed25519 (RFC 8032) */

static jboolean JNICALL jni_ed25519Verify(JNIEnv *env, jobject self,
    jbyteArray public_key_array, jbyteArray message_array, jbyteArray signature_array)
{
    (void)self;
    uint8_t public_key[32], signature[64];
    if (!read_fixed(env, public_key_array, public_key, sizeof(public_key)) ||
        !read_fixed(env, signature_array, signature, sizeof(signature))) {
        return JNI_FALSE;
    }
    if (message_array == NULL) {
        invalid(env, "Mensagem nula.");
        return JNI_FALSE;
    }
    const jsize length = (*env)->GetArrayLength(env, message_array);
    uint8_t *message = NULL;
    if (length > 0) {
        /* Cópia segura (sem região crítica): a verificação pode levar alguns milissegundos. */
        message = malloc((size_t)length);
        if (message == NULL) {
            throw_exception(env, "java/lang/OutOfMemoryError", "Memória insuficiente para a mensagem.");
            return JNI_FALSE;
        }
        (*env)->GetByteArrayRegion(env, message_array, 0, length, (jbyte *)message);
        if ((*env)->ExceptionCheck(env)) {
            free(message);
            return JNI_FALSE;
        }
    }
    const bool valid = pkg_ed25519_verify(public_key, message, (size_t)length, signature);
    free(message);
    return valid ? JNI_TRUE : JNI_FALSE;
}

/* ------------------------------------------------------------------ Registro (RegisterNatives) */

#define BYTE_BUFFER "Ljava/nio/ByteBuffer;"

static const JNINativeMethod bridge_methods[] = {
    {"hardwareArch", "()I", (void *)jni_hardwareArch},
    {"hardwareFeatures", "()I", (void *)jni_hardwareFeatures},
    {"xorDualDirect", "([B[B[B[BJ" BYTE_BUFFER "III)V", (void *)jni_xorDualDirect},
    {"xorArray", "([B[BJ[BIII)V", (void *)jni_xorArray},
    {"xorDirect", "([B[BJ" BYTE_BUFFER "III)V", (void *)jni_xorDirect},
    {"digest", "([B[BII)[B", (void *)jni_digest},
    {"sha256", "([BII)[B", (void *)jni_sha256},
    {"streamContextSize", "()I", (void *)jni_streamContextSize},
    {"streamInit", "(" BYTE_BUFFER "[B)V", (void *)jni_streamInit},
    {"streamInitSha256", "(" BYTE_BUFFER ")V", (void *)jni_streamInitSha256},
    {"streamUpdateArray", "(" BYTE_BUFFER "[BII)V", (void *)jni_streamUpdateArray},
    {"streamUpdateDirect", "(" BYTE_BUFFER BYTE_BUFFER "II)V", (void *)jni_streamUpdateDirect},
    {"streamFinal", "(" BYTE_BUFFER "Z)[B", (void *)jni_streamFinal},
    {"aes128CbcSectorsArray", "([BJ[BIIZI)V", (void *)jni_aes128CbcSectorsArray},
    {"aes128CbcSectorsDirect", "([BJ" BYTE_BUFFER "IIZI)V", (void *)jni_aes128CbcSectorsDirect},
    {"hanSign", "([B[B)[B", (void *)jni_hanSign},
    {"hanVerify", "([B[B[B)Z", (void *)jni_hanVerify},
    {"ed25519Verify", "([B[B[B)Z", (void *)jni_ed25519Verify},
};

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *reserved)
{
    (void)reserved;
    JNIEnv *env = NULL;
    if ((*vm)->GetEnv(vm, (void **)&env, JNI_VERSION_1_6) != JNI_OK || env == NULL) {
        return JNI_ERR;
    }
    jclass buffer = (*env)->FindClass(env, "java/nio/Buffer");
    if (buffer == NULL) {
        (*env)->ExceptionClear(env);
        return JNI_ERR;
    }
    /* jmethodID permanece válido enquanto a classe estiver carregada (classe do bootstrap). */
    buffer_is_read_only = (*env)->GetMethodID(env, buffer, "isReadOnly", "()Z");
    buffer_limit = (*env)->GetMethodID(env, buffer, "limit", "()I");
    (*env)->DeleteLocalRef(env, buffer);
    if (buffer_is_read_only == NULL || buffer_limit == NULL) {
        (*env)->ExceptionClear(env);
        return JNI_ERR;
    }

    /* Em JNI_OnLoad, FindClass usa o class loader de quem chamou System.loadLibrary (a própria ponte). */
    jclass bridge_class = (*env)->FindClass(env, JNI_BRIDGE_CLASS);
    if (bridge_class == NULL) {
        (*env)->ExceptionClear(env);
        return JNI_ERR;
    }
    const jint registered = (*env)->RegisterNatives(env, bridge_class, bridge_methods,
        (jint)(sizeof(bridge_methods) / sizeof(bridge_methods[0])));
    (*env)->DeleteLocalRef(env, bridge_class);
    if (registered != JNI_OK) {
        /* Limpa NoSuchMethodError para que System.loadLibrary falhe com UnsatisfiedLinkError. */
        (*env)->ExceptionClear(env);
        return JNI_ERR;
    }

    /* Detecta e autotesta a aceleração por hardware fora do caminho crítico. */
    (void)pkg_hw_features();
    return JNI_VERSION_1_6;
}
