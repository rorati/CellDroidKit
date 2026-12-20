package dev.celldroid.save

import java.nio.charset.Charset
import java.util.zip.DeflaterOutputStream
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SavePatchEngineTest {
    @get:Rule val tmp = TemporaryFolder()
    private val src by lazy { tmp.newFolder() }
    private val f by lazy { src.resolve("data").apply { writeBytes(ByteArray(64)) } }
    private val engine = SavePatchEngine
    private fun plan(body: String, lang: String = "BSD"): SavePatchPlan {
        f
        return SavePatchPlan(engine.parse(":data\n[$lang:test]\n$body".encodeToByteArray()),setOf("test"))
    }
    private fun run(p: SavePatchPlan): ByteArray {
        val out = tmp.root.resolve("copy-"+tmp.root.list()!!.size)
        engine.applyPatchToCopy(src,out,p)
        return out.resolve("data").readBytes()
    }
    @Test fun verifiedCopyChecksChangesOutsidePreviewPage() {
        f.writeBytes(ByteArray(202))
        val plan = plan((0..100).joinToString("\n") { "write at ${(it * 2).toString(16)}:FF" })
        val preview = engine.previewPatch(src, plan)
        assertEquals(100, preview.diffs.size)
        assertEquals(101L, preview.changedBytes)
        f.writeBytes(ByteArray(202).also { it[200] = 1 })
        val dest = tmp.root.resolve("stale")
        val error = assertThrows(SaveKitException::class.java) {
            engine.applyVerifiedPatchToCopy(src, dest, plan, preview.planSha256)
        }
        assertEquals(SaveErrorCode.FILE_IDENTITY_MISMATCH, error.code)
        assertFalse(dest.exists())
    }

    @Test fun options() {
        f
        val text = ";meta\n:da?*\n[GROUP:Grüp]\n[BSD:init (Required)]\nwrite at 0:01\n[BSD:café]\n{N}FF=Max{/N}\nwrite at 1:{N}\n[GROUP:\\]"
        val p = SavePatchPlan(engine.parse(text.toByteArray(Charset.forName("windows-1252"))),setOf("café"))
        assertEquals("Grüp",p.patch.entries.last().group)
        assertThrows(SaveKitException::class.java) { engine.previewPatch(src,p) }
        val selected = p.copy(choices=mapOf("N" to "FF"))
        val diff = engine.previewPatch(src,selected).diffs.single()
        assertArrayEquals(byteArrayOf(1,-1),diff.after)
        assertEquals("data",diff.targetFile)
        assertArrayEquals(diff.after,run(selected).take(2).toByteArray())
        assertArrayEquals(ByteArray(64),f.readBytes())
    }
    @Test fun opcodes() {
        val p = plan("""
            00000000 00000011
            10000001 00003412
            20000003 11223344
            30000000 00000001
            40000007 00000005
            40030001 00000001
            50000007 00000003
            5000000A 00000000
            6100000D 0000ABCD
            7000000F 000000FF
            80010004 11223344
            0800000D 00000033
            94000000 00000001
            08000000 000000AA
            A0000011 00000003
            AABBCC00 00000000
            B0010003 05060700
            0800000A 000000DD
            C0010003 00000007
            0800000B 000000EE
            D0000001 01201234
            00000016 00000055
            D0000001 01200000
            00000017 00000077
        """.trimIndent(),"SW")
        val bytes = run(p)
        assertEquals("12341211223344050607050607CDABFF33AABBCCDDEE5500",bytes.copyOf(24).hex())
        assertEquals(-86,bytes.last().toInt())
    }
    @Test fun highPointer() {
        f.writeBytes(ByteArray(0x1000001))
        val p = plan("95000000 01000000\n08000000 00000042","SW")
        assertEquals(0x1000000L,engine.previewPatch(src,p).diffs.single().offset)
    }
    @Test fun script() {
        val host = SavePatchHostVars(username="sample".encodeToByteArray())
        val key = ByteArray(16) { it.toByte() }.hex()
        val p = plan("""
            write at 0:ABCD
            search ABCD
            write next 2:[host_username]
            copy 0,8,8
            set range:0,F
            set [v]:crc32
            write at 10:[v]
            encrypt aes_cbc($key,$key)
            decrypt aes_cbc($key,$key)
            set range:0,EOF
            compress zlib
            decompress zlib
        """.trimIndent()).copy(host=host)
        val bytes = run(p)
        assertArrayEquals(bytes.copyOf(8),bytes.copyOfRange(8,16))
        assertEquals("sample",bytes.decodeToString(2,8))
        assertFalse(host.toString().contains("sample"))
        host.clear()
        assertTrue(host.username!!.all { it == 0.toByte() })
    }
    @Test fun vectors() {
        f.writeBytes("123456789".encodeToByteArray()+ByteArray(32))
        for ((name,expected) in mapOf("crc16" to "BB3D","crc32" to "CBF43926","adler32" to "091E01DE",
            "crc64_ecma" to "6C40DF5F0B497347","crc64_iso" to "B90956C775A41001","md5" to "25F9E794323B453885F5181F1B624D0B")) {
            val bytes = run(plan("set range:0,8\nset [x]:$name\nwrite at 9:[x]"))
            assertEquals(expected,bytes.copyOfRange(9,9+expected.length/2).hex())
        }
    }
    @Test fun pythonHeadersNeverUseDefaultExecutor() {
        f
        for ((header, name) in listOf("PYTHON" to "PYTHON", "PYTHON Extra" to "Extra",
            "PYTHON:Title" to "Title", "python\tMore" to "More")) {
            val patch = engine.parse(":data\n[DEFAULT:SW]\n[LE]\n[Max Gold]\n00000000 00000011\n[BE]\n[$header]\npass".encodeToByteArray())
            val (sw, python) = patch.entries
            assertEquals(SavePatchLanguage.SW, sw.language)
            assertTrue(sw.littleEndian)
            assertFalse(python.littleEndian)
            assertEquals(name, python.name)
            assertEquals(SavePatchLanguage.PYTHON, python.language)
            val preview = engine.previewPatch(src, SavePatchPlan(patch, setOf("Max Gold", name)))
            assertEquals(SavePatchUnsupportedReason.MICROPYTHON_V1, preview.unsupportedEntries.single().unsupportedReason)
            assertTrue(preview.diffs.isEmpty())
            assertTrue(engine.previewPatch(src, SavePatchPlan(patch, setOf(sw.name))).diffs.isNotEmpty())
        }
    }

    @Test fun publicPathCheckRejectsLinkAndItsChildren() {
        val link = tmp.root.resolve("link")
        java.nio.file.Files.createSymbolicLink(link.toPath(), src.toPath())
        assertEquals(src.toPath().toAbsolutePath().normalize(), SavePathSafety.requireSafePath(src))
        for (file in listOf(link, link.resolve("data"))) {
            val failure = assertThrows(SaveKitException::class.java) { SavePathSafety.requireSafePath(file) }
            assertEquals(SaveErrorCode.SYMLINK_REJECTED, failure.code)
        }
    }

    @Test fun rejection() {
        val python = plan("pass","PYTHON")
        assertEquals(SavePatchUnsupportedReason.MICROPYTHON_V1,engine.previewPatch(src,python).unsupportedEntries.single().unsupportedReason)
        assertThrows(SaveKitException::class.java) { engine.parse(":../x".encodeToByteArray()) }
        for (p in listOf(python,plan("insert at 0:01").copy(platform=SavePlatform.CLASSIC_1),
            plan("delete at 0:01").copy(platform=SavePlatform.CLASSIC_1),plan("write at 0:FF\nwrite at FF:FF"),
            plan("write at 0:FF").copy(maxInstructions=1))) {
            val dest = tmp.root.resolve("reject")
            assertThrows(SaveKitException::class.java) { engine.applyPatchToCopy(src,dest,p) }
            assertFalse(dest.exists())
        }
    }
    @Test fun bomb() {
        DeflaterOutputStream(f.outputStream()).use { out ->
            val buf = ByteArray(65536)
            repeat(1025) { out.write(buf) }
        }
        val ex = assertThrows(SaveKitException::class.java) { run(plan("decompress zlib")) }
        assertEquals(SaveErrorCode.ZIP_BOMB,ex.code)
    }
    @Test fun allCiphersRoundTrip() {
        val original = ByteArray(64) { it.toByte() }
        f.writeBytes(original)
        for (name in listOf("aes_ecb","aes_cbc","aes_ctr","blowfish","des3")) {
            val key = ByteArray(if (name=="des3") 24 else 16) { (it+3).toByte() }.hex()
            val iv = if (name=="aes_cbc" || name=="aes_ctr") ","+ByteArray(16).hex() else ""
            val spec = "$name($key$iv)"
            assertFalse(original.contentEquals(run(plan("encrypt $spec"))))
            assertArrayEquals(original,run(plan("encrypt $spec\ndecrypt $spec")))
        }
    }
    @Test fun checksumCommands() {
        f.writeBytes(ByteArray(64) { it.toByte() })
        for (name in listOf("crc32big","sha1","sha256","hmac_sha1(0102)","hmac_sha256(0102)","adler16",
            "fletcher16","fletcher32","murmur3_32","fnv1","djb2","sdbm","jenkins_oaat","add","wadd",
            "wadd_le","dwadd","dwadd_le","qwadd","wsub","xor")) {
            val result = run(plan("set range:0,F\nset [result]:$name\nwrite at 10:[result]"))
            assertFalse(name,result.contentEquals(f.readBytes()))
        }
    }
    @Test fun cancelledCopyCleansUp() {
        val p = plan("write at 0:AA")
        val dest = tmp.root.resolve("cancelled")
        val ex = assertThrows(SaveKitException::class.java) {
            engine.applyPatchToCopy(src,dest,p) { tmp.root.listFiles()!!.any { it.name.startsWith(".patch-") } }
        }
        assertEquals(SaveErrorCode.CANCELLED,ex.code)
        assertEquals(listOf(src),tmp.root.listFiles()!!.toList())
        assertTrue(dest.mkdir())
        assertThrows(SaveKitException::class.java) { engine.applyPatchToCopy(src,dest,p) }
        assertTrue(dest.isDirectory)
    }
}
