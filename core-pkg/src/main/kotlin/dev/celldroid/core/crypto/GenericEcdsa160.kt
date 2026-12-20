package dev.celldroid.core.crypto

import java.math.BigInteger
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Implementação ECDSA sobre curva elíptica de corpo primo (`y^2 = x^3 + ax + b mod p`),
 * operando exclusivamente sobre parâmetros e chaves validados fornecidos pelo usuário.
 * Usa validação estrita de curva/ordem/subgrupo, amostragem por rejeição do nonce e
 * escada de Montgomery na multiplicação escalar.
 */
object GenericEcdsa160 {
    private const val MIN_CURVE_BITS = 160
    private const val PRIME_CERTAINTY = 64

    data class SignaturePair(
        val r: ByteArray,
        val s: ByteArray,
    ) {
        fun toConcatenated(): ByteArray = r + s

        override fun equals(other: Any?): Boolean =
            other is SignaturePair && r.contentEquals(other.r) && s.contentEquals(other.s)

        override fun hashCode(): Int = 31 * r.contentHashCode() + s.contentHashCode()
    }

    private data class Point(val x: BigInteger, val y: BigInteger)

    private data class ValidatedCurve(
        val p: BigInteger,
        val a: BigInteger,
        val b: BigInteger,
        val n: BigInteger,
        val g: Point,
        val coordLen: Int,
    )

    fun isValidCurve(curve: EcCurveParams): Boolean =
        runCatching {
            validateCurve(curve)
            true
        }.getOrDefault(false)

    fun derivePublicKey(curve: EcCurveParams, privateKeyBytes: ByteArray): ByteArray {
        val vc = validateCurve(curve)
        val d = validatePrivateScalar(privateKeyBytes, vc.n)
        val q = multiplyLadder(d, vc.g, vc.p, vc.a, vc.n.bitLength())
            ?: error("Derivação de chave pública resultou no ponto infinito.")
        return toFixedBytes(q.x, vc.coordLen) + toFixedBytes(q.y, vc.coordLen)
    }

    fun sign(
        curve: EcCurveParams,
        privateKeyBytes: ByteArray,
        digest: ByteArray,
        random: SecureRandom = SecureRandom(),
    ): SignaturePair {
        val vc = validateCurve(curve)
        val d = validatePrivateScalar(privateKeyBytes, vc.n)
        val e = truncateHash(digest, vc.n)
        val dFixed = toFixedBytes(d, vc.coordLen)
        val mac = Mac.getInstance("HmacSHA256")
        val extra = ByteArray(32).also(random::nextBytes)
        try {
            mac.init(SecretKeySpec(dFixed, "HmacSHA256"))
            val orderBits = vc.n.bitLength()
            val sampleBytes = (orderBits + 7) / 8
            var counter = 0
            while (counter < 4096) {
                val seed = sampleNonceBytes(mac, digest, extra, counter, sampleBytes)
                var k = BigInteger(1, seed)
                val excessBits = seed.size * 8 - orderBits
                if (excessBits > 0) k = k.shiftRight(excessBits)
                // Amostragem por rejeição (elimina viés modular).
                if (k.signum() <= 0 || k >= vc.n) {
                    counter++
                    continue
                }
                val pt = multiplyLadder(k, vc.g, vc.p, vc.a, orderBits)
                if (pt == null) {
                    counter++
                    continue
                }
                val r = pt.x.mod(vc.n)
                if (r.signum() == 0) {
                    counter++
                    continue
                }
                val s = k.modInverse(vc.n).multiply(e.add(r.multiply(d))).mod(vc.n)
                if (s.signum() == 0) {
                    counter++
                    continue
                }
                return SignaturePair(toFixedBytes(r, vc.coordLen), toFixedBytes(s, vc.coordLen))
            }
            error("Não foi possível gerar nonce ECDSA válido.")
        } finally {
            dFixed.fill(0)
            extra.fill(0)
        }
    }

