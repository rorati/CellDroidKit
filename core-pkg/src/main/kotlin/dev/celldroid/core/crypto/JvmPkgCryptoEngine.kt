package dev.celldroid.core.crypto

import java.math.BigInteger
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Implementação pura JVM do [PkgCryptoEngine]:
 * - Keystream Debug (SHA-1 sobre buffer de 64 bytes);
 * - AES-128-CTR com contador big-endian de 128 bits;
 * - AES-128-CMAC (RFC 4493);
 * - ECDSA-160 na curva VSH/HAN de [PkgCryptoConstants].
 */
class JvmPkgCryptoEngine(
    private val random: SecureRandom = SecureRandom(),
) : PkgCryptoEngine {
    override val engineName: String = "JVM"

    // ---------------------------------------------------------------- Debug XOR

    override fun xorDebugKeystream(qaDigest16: ByteArray, startBlock: Long, data: ByteArray, offset: Int, length: Int) {
        require(qaDigest16.size == 16) { "Chave Debug deve ter 16 bytes" }
        checkRange(data, offset, length)
        val sha = MessageDigest.getInstance("SHA-1")
        val buf = ByteArray(64)
        System.arraycopy(qaDigest16, 0, buf, 0x00, 8)
        System.arraycopy(qaDigest16, 0, buf, 0x08, 8)
        System.arraycopy(qaDigest16, 8, buf, 0x10, 8)
        System.arraycopy(qaDigest16, 8, buf, 0x18, 8)
        var block = startBlock
        var pos = 0
        while (pos < length) {
            putLongBe(buf, 0x38, block)
            sha.reset()
            val ks = sha.digest(buf)
            val n = minOf(16, length - pos)
            for (i in 0 until n) {
                data[offset + pos + i] = (data[offset + pos + i].toInt() xor ks[i].toInt()).toByte()
            }
            pos += n
            block++
        }
    }

    // ---------------------------------------------------------------- AES-CTR

    override fun xorAes128Ctr(key16: ByteArray, iv16: ByteArray, startBlock: Long, data: ByteArray, offset: Int, length: Int) {
        require(key16.size == 16) { "Chave AES deve ter 16 bytes" }
        require(iv16.size == 16) { "IV deve ter 16 bytes" }
        checkRange(data, offset, length)
        if (length == 0) return
        val cipher = Cipher.getInstance("AES/ECB/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key16, "AES"))
        val counter = addCounter(iv16, startBlock)
        val blocks = (length + 15) / 16
        // Processa em lotes para reduzir chamadas ao Cipher.
        val batchBlocks = 4096
        val ctrBuf = ByteArray(minOf(blocks, batchBlocks) * 16)
        var pos = 0
        var remainingBlocks = blocks
        while (remainingBlocks > 0) {
            val nb = minOf(remainingBlocks, batchBlocks)
            for (b in 0 until nb) {
                System.arraycopy(counter, 0, ctrBuf, b * 16, 16)
                increment(counter)
            }
            val ks = cipher.doFinal(ctrBuf, 0, nb * 16)
            val n = minOf(nb * 16, length - pos)
            for (i in 0 until n) {
                data[offset + pos + i] = (data[offset + pos + i].toInt() xor ks[i].toInt()).toByte()
            }
            pos += n
            remainingBlocks -= nb
        }
    }

    override fun aes128CbcSectors(
        key16: ByteArray,
        startLba: Long,
        data: ByteArray,
        offset: Int,
        sectorCount: Int,
        encrypt: Boolean,
        threads: Int,
    ) {
        require(key16.size == 16) { "AES-128 requer chave de 16 bytes." }
        require(offset >= 0 && sectorCount >= 0 && threads >= 1) {
            "Parâmetros inválidos para cifra de setores."
        }
        val totalBytes = offset.toLong() + sectorCount.toLong() * 2048L
        require(totalBytes <= data.size.toLong()) { "Intervalo de setores fora dos limites do vetor." }
        if (sectorCount == 0) return
        val cipher = Cipher.getInstance("AES/CBC/NoPadding")
        val keySpec = SecretKeySpec(key16, "AES")
        val mode = if (encrypt) Cipher.ENCRYPT_MODE else Cipher.DECRYPT_MODE
        val iv = ByteArray(16)
        for (s in 0 until sectorCount) {
            val lba = startLba + s.toLong()
            for (i in 0 until 8) {
                iv[8 + i] = (lba ushr ((7 - i) * 8)).toByte()
            }
            cipher.init(mode, keySpec, IvParameterSpec(iv))
            val secOff = offset + s * 2048
            val out = cipher.doFinal(data, secOff, 2048)
            System.arraycopy(out, 0, data, secOff, 2048)
        }
    }

    // ---------------------------------------------------------------- CMAC / SHA-1

    override fun aes128Cmac(key16: ByteArray, data: ByteArray, offset: Int, length: Int): ByteArray {
        checkRange(data, offset, length)
        return Aes128Cmac(key16).apply { update(data, offset, length) }.doFinal()
    }

    override fun sha1(data: ByteArray, offset: Int, length: Int): ByteArray {
        checkRange(data, offset, length)
        val md = MessageDigest.getInstance("SHA-1")
        md.update(data, offset, length)
        return md.digest()
    }

    override fun sha256(data: ByteArray, offset: Int, length: Int): ByteArray {
        checkRange(data, offset, length)
        val md = MessageDigest.getInstance("SHA-256")
        md.update(data, offset, length)
        return md.digest()
    }

    // ---------------------------------------------------------------- ECDSA-160

    override fun hanEcdsaSign(sha1Hash20: ByteArray): EcdsaSignature {
        require(sha1Hash20.size == 20) { "Hash deve ter 20 bytes" }
        val e = BigInteger(1, sha1Hash20)
        val d = BigInteger(1, PkgCryptoConstants.HAN_EC_PRIV)
        while (true) {
            val k = deterministicK(d, sha1Hash20)
            val p = Curve.multiply(k, Curve.G) ?: continue
            val r = p.x.mod(Curve.N)
            if (r.signum() == 0) continue
            val s = k.modInverse(Curve.N).multiply(e.add(r.multiply(d))).mod(Curve.N)
            if (s.signum() == 0) continue
            return EcdsaSignature(toFixed20(r), toFixed20(s))
        }
    }

    override fun hanEcdsaVerify(sha1Hash20: ByteArray, signature: EcdsaSignature): Boolean {
        if (sha1Hash20.size != 20) return false
        val r = BigInteger(1, signature.r)
        val s = BigInteger(1, signature.s)
        if (r.signum() <= 0 || r >= Curve.N || s.signum() <= 0 || s >= Curve.N) return false
        val e = BigInteger(1, sha1Hash20)
        val w = s.modInverse(Curve.N)
        val u1 = e.multiply(w).mod(Curve.N)
        val u2 = r.multiply(w).mod(Curve.N)
        val q = Curve.Point(BigInteger(1, PkgCryptoConstants.HAN_EC_PUB_X), BigInteger(1, PkgCryptoConstants.HAN_EC_PUB_Y))
        val p = Curve.add(Curve.multiply(u1, Curve.G), Curve.multiply(u2, q)) ?: return false
        return p.x.mod(Curve.N) == r
    }

    /** Nonce derivado por HMAC-SHA256 (chave privada + hash + entropia aleatória), nunca reutilizado. */
    private fun deterministicK(d: BigInteger, hash: ByteArray): BigInteger {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(toFixed20(d), "HmacSHA256"))
        val extra = ByteArray(16).also { random.nextBytes(it) }
        var counter = 0
        while (true) {
            mac.update(hash)
            mac.update(extra)
            mac.update(byteArrayOf((counter ushr 24).toByte(), (counter ushr 16).toByte(), (counter ushr 8).toByte(), counter.toByte()))
            val out = mac.doFinal()
            val k = BigInteger(1, out.copyOf(21)).mod(Curve.N)
            if (k.signum() > 0) return k
            counter++
        }
    }

    // ---------------------------------------------------------------- helpers

    internal object Curve {
        val P = BigInteger(1, PkgCryptoConstants.EC_P)
        val A = BigInteger(1, PkgCryptoConstants.EC_A)
        val B = BigInteger(1, PkgCryptoConstants.EC_B)
        val N = BigInteger(1, PkgCryptoConstants.EC_N)
        val G = Point(BigInteger(1, PkgCryptoConstants.EC_GX), BigInteger(1, PkgCryptoConstants.EC_GY))

        data class Point(val x: BigInteger, val y: BigInteger)

        fun isOnCurve(p: Point): Boolean =
            p.y.multiply(p.y).subtract(p.x.pow(3)).subtract(A.multiply(p.x)).subtract(B).mod(P).signum() == 0

        fun add(p: Point?, q: Point?): Point? {
            if (p == null) return q
            if (q == null) return p
            if (p.x == q.x) {
                if (p.y.add(q.y).mod(P).signum() == 0) return null
                return double(p)
            }
            val l = q.y.subtract(p.y).multiply(q.x.subtract(p.x).modInverse(P)).mod(P)
            val x = l.multiply(l).subtract(p.x).subtract(q.x).mod(P)
            val y = l.multiply(p.x.subtract(x)).subtract(p.y).mod(P)
            return Point(x, y)
        }

        fun double(p: Point): Point? {
            if (p.y.signum() == 0) return null
            val l = p.x.multiply(p.x).multiply(BigInteger.valueOf(3)).add(A)
                .multiply(p.y.shiftLeft(1).modInverse(P)).mod(P)
            val x = l.multiply(l).subtract(p.x.shiftLeft(1)).mod(P)
            val y = l.multiply(p.x.subtract(x)).subtract(p.y).mod(P)
            return Point(x, y)
        }

        fun multiply(k: BigInteger, p: Point): Point? {
            var r: Point? = null
            var addend: Point? = p
            for (i in 0 until k.bitLength()) {
                if (k.testBit(i)) r = add(r, addend)
                addend = addend?.let { double(it) }
            }
            return r
        }
    }

    companion object {
        internal fun checkRange(data: ByteArray, offset: Int, length: Int) {
            require(offset >= 0 && length >= 0 && offset.toLong() + length <= data.size) {
                "Faixa inválida: offset=$offset length=$length size=${data.size}"
            }
        }

        internal fun putLongBe(buf: ByteArray, pos: Int, v: Long) {
            for (i in 0 until 8) buf[pos + i] = (v ushr (56 - 8 * i)).toByte()
        }

        /** Soma [blocks] (sem sinal) ao contador de 128 bits big-endian. */
        fun addCounter(iv16: ByteArray, blocks: Long): ByteArray {
            val out = iv16.clone()
            var carry = 0L
            var add = blocks
            for (i in 15 downTo 0) {
                val sum = (out[i].toLong() and 0xFF) + (add and 0xFF) + carry
                out[i] = sum.toByte()
                carry = sum ushr 8
                add = add ushr 8
                if (add == 0L && carry == 0L) break
            }
            return out
        }

        private fun increment(counter: ByteArray) {
            for (i in 15 downTo 0) {
                counter[i] = (counter[i] + 1).toByte()
                if (counter[i] != 0.toByte()) return
            }
        }

        internal fun toFixed20(v: BigInteger): ByteArray {
            val raw = v.toByteArray()
            val out = ByteArray(20)
            val src = if (raw.size > 20) raw.copyOfRange(raw.size - 20, raw.size) else raw
            System.arraycopy(src, 0, out, 20 - src.size, src.size)
            return out
        }
    }
}

