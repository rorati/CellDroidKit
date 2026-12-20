package dev.celldroid.save

import java.io.Closeable
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.nio.charset.Charset
import java.nio.file.LinkOption
import java.nio.file.StandardOpenOption
import java.util.TreeMap

internal fun bounds(at: Long, n: Long, size: Long) {
    checkSave(at >= 0 && n >= 0 && at <= size - n, SaveErrorCode.OUT_OF_BOUNDS)
}
internal fun ByteArray.hex() = buildString {
    val digits = "0123456789ABCDEF"
    for (b in this@hex) {
        append(digits[(b.toInt() and 255) shr 4])
        append(digits[b.toInt() and 15])
    }
}

data class HexChangedRange(val offset: Long, val length: Int)
data class HexNumbers(val int8: Byte?, val int16: Short?, val int32: Int?, val int64: Long?,
                      val float32: Float?, val float64: Double?) {
    val uint8 get() = int8?.toUByte()
    val uint16 get() = int16?.toUShort()
    val uint32 get() = int32?.toUInt()
    val uint64 get() = int64?.toULong()
}
data class HexDataInspectorSnapshot(val be: HexNumbers, val le: HexNumbers, val ascii: String,
                                    val utf8: String, val shiftJis: String)

class PagedHexBuffer(file: File, private val pageSize: Int = 65536) : Closeable {
    init { checkSave(pageSize in 1..65536) }
    private val channel = io { FileChannel.open(SavePathSafety.checked(file), StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS) }
    val size = io { channel.size() }
    private val pages = LinkedHashMap<Long, ByteArray>(16, .75f, true)
    private val overlay = TreeMap<Long, ByteArray>()
    private data class Delta(val at: Long, val before: ByteArray, val after: ByteArray)
    private val past = ArrayDeque<Delta>()
    private val future = ArrayDeque<Delta>()

    private fun original(offset: Long, length: Int): ByteArray = io {
        checkSave(channel.isOpen, SaveErrorCode.IO_ERROR)
        bounds(offset, length.toLong(), size)
        val result = ByteArray(length)
        var done = 0
        while (done < length) {
            val at = offset + done
            val base = at - at % pageSize
            val page = pages.getOrPut(base) {
                if (pages.size == 15) pages.remove(pages.keys.first())
                val buf = ByteBuffer.allocate(minOf(pageSize.toLong(), size - base).toInt())
                while (buf.hasRemaining()) checkSave(channel.read(buf, base + buf.position()) > 0, SaveErrorCode.IO_ERROR)
                buf.array()
            }
            val start = (at - base).toInt()
            val count = minOf(length - done, page.size - start)
            page.copyInto(result, done, start, start + count)
            done += count
        }
        result
    }

    fun readRange(offset: Long, length: Int): ByteArray {
        val bytes = original(offset, length)
        var e = overlay.floorEntry(offset) ?: overlay.ceilingEntry(offset)
        while (e != null && e.key < offset + length) {
            val from = maxOf(offset, e.key)
            val to = minOf(offset + length, e.key + e.value.size)
            if (to > from) e.value.copyInto(bytes, (from-offset).toInt(), (from-e.key).toInt(), (to-e.key).toInt())
            e = overlay.higherEntry(e.key)
        }
        return bytes
    }

    private fun replace(at: Long, bytes: ByteArray) {
        val raw = original(at, bytes.size)
        val end = at + bytes.size
        var e = overlay.floorEntry(at) ?: overlay.ceilingEntry(at)
        while (e != null && e.key < end) {
            val (k, v) = e
            if (k + v.size > at) {
                overlay.remove(k)
                if (k < at) overlay[k] = v.copyOf((at-k).toInt())
                if (k + v.size > end) overlay[end] = v.copyOfRange((end-k).toInt(), v.size)
            }
            e = overlay.higherEntry(k)
        }
        var i = 0
        while (i < bytes.size) {
            if (bytes[i] == raw[i]) { i++; continue }
            val start = i
            while (i < bytes.size && bytes[i] != raw[i]) i++
            overlay[at + start] = bytes.copyOfRange(start, i)
        }
    }