    fun verify(
        curve: EcCurveParams,
        publicKeyBytes: ByteArray,
        digest: ByteArray,
        signature: SignaturePair,
    ): Boolean = runCatching {
        val vc = validateCurve(curve)
        val pubPoint = parsePublicKey(publicKeyBytes, vc.coordLen) ?: return false
        if (pubPoint.x.signum() < 0 || pubPoint.x >= vc.p || pubPoint.y.signum() < 0 || pubPoint.y >= vc.p) {
            return false
        }
        if (!isOnCurve(pubPoint, vc.p, vc.a, vc.b)) return false
        // Verificação de subgrupo: n * Q == O.
        if (multiplyLadder(vc.n, pubPoint, vc.p, vc.a, vc.n.bitLength()) != null) return false

        val r = BigInteger(1, signature.r)
        val s = BigInteger(1, signature.s)
        if (r.signum() <= 0 || r >= vc.n || s.signum() <= 0 || s >= vc.n) return false

        val e = truncateHash(digest, vc.n)
        val w = s.modInverse(vc.n)
        val u1 = e.multiply(w).mod(vc.n)
        val u2 = r.multiply(w).mod(vc.n)
        val orderBits = vc.n.bitLength()
        val sum = add(
            multiplyLadder(u1, vc.g, vc.p, vc.a, orderBits),
            multiplyLadder(u2, pubPoint, vc.p, vc.a, orderBits),
            vc.p,
            vc.a,
        ) ?: return false
        sum.x.mod(vc.n) == r
    }.getOrDefault(false)

    private fun validateCurve(curve: EcCurveParams): ValidatedCurve {
        val p = BigInteger(1, curve.p)
        val n = BigInteger(1, curve.n)
        require(p.bitLength() >= MIN_CURVE_BITS && n.bitLength() >= MIN_CURVE_BITS) {
            "Curva ${curve.name} abaixo do mínimo seguro de $MIN_CURVE_BITS bits."
        }
        require(p.isProbablePrime(PRIME_CERTAINTY) && n.isProbablePrime(PRIME_CERTAINTY)) {
            "Módulo p ou ordem n da curva ${curve.name} não é primo."
        }
        val a = BigInteger(1, curve.a).mod(p)
        val b = BigInteger(1, curve.b).mod(p)
        val discriminant = a.pow(3).multiply(BigInteger.valueOf(4))
            .add(b.pow(2).multiply(BigInteger.valueOf(27))).mod(p)
        require(discriminant.signum() != 0) {
            "Curva ${curve.name} é singular (4a^3 + 27b^2 == 0 mod p)."
        }
        val gx = BigInteger(1, curve.gx)
        val gy = BigInteger(1, curve.gy)
        require(gx.signum() >= 0 && gx < p && gy.signum() >= 0 && gy < p) {
            "Coordenadas do ponto gerador G fora do corpo da curva ${curve.name}."
        }
        val g = Point(gx, gy)
        require(isOnCurve(g, p, a, b)) { "Ponto gerador G não pertence à curva ${curve.name}." }
        require(multiplyLadder(n, g, p, a, n.bitLength()) == null) {
            "Ordem do ponto gerador G não corresponde a n na curva ${curve.name}."
        }
        return ValidatedCurve(p, a, b, n, g, curve.coordinateByteLength())
    }

    private fun validatePrivateScalar(privateKeyBytes: ByteArray, n: BigInteger): BigInteger {
        val d = BigInteger(1, privateKeyBytes)
        require(d.signum() > 0 && d < n) { "Chave privada ECDSA fora do intervalo válido (1..n-1)." }
        return d
    }