/**
 * SHA-1 incremental sobre [MessageDigest]. [updateDirect] entrega o buffer direto ao provedor
 * (`MessageDigest.update(ByteBuffer)`) sem cópia intermediária e sem mover `position`/`limit`.
 */
class JvmStreamingSha1 : StreamingSha1 {
    private val md: MessageDigest = MessageDigest.getInstance("SHA-1")

    override fun update(data: ByteArray, offset: Int, length: Int) {
        JvmPkgCryptoEngine.checkRange(data, offset, length)
        md.update(data, offset, length)
    }

    override fun updateDirect(buffer: ByteBuffer, length: Int) {
        require(length in 0..buffer.remaining()) { "Intervalo fora dos limites do buffer" }
        if (length == 0) return
        val view = buffer.duplicate()
        view.limit(view.position() + length)
        md.update(view)
    }

    override fun snapshotDigest(): ByteArray = (md.clone() as MessageDigest).digest()

    override fun doFinal(): ByteArray = md.digest()
}

/**
 * SHA-256 incremental sobre [MessageDigest]. [updateDirect] entrega o buffer direto ao provedor
 * (`MessageDigest.update(ByteBuffer)`) sem cópia intermediária e sem mover `position`/`limit`.
 */
class JvmStreamingSha256 : StreamingSha256 {
    private val md: MessageDigest = MessageDigest.getInstance("SHA-256")

