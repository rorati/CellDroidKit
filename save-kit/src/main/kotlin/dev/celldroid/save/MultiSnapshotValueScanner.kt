package dev.celldroid.save

import java.io.Closeable
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.Charset
import java.nio.file.Files
import kotlin.math.abs

enum class ValueScanType { INT8, INT16, INT32, INT64, FLOAT32, FLOAT64, STRING_ASCII, STRING_UTF8,
    STRING_UTF16_LE, STRING_UTF16_BE, STRING_SHIFT_JIS, AOB }
enum class ValueScanEndian { BE, LE, BOTH }
enum class ValueScanComparison { EXACT, EQUAL, NOT_EQUAL, GREATER, LESS, INCREASED, DECREASED, INCREASED_BY, DECREASED_BY }
data class ValueScanQuery(val type: ValueScanType, val value: String, val endian: ValueScanEndian = ValueScanEndian.BE,
                          val unsigned: Boolean = false, val tolerance: Double = 0.0)
data class ValueScanMatch(val offset: Long, val previousValue: String?, val currentValue: String, val endian: ValueScanEndian)

internal class PagedBitSet(dir: File) : Closeable {
    private val path = Files.createTempFile(SavePathSafety.checked(dir), "scan-", ".bits")
    fun read() = Files.newInputStream(path)
    fun write() = Files.newOutputStream(path)
    override fun close() { Files.deleteIfExists(path) }
}

internal class ScanCodec(val query: ValueScanQuery) {
    private val charset = when (query.type) {
        ValueScanType.STRING_ASCII -> Charsets.US_ASCII
        ValueScanType.STRING_UTF8 -> Charsets.UTF_8
        ValueScanType.STRING_UTF16_LE -> Charsets.UTF_16LE
        ValueScanType.STRING_UTF16_BE -> Charsets.UTF_16BE
        ValueScanType.STRING_SHIFT_JIS -> Charset.forName("Shift_JIS")
        else -> null
    }
    init {
        checkSave(query.tolerance.isFinite() && query.tolerance >= 0 && query.value.length in 1..196608)
        checkSave(charset?.newEncoder()?.canEncode(query.value) != false)
    }
    private val pattern = charset?.let { query.value.toByteArray(it) }
    private val aob = if (query.type == ValueScanType.AOB) query.value.filterNot(Char::isWhitespace).let {
        checkSave(it.length % 2 == 0)
        it.chunked(2).map { b -> if (b == "??") -1 else b.toUByte(16).toInt() }.toIntArray()
    } else null
    val width = when (query.type) {
        ValueScanType.INT8 -> 1
        ValueScanType.INT16 -> 2
        ValueScanType.INT32, ValueScanType.FLOAT32 -> 4
        ValueScanType.INT64, ValueScanType.FLOAT64 -> 8
        else -> pattern?.size ?: aob!!.size
    }
    private val numeric = pattern == null && aob == null
    private val floating = query.type == ValueScanType.FLOAT32 || query.type == ValueScanType.FLOAT64
    private val target = if (numeric && !floating) parse(query.value) else 0L
    private val real = if (floating) query.value.toDouble() else 0.0
    val orders = when {
        query.type == ValueScanType.STRING_UTF16_LE -> listOf(ValueScanEndian.LE)
        !numeric || width == 1 -> listOf(ValueScanEndian.BE)
        query.endian == ValueScanEndian.BOTH -> listOf(ValueScanEndian.BE, ValueScanEndian.LE)
        else -> listOf(query.endian)
    }
    init { checkSave(width in 1..65536 && real.isFinite()) }
    private fun parse(s: String) = if (query.unsigned) s.toULong().toLong() else s.toLong()
    private fun integer(b: ByteBuffer, i: Int): Long {
        val n = when (width) {
            1 -> b[i].toLong()
            2 -> b.getShort(i).toLong()
            4 -> b.getInt(i).toLong()
            else -> b.getLong(i)
        }
        return if (query.unsigned && width < 8) n and ((1L shl (width*8))-1) else n
    }
    private fun float(b: ByteBuffer, i: Int) = if (width == 4) b.getFloat(i).toDouble() else b.getDouble(i)
    fun display(b: ByteBuffer): String = when {
        charset != null -> b.array().toString(charset)
        aob != null -> b.array().hex()
        floating -> float(b,0).toString()
        query.unsigned -> integer(b,0).toULong().toString()
        else -> integer(b,0).toString()
    }