    fun writeBytes(offset: Long, data: ByteArray) {
        val old = readRange(offset, data.size)
        if (old.contentEquals(data)) return
        replace(offset, data)
        val last = past.lastOrNull()
        if (last != null && last.at + last.after.size == offset && last.after.size + data.size <= 4096 && future.isEmpty()) {
            past.removeLast()
            past.add(Delta(last.at, last.before + old, last.after + data))
        } else past.add(Delta(offset, old, data.copyOf()))
        future.clear()
    }
    fun undo(): Boolean {
        val d = past.removeLastOrNull() ?: return false
        replace(d.at, d.before)
        future.add(d)
        return true
    }
    fun redo(): Boolean {
        val d = future.removeLastOrNull() ?: return false
        replace(d.at, d.after)
        past.add(d)
        return true
    }
    fun changedRanges(): List<HexChangedRange> = buildList {
        for ((at, bytes) in overlay) {
            val prev = lastOrNull()
            if (prev != null && prev.offset + prev.length == at && prev.length <= Int.MAX_VALUE - bytes.size)
                set(lastIndex, prev.copy(length = prev.length + bytes.size))
            else add(HexChangedRange(at, bytes.size))
        }
    }
    fun decodeInspector(offset: Long): HexDataInspectorSnapshot {
        bounds(offset, 1, size)
        val bytes = readRange(offset, minOf(32L, size-offset).toInt())
        fun numbers(order: ByteOrder): HexNumbers {
            val b = ByteBuffer.wrap(bytes).order(order)
            return HexNumbers(bytes[0], if (bytes.size >= 2) b.getShort(0) else null,
                if (bytes.size >= 4) b.getInt(0) else null, if (bytes.size >= 8) b.getLong(0) else null,
                if (bytes.size >= 4) b.getFloat(0) else null, if (bytes.size >= 8) b.getDouble(0) else null)
        }
        return HexDataInspectorSnapshot(numbers(ByteOrder.BIG_ENDIAN), numbers(ByteOrder.LITTLE_ENDIAN),
            bytes.toString(Charsets.US_ASCII), bytes.decodeToString(), bytes.toString(Charset.forName("Shift_JIS")))
    }
    fun findBytes(pattern: ByteArray, mask: ByteArray? = null, startOffset: Long = 0,
                  cancel: SaveCancellationToken? = null): Long {
        checkSave(pattern.isNotEmpty() && pattern.size <= 65536 && (mask == null || mask.size == pattern.size))
        bounds(startOffset, 0, size)
        var at = startOffset
        while (at <= size - pattern.size) {
            cancel?.check()
            val block = readRange(at, minOf(size-at, 65535L + pattern.size).toInt())
            outer@ for (i in 0..block.size-pattern.size) {
                if (i % 1024 == 0) cancel?.check()
                for (j in pattern.indices) if (((block[i+j].toInt() xor pattern[j].toInt()) and
                        (mask?.get(j)?.toInt() ?: -1)) != 0) continue@outer
                return at+i
            }
            at += 65536
        }
        return -1
    }
    fun saveToNewFile(destFile: File, cancel: SaveCancellationToken? = null) = io {
        cancel?.check()
        createNew(destFile) { out ->
            var at = 0L
            while (at < size) {
                cancel?.check()
                val bytes = readRange(at, minOf(size-at, 65536L).toInt())
                out.write(bytes)
                at += bytes.size
            }
        }
    }
    fun exportSelectionAsSavePatch(titleId: String, targetFileName: String, patchName: String,
                                   offset: Long, length: Int): String {
        SavePathSafety.validateRelative(targetFileName)
        checkSave(targetFileName.none { it in "*?" } && targetFileName.trim() == targetFileName &&
            listOf(titleId, patchName).all { s -> s.isNotBlank() && s.none { it.isISOControl() || it in "[]{}" } } &&
            !patchName.contains("(Required)", true) && length in 1..65536)
        return ";$titleId\n:$targetFileName\n[BSD:$patchName]\nwrite at 0x${offset.toString(16)}:${readRange(offset,length).hex()}\n"
    }
    override fun close() {
        pages.clear()
        overlay.clear()
        past.clear()
        future.clear()
        channel.close()
    }
}