    override fun update(data: ByteArray, offset: Int, length: Int) {
        JvmPkgCryptoEngine.checkRange(data, offset, length)
        md.update(data, offset, length)
    }

    override fun updateDirect(buffer: ByteBuffer, length: Int) {
        require(length in 0..buffer.remaining()) { "Intervalo fora dos limites do buffer" }
        if (length == 0) return
        val view = buffer.duplicate()
        view.limit(view.position() + length)
        md.update(view)
    }

    override fun snapshotDigest(): ByteArray = (md.clone() as MessageDigest).digest()

    override fun doFinal(): ByteArray = md.digest()
}

/**
 * AES-128-CMAC incremental (RFC 4493), adequado para streaming de arquivos grandes.
 *
 * Os blocos completos são processados em lote por `AES/CBC/NoPadding` (o encadeamento CBC do
 * próprio [Cipher] carrega o estado do CBC-MAC entre chamadas), em fatias de até
 * [BATCH_BYTES]: uma chamada JCA por fatia em vez de uma por bloco de 16 bytes. Sempre restam
 * de 1 a 16 bytes em `pending` para que o último bloco receba K1/K2 em [doFinal].
 */
class Aes128Cmac(key16: ByteArray) : StreamingAes128Cmac {
    private val keySpec: SecretKeySpec
    private val cipher: Cipher
    private val k1: ByteArray
    private val k2: ByteArray
    private val pending = ByteArray(16)
    private var pendingLen = 0
    private var scratch: ByteArray? = null
    private var scratchDirect: ByteBuffer? = null