    fun predicate(op: ValueScanComparison, delta: String?): (ByteBuffer, ByteBuffer?, Int) -> Boolean {
        val by = op == ValueScanComparison.INCREASED_BY || op == ValueScanComparison.DECREASED_BY
        checkSave(!by || numeric && delta != null)
        val exact = op == ValueScanComparison.EXACT
        val constant = delta != null && (exact || op == ValueScanComparison.GREATER || op == ValueScanComparison.LESS)
        if (constant && !numeric) {
            val replacement = ScanCodec(query.copy(value = delta!!))
            checkSave(exact && replacement.width == width)
            return replacement.predicate(op, null)
        }
        val amount = if (numeric && !floating && delta != null) parse(delta) else target
        val epsilon = if (floating && delta != null) delta.toDouble() else real
        checkSave(epsilon.isFinite() && (!by || if (floating) epsilon >= 0 else query.unsigned || amount >= 0))
        return test@ { b, prev, i ->
            val cmp = when {
                !numeric -> {
                    var c = 0
                    for (j in 0 until width) {
                        val expected = if (!exact) prev!![i+j].toInt() and 255
                            else aob?.get(j) ?: (pattern!![j].toInt() and 255)
                        if (expected >= 0) c = (b[i+j].toInt() and 255) - expected
                        if (c != 0) break
                    }
                    c
                }
                floating -> {
                    val now = float(b,i)
                    val old = if (exact || constant) epsilon else float(prev!!,i)
                    val ref = if (!by) old else if (op == ValueScanComparison.INCREASED_BY) old + epsilon else old - epsilon
                    if (!now.isFinite() || !ref.isFinite()) return@test false
                    if (abs(now-ref) <= query.tolerance) 0 else now.compareTo(ref)
                }
                else -> {
                    val now = integer(b,i)
                    val old = if (exact || constant) amount else integer(prev!!,i)
                    val c = if (query.unsigned) now.toULong().compareTo(old.toULong()) else now.compareTo(old)
                    if (by) return@test if (op == ValueScanComparison.INCREASED_BY) c >= 0 && now-old == amount
                        else c <= 0 && old-now == amount
                    c
                }
            }
            when (op) {
                ValueScanComparison.NOT_EQUAL -> cmp != 0
                ValueScanComparison.GREATER, ValueScanComparison.INCREASED -> cmp > 0
                ValueScanComparison.LESS, ValueScanComparison.DECREASED -> cmp < 0
                else -> cmp == 0
            }
        }
    }
}

class ValueScanSession internal constructor(internal val dir: File, internal val codec: ScanCodec,
                                           internal var current: File, internal var identity: SaveFileIdentity,
                                           internal var bits: PagedBitSet) : Closeable {
    internal var previous: File? = null
    internal var priorIdentity: SaveFileIdentity? = null
    var count = 0L
        internal set
    internal fun verify() {
        checkSave(identity == SaveFileIdentity.read(current) &&
            previous?.let { SaveFileIdentity.read(it) } == priorIdentity, SaveErrorCode.FILE_IDENTITY_MISMATCH)
    }
    fun cleanup() = io { bits.close() }
    override fun close() = cleanup()
}

object MultiSnapshotValueScanner {
    private fun ValueScanEndian.order() = if (this == ValueScanEndian.LE) ByteOrder.LITTLE_ENDIAN else ByteOrder.BIG_ENDIAN
    fun firstScan(file: File, query: ValueScanQuery, workDir: File, cancel: SaveCancellationToken? = null) = io {
        val s = ValueScanSession(workDir, ScanCodec(query), file, SaveFileIdentity.read(file), PagedBitSet(workDir))
        try {
            s.count = scan(s, file, s.bits, ValueScanComparison.EXACT, null, cancel)
            s.verify()
            s
        } catch (e: Throwable) { s.close(); throw e }
    }

