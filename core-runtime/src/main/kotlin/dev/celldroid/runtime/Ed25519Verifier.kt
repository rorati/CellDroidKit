package dev.celldroid.runtime

import java.math.BigInteger
import java.security.MessageDigest

/** Verificador Ed25519 plugável (permite trocar por implementação nativa no host). */
fun interface Ed25519Verifier {
    fun verify(publicKey32: ByteArray, message: ByteArray, signature64: ByteArray): Boolean
}

/**
 * Verificação Ed25519 (PureEdDSA) conforme RFC 8032 §5.1.7, em Kotlin puro.
 *
 * Não depende do provedor JCA `Ed25519` (indisponível em runtimes Android antigos).
 * Regras aplicadas (modo estrito):
 * - `publicKey32.size == 32` e `signature64.size == 64`;
 * - decodificação canônica de `A` e `R` (§5.1.3): `y < p`, ponto na curva,
 *   rejeição de `x = 0` com bit de sinal 1;
 * - `S < L` (rejeita maleabilidade);
 * - rejeição de `A` e `R` de pequena ordem (`[8]P == identidade`);
 * - equação exata sem cofator: `[S]B == R + [k]A`, com `k = SHA-512(R || A || M) mod L`.
 *
 * Operações usam apenas dados públicos; não há requisito de tempo constante.
 */
object Ed25519JvmVerifier : Ed25519Verifier {

    private val P: BigInteger = BigInteger.ONE.shiftLeft(255).subtract(BigInteger.valueOf(19))
    private val L: BigInteger = BigInteger.ONE.shiftLeft(252)
        .add(BigInteger("27742317777372353535851937790883648493"))
    private val TWO: BigInteger = BigInteger.valueOf(2)
    private val D: BigInteger = BigInteger.valueOf(-121665)
        .multiply(BigInteger.valueOf(121666).modInverse(P)).mod(P)
    private val SQRT_M1: BigInteger = TWO.modPow(P.subtract(BigInteger.ONE).shiftRight(2), P)
    private val Y_MASK: BigInteger = BigInteger.ONE.shiftLeft(255).subtract(BigInteger.ONE)
    private val SQRT_EXP: BigInteger = P.add(BigInteger.valueOf(3)).shiftRight(3)

    /** Ponto em coordenadas estendidas (X:Y:Z:T), com x = X/Z, y = Y/Z, x*y = T/Z. */
    private class Point(val x: BigInteger, val y: BigInteger, val z: BigInteger, val t: BigInteger)

    private val IDENTITY = Point(BigInteger.ZERO, BigInteger.ONE, BigInteger.ONE, BigInteger.ZERO)

    private val BASE: Point = run {
        val gy = BigInteger.valueOf(4).multiply(BigInteger.valueOf(5).modInverse(P)).mod(P)
        val gx = recoverX(gy, 0) ?: error("Ponto base Ed25519 inválido")
        Point(gx, gy, BigInteger.ONE, gx.multiply(gy).mod(P))
    }

    override fun verify(publicKey32: ByteArray, message: ByteArray, signature64: ByteArray): Boolean {
        if (publicKey32.size != 32 || signature64.size != 64) return false
        val rBytes = signature64.copyOfRange(0, 32)
        val sBytes = signature64.copyOfRange(32, 64)

        val s = decodeLittleEndian(sBytes)
        if (s >= L) return false

        val a = decompress(publicKey32) ?: return false
        val r = decompress(rBytes) ?: return false
        if (isSmallOrder(a) || isSmallOrder(r)) return false

        val digest = MessageDigest.getInstance("SHA-512").run {
            update(rBytes)
            update(publicKey32)
            update(message)
            digest()
        }
        val k = decodeLittleEndian(digest).mod(L)

        val left = scalarMul(BASE, s)
        val right = add(r, scalarMul(a, k))
        return pointEquals(left, right)
    }

    // ---- Aritmética de curva (RFC 8032 §5.1.4) ----

    private fun add(p1: Point, p2: Point): Point {
        val a = p1.y.subtract(p1.x).multiply(p2.y.subtract(p2.x)).mod(P)
        val b = p1.y.add(p1.x).multiply(p2.y.add(p2.x)).mod(P)
        val c = TWO.multiply(p1.t).multiply(p2.t).multiply(D).mod(P)
        val d = TWO.multiply(p1.z).multiply(p2.z).mod(P)
        val e = b.subtract(a)
        val f = d.subtract(c)
        val g = d.add(c)
        val h = b.add(a)
        return Point(
            e.multiply(f).mod(P),
            g.multiply(h).mod(P),
            f.multiply(g).mod(P),
            e.multiply(h).mod(P),
        )
    }

    private fun scalarMul(point: Point, scalar: BigInteger): Point {
        var q = IDENTITY
        var addend = point
        var n = scalar
        while (n.signum() > 0) {
            if (n.testBit(0)) q = add(q, addend)
            addend = add(addend, addend)
            n = n.shiftRight(1)
        }
        return q
    }

    private fun pointEquals(p1: Point, p2: Point): Boolean {
        val dx = p1.x.multiply(p2.z).subtract(p2.x.multiply(p1.z)).mod(P)
        val dy = p1.y.multiply(p2.z).subtract(p2.y.multiply(p1.z)).mod(P)
        return dx.signum() == 0 && dy.signum() == 0
    }

    private fun isSmallOrder(point: Point): Boolean {
        val p2 = add(point, point)
        val p4 = add(p2, p2)
        val p8 = add(p4, p4)
        return pointEquals(p8, IDENTITY)
    }

    // ---- Codificação (RFC 8032 §5.1.3) ----

    private fun recoverX(y: BigInteger, sign: Int): BigInteger? {
        if (y >= P) return null
        val y2 = y.multiply(y).mod(P)
        val x2 = y2.subtract(BigInteger.ONE)
            .multiply(D.multiply(y2).add(BigInteger.ONE).modInverse(P))
            .mod(P)
        if (x2.signum() == 0) {
            return if (sign != 0) null else BigInteger.ZERO
        }
        var x = x2.modPow(SQRT_EXP, P)
        if (x.multiply(x).subtract(x2).mod(P).signum() != 0) {
            x = x.multiply(SQRT_M1).mod(P)
        }
        if (x.multiply(x).subtract(x2).mod(P).signum() != 0) return null
        if ((if (x.testBit(0)) 1 else 0) != sign) x = P.subtract(x)
        return x
    }

    private fun decompress(encoded: ByteArray): Point? {
        if (encoded.size != 32) return null
        val raw = decodeLittleEndian(encoded)
        val sign = if (raw.testBit(255)) 1 else 0
        val y = raw.and(Y_MASK)
        val x = recoverX(y, sign) ?: return null
        return Point(x, y, BigInteger.ONE, x.multiply(y).mod(P))
    }

    private fun decodeLittleEndian(bytes: ByteArray): BigInteger {
        val be = ByteArray(bytes.size)
        for (i in bytes.indices) be[i] = bytes[bytes.size - 1 - i]
        return BigInteger(1, be)
    }
}