    init {
        require(key16.size == 16) { "Chave CMAC deve ter 16 bytes" }
        keySpec = SecretKeySpec(key16, "AES")
        cipher = Cipher.getInstance("AES/CBC/NoPadding")
        resetChain()
        val l = cipher.update(ByteArray(16))
        k1 = shiftLeftXor(l)
        k2 = shiftLeftXor(k1)
        resetChain()
    }

    private fun resetChain() {
        cipher.init(Cipher.ENCRYPT_MODE, keySpec, IvParameterSpec(ZERO_IV))
    }

    private fun scratchArray(): ByteArray = scratch ?: ByteArray(BATCH_BYTES).also { scratch = it }

    override fun update(data: ByteArray, offset: Int, length: Int) {
        JvmPkgCryptoEngine.checkRange(data, offset, length)
        var off = offset
        var len = length
        if (len == 0) return
        if (pendingLen < 16) {
            val n = minOf(16 - pendingLen, len)
            System.arraycopy(data, off, pending, pendingLen, n)
            pendingLen += n
            off += n
            len -= n
            if (len == 0) return
        }
        // Há mais dados: o bloco pendente não é o último.
        val out = scratchArray()
        cipher.update(pending, 0, 16, out, 0)
        var blocksBytes = ((len - 1) / 16) * 16
        while (blocksBytes > 0) {
            val n = minOf(blocksBytes, BATCH_BYTES)
            cipher.update(data, off, n, out, 0)
            off += n
            len -= n
            blocksBytes -= n
        }
        System.arraycopy(data, off, pending, 0, len)
        pendingLen = len
    }

    override fun updateDirect(buffer: ByteBuffer, length: Int) {
        require(length in 0..buffer.remaining()) { "Intervalo fora dos limites do buffer" }
        if (length == 0) return
        if (buffer.hasArray()) {
            update(buffer.array(), buffer.arrayOffset() + buffer.position(), length)
            return
        }
        val view = buffer.duplicate()
        view.limit(view.position() + length)
        var len = length
        if (pendingLen < 16) {
            val n = minOf(16 - pendingLen, len)
            view.get(pending, pendingLen, n)
            pendingLen += n
            len -= n
            if (len == 0) return
        }
        val out = scratchDirect ?: ByteBuffer.allocateDirect(BATCH_BYTES).also { scratchDirect = it }
        out.clear()
        cipher.update(ByteBuffer.wrap(pending, 0, 16), out)
        var blocksBytes = ((len - 1) / 16) * 16
        while (blocksBytes > 0) {
            val n = minOf(blocksBytes, BATCH_BYTES)
            val slice = view.duplicate()
            slice.limit(slice.position() + n)
            out.clear()
            cipher.update(slice, out)
            view.position(view.position() + n)
            len -= n
            blocksBytes -= n
        }
        view.get(pending, 0, len)
        pendingLen = len
    }

    override fun doFinal(): ByteArray {
        val last = ByteArray(16)
        if (pendingLen == 16) {
            for (i in 0 until 16) last[i] = (pending[i].toInt() xor k1[i].toInt()).toByte()
        } else {
            System.arraycopy(pending, 0, last, 0, pendingLen)
            last[pendingLen] = 0x80.toByte()
            for (i in 0 until 16) last[i] = (last[i].toInt() xor k2[i].toInt()).toByte()
        }
        // O encadeamento CBC aplica o XOR com o estado acumulado.
        val mac = cipher.update(last)
        resetChain()
        pending.fill(0)
        pendingLen = 0
        return mac
    }

    private fun shiftLeftXor(input: ByteArray): ByteArray {
        val out = ByteArray(16)
        var carry = 0
        for (i in 15 downTo 0) {
            val v = input[i].toInt() and 0xFF
            out[i] = ((v shl 1) or carry).toByte()
            carry = v ushr 7
        }
        if ((input[0].toInt() and 0x80) != 0) out[15] = (out[15].toInt() xor 0x87).toByte()
        return out
    }

    private companion object {
        const val BATCH_BYTES = 64 * 1024
        val ZERO_IV = ByteArray(16)
    }
}