    fun nextScan(session: ValueScanSession, nextFile: File, comparison: ValueScanComparison,
                 deltaValue: String? = null, cancel: SaveCancellationToken? = null) = io {
        val s = session
        val id = SaveFileIdentity.read(nextFile)
        checkSave(id.sizeBytes == s.identity.sizeBytes, SaveErrorCode.FILE_IDENTITY_MISMATCH)
        val bits = PagedBitSet(s.dir)
        try {
            val count = scan(s, nextFile, bits, comparison, deltaValue, cancel)
            s.verify()
            checkSave(id == SaveFileIdentity.read(nextFile), SaveErrorCode.FILE_IDENTITY_MISMATCH)
            s.bits.close()
            s.bits = bits
            s.previous = s.current
            s.priorIdentity = s.identity
            s.current = nextFile
            s.identity = id
            s.count = count
            s
        } catch (e: Throwable) { bits.close(); throw e }
    }

    private fun scan(s: ValueScanSession, file: File, result: PagedBitSet, comparison: ValueScanComparison,
                     delta: String?, cancel: SaveCancellationToken?): Long {
        cancel?.check()
        val codec = s.codec
        val test = codec.predicate(comparison, delta)
        val first = result === s.bits
        val lanes = codec.orders.size
        var count = 0L
        val page = ByteArray(65536)
        PagedHexBuffer(file).use { current ->
            (if (first) null else PagedHexBuffer(s.current)).use { previous ->
                (if (first) null else java.io.DataInputStream(s.bits.read())).use { input ->
                    result.write().use { out ->
                        var at = 0L
                        while (at <= current.size-codec.width) {
                            cancel?.check()
                            val n = minOf(current.size-codec.width-at+1, 524288L/lanes).toInt()
                            val len = (n*lanes+7)/8
                            if (input == null) page.fill(0) else input.readFully(page,0,len)
                            val bytes = n+codec.width-1
                            val now = ByteBuffer.wrap(current.readRange(at,bytes))
                            val old = previous?.let { ByteBuffer.wrap(it.readRange(at,bytes)) }
                            for (lane in codec.orders.indices) {
                                val order = codec.orders[lane].order()
                                now.order(order)
                                old?.order(order)
                                for (i in 0 until n) {
                                    if (i % 4096 == 0) cancel?.check()
                                    val bit = i*lanes+lane
                                    val k = bit shr 3
                                    val mask = 1 shl (bit and 7)
                                    val flags = page[k].toInt()
                                    if (!first && flags and mask == 0) continue
                                    if (test(now,old,i)) {
                                        page[k] = (flags or mask).toByte()
                                        count++
                                    } else page[k] = (flags and mask.inv()).toByte()
                                }
                            }
                            out.write(page,0,len)
                            at += n
                        }
                    }
                }
            }
        }
        return count
    }

    fun readMatches(session: ValueScanSession, limit: Int = 100, offset: Long = 0): List<ValueScanMatch> = io {
        checkSave(limit in 1..10000 && offset >= 0)
        session.verify()
        val codec = session.codec
        checkSave(limit.toLong()*codec.width <= 4194304, SaveErrorCode.SIZE_LIMIT_EXCEEDED)
        val matches = mutableListOf<ValueScanMatch>()
        var skip = offset
        session.bits.read().buffered(65536).use { input ->
            PagedHexBuffer(session.current).use { current ->
                session.previous?.let { PagedHexBuffer(it) }.use { prev ->
                    var base = 0L
                    while (matches.size < limit) {
                        val flags = input.read()
                        if (flags < 0) break
                        if (flags != 0) for (j in 0..7) {
                            if (flags and (1 shl j) == 0 || skip-- > 0) continue
                            val at = (base+j)/codec.orders.size
                            val order = codec.orders[((base+j)%codec.orders.size).toInt()]
                            fun show(b: PagedHexBuffer) = codec.display(ByteBuffer.wrap(b.readRange(at,codec.width)).order(order.order()))
                            matches.add(ValueScanMatch(at,prev?.let(::show),show(current),order))
                            if (matches.size == limit) break
                        }
                        base += 8
                    }
                }
            }
        }
        matches
    }
}