    private fun sampleNonceBytes(
        mac: Mac,
        digest: ByteArray,
        extra: ByteArray,
        counter: Int,
        neededBytes: Int,
    ): ByteArray {
        val out = ByteArray(neededBytes)
        var filled = 0
        var blockIdx = 0
        while (filled < neededBytes) {
            mac.reset()
            mac.update(digest)
            mac.update(extra)
            mac.update(
                byteArrayOf(
                    (counter ushr 24).toByte(),
                    (counter ushr 16).toByte(),
                    (counter ushr 8).toByte(),
                    counter.toByte(),
                    blockIdx.toByte(),
                ),
            )
            val block = mac.doFinal()
            val copyLen = minOf(block.size, neededBytes - filled)
            System.arraycopy(block, 0, out, filled, copyLen)
            block.fill(0)
            filled += copyLen
            blockIdx++
        }
        return out
    }

    private fun parsePublicKey(bytes: ByteArray, coordLen: Int): Point? {
        val offset = if (bytes.size == coordLen * 2) {
            0
        } else if (bytes.size == coordLen * 2 + 1 && bytes[0] == 0x04.toByte()) {
            1
        } else {
            return null
        }
        val x = BigInteger(1, bytes.copyOfRange(offset, offset + coordLen))
        val y = BigInteger(1, bytes.copyOfRange(offset + coordLen, offset + coordLen * 2))
        return Point(x, y)
    }

    private fun truncateHash(digest: ByteArray, n: BigInteger): BigInteger {
        val raw = BigInteger(1, digest)
        val bitDiff = digest.size * 8 - n.bitLength()
        return (if (bitDiff > 0) raw.shiftRight(bitDiff) else raw).mod(n)
    }

    private fun isOnCurve(pt: Point, p: BigInteger, a: BigInteger, b: BigInteger): Boolean {
        val lhs = pt.y.multiply(pt.y).mod(p)
        val rhs = pt.x.multiply(pt.x).multiply(pt.x).add(a.multiply(pt.x)).add(b).mod(p)
        return lhs == rhs
    }

    private fun add(first: Point?, second: Point?, p: BigInteger, a: BigInteger): Point? {
        if (first == null) return second
        if (second == null) return first
        if (first.x == second.x) {
            if (first.y.add(second.y).mod(p).signum() == 0) return null
            return double(first, p, a)
        }
        val dx = second.x.subtract(first.x).mod(p)
        val slope = second.y.subtract(first.y).multiply(dx.modInverse(p)).mod(p)
        val x = slope.multiply(slope).subtract(first.x).subtract(second.x).mod(p)
        val y = slope.multiply(first.x.subtract(x)).subtract(first.y).mod(p)
        return Point(x, y)
    }

    private fun double(pt: Point, p: BigInteger, a: BigInteger): Point? {
        if (pt.y.signum() == 0) return null
        val num = pt.x.multiply(pt.x).multiply(BigInteger.valueOf(3)).add(a)
        val den = pt.y.shiftLeft(1).mod(p)
        val slope = num.multiply(den.modInverse(p)).mod(p)
        val x = slope.multiply(slope).subtract(pt.x.shiftLeft(1)).mod(p)
        val y = slope.multiply(pt.x.subtract(x)).subtract(pt.y).mod(p)
        return Point(x, y)
    }

    /** Escada de Montgomery com iteração uniforme sobre todos os bits da ordem da curva. */
    private fun multiplyLadder(
        scalar: BigInteger,
        pt: Point,
        p: BigInteger,
        a: BigInteger,
        bitWidth: Int,
    ): Point? {
        var r0: Point? = null
        var r1: Point? = pt
        for (i in (bitWidth - 1) downTo 0) {
            if (!scalar.testBit(i)) {
                r1 = add(r0, r1, p, a)
                r0 = r0?.let { double(it, p, a) }
            } else {
                r0 = add(r0, r1, p, a)
                r1 = r1?.let { double(it, p, a) }
            }
        }
        return r0
    }

    private fun toFixedBytes(value: BigInteger, length: Int): ByteArray {
        val raw = value.toByteArray()
        val out = ByteArray(length)
        val srcStart = if (raw.size > length) raw.size - length else 0
        val copyLen = raw.size - srcStart
        System.arraycopy(raw, srcStart, out, length - copyLen, copyLen)
        return out
    }
}
