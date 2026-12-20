package dev.celldroid.core.crypto

import dev.celldroid.core.self.SelfSignerEngine
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class BinaryKeyBundleParserTest {
    @get:Rule val temp = TemporaryFolder()

    // Curva pública padrão secp160r1 (ordem de 161 bits)
    private val secp160r1 = EcCurveParams(
        name = "test-secp160r1",
        p = hex("ffffffffffffffffffffffffffffffff7fffffff"),
        a = hex("ffffffffffffffffffffffffffffffff7ffffffc"),
        b = hex("1c97befc54bd7a8b65acf89f81d4d4adc565fa45"),
        n = hex("0100000000000000000001f4c8f927aed3ca752257"),
        gx = hex("4a96b5688ef573284664698968c38bb913cbfc82"),
        gy = hex("23a628553168947d59dcc912042351377ac5fb32"),
    )

    // Curva pública padrão secp160k1 (ordem de 161 bits? Usar brainpoolP160r1 cuja ordem cabe em 20 B -> prefixo 0x00 em 21 B)
    private val brainpoolP160r1 = EcCurveParams(
        name = "test-brainpoolP160r1",
        p = hex("e95e4a5f737059dc60dfc7ad95b3d8139515620f"),
        a = hex("340e7be2a280eb74e2be61bada745d97e8f7c300"),
        b = hex("1e589a8595423412134faa2dbdec95c8d8675e58"),
        n = hex("e95e4a5f737059dc60df5991d45029409e60fc09"),
        gx = hex("bed5af16ea3f6a4f62938c4631eb5af7bdbcdbc3"),
        gy = hex("1667cb477a1a8ec338f94741669c976316da6321"),
    )

    private fun buildCurveRecord(curve: EcCurveParams, xorMask: Int = 0x00): ByteArray {
        val rec = ByteArray(BinaryKeyBundleParser.CURVE_RECORD_BYTES)
        curve.p.copyInto(rec, 0)
        curve.a.copyInto(rec, 20)
        curve.b.copyInto(rec, 40)
        val nStart = 60 + (21 - curve.n.size)
        curve.n.copyInto(rec, nStart)
        curve.gx.copyInto(rec, 81)
        curve.gy.copyInto(rec, 101)
        if (xorMask != 0) {
            for (i in rec.indices) rec[i] = ((rec[i].toInt() and 0xFF) xor xorMask).toByte()
        }
        return rec
    }

    private fun buildCurvesTable(entries: Map<Int, EcCurveParams>, xorMask: Int = 0x00): ByteArray {
        val table = ByteArray(BinaryKeyBundleParser.STANDARD_CURVES_TABLE_BYTES)
        if (xorMask != 0) {
            table.fill(xorMask.toByte())
        }
        entries.forEach { (idx, curve) ->
            buildCurveRecord(curve, xorMask).copyInto(table, idx * BinaryKeyBundleParser.CURVE_RECORD_BYTES)
        }
        return table
    }

    private fun ctypeBe4(ctype: Int): ByteArray =
        ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(ctype).array()

    @Test
    fun parseCurvesBinarySupportsPlainAndXorFFAndNormalizesLeadingZeroOrder() {
        val tablePlain = buildCurvesTable(mapOf(2 to secp160r1, 5 to brainpoolP160r1), xorMask = 0x00)
        val tableXor = buildCurvesTable(mapOf(2 to secp160r1, 5 to brainpoolP160r1), xorMask = 0xFF)
        assertTrue(BinaryKeyBundleParser.isBinaryCurveTableCandidate(tableXor))

        for (raw in listOf(tablePlain, tableXor)) {
            val parsed = BinaryKeyBundleParser.parseCurvesBinary(raw)
            assertEquals(2, parsed.size)
            assertEquals(21, parsed[2]!!.n.size)
            assertEquals(20, parsed[5]!!.n.size)
            assertEquals(20, parsed[5]!!.coordinateByteLength())
            assertArrayEquals(brainpoolP160r1.n, parsed[5]!!.n)
            parsed.values.forEach { it.clear() }
        }

        // Invalid length must throw INVALID_BINARY_BUNDLE
        try {
            BinaryKeyBundleParser.parseCurvesBinary(ByteArray(100))
            fail("Esperava KeyParseException para tamanho inválido")
        } catch (e: KeyParseException) {
            assertEquals(KeyParseErrorKind.INVALID_BINARY_BUNDLE, e.kind)
        }

        // Non-prime curve must be rejected
        val invalidCurve = ByteArray(BinaryKeyBundleParser.CURVE_RECORD_BYTES) { 0x02 }
        try {
            BinaryKeyBundleParser.parseCurvesBinary(invalidCurve)
            fail("Esperava KeyParseException para curva não-prima")
        } catch (e: KeyParseException) {
            assertEquals(KeyParseErrorKind.INVALID_BINARY_BUNDLE, e.kind)
        }
    }

    @Test
    fun parseBinaryEntriesZipAndDirectoryRoundTripWithSelfSigner() {
        val validPriv = ByteArray(21) { if (it == 0) 0 else (0x21 + it).toByte() }
        val validPub = GenericEcdsa160.derivePublicKey(brainpoolP160r1, validPriv)
        val erk = ByteArray(32) { (0x10 + it).toByte() }
        val riv = ByteArray(16) { (0x50 + it).toByte() }
        val badPriv24 = ByteArray(24) { 0xFE.toByte() }
        val tableXor = buildCurvesTable(mapOf(7 to brainpoolP160r1), xorMask = 0xFF)

        val dir = temp.newFolder("synth_bundle")
        val sub = File(dir, "nested").apply { mkdirs() }
        File(sub, "curves").writeBytes(tableXor)
        File(sub, "README.txt").writeText("ignored")
        File(sub, "app-key-0001").writeBytes(erk)
        File(sub, "app-iv-0001").writeBytes(riv)
        File(sub, "app-pub-0001").writeBytes(validPub)
        File(sub, "app-priv-0001").writeBytes(validPriv)
        File(sub, "app-ctype-0001").writeBytes(ctypeBe4(7))
        // Extra entry with invalid 24-byte priv scalar: must drop priv but retain DECRYPT_SELF
        File(sub, "app-key-0002").writeBytes(erk)
        File(sub, "app-iv-0002").writeBytes(riv)
        File(sub, "app-pub-0002").writeBytes(validPub)
        File(sub, "app-priv-0002").writeBytes(badPriv24)
        File(sub, "app-ctype-0002").writeBytes(ctypeBe4(7))

        val zipOut = ByteArrayOutputStream()
        ZipOutputStream(zipOut).use { zos ->
            sub.listFiles()!!.sortedBy { it.name }.forEach { f ->
                zos.putNextEntry(ZipEntry("nested/${f.name}"))
                zos.write(f.readBytes())
                zos.closeEntry()
            }
        }
        val zipBytes = zipOut.toByteArray()
        assertTrue(BinaryKeyBundleParser.isZipMagic(zipBytes))

        val fromDir = BinaryKeyBundleParser.parseDirectory(dir)
        val fromZip = BinaryKeyBundleParser.parseZip(ByteArrayInputStream(zipBytes))
        try {
            for (ks in listOf(fromDir, fromZip)) {
                assertEquals(1, ks.curves.size)
                assertEquals(2, ks.scetoolKeys.size)
                assertTrue(KeyCapability.DECRYPT_SELF in ks.capabilities())
                assertTrue(KeyCapability.SIGN_SELF in ks.capabilities())
                val entry1 = ks.scetoolKeys.first { it.name == "app-0001" }
                val entry2 = ks.scetoolKeys.first { it.name == "app-0002" }
                assertNotNull(entry1.priv)
                assertNull(entry2.priv)
                assertTrue(entry2.canDecrypt())

                val elf = temp.newFile("sample_${System.nanoTime()}.elf")
                val elfBytes = ByteArray(256) { (it xor 0x33).toByte() }.also {
                    it[0] = 0x7F; it[1] = 'E'.code.toByte(); it[2] = 'L'.code.toByte(); it[3] = 'F'.code.toByte()
                }
                elf.writeBytes(elfBytes)
                val outSelf = File(temp.root, "out_${System.nanoTime()}.self")
                val outElf = File(temp.root, "dec_${System.nanoTime()}.elf")
                val signer = SelfSignerEngine()
                signer.signElfToSelf(elf, outSelf, ks)
                signer.decryptSelfToElf(outSelf, outElf, ks)
                assertArrayEquals(elfBytes, outElf.readBytes())
            }
        } finally {
            fromDir.clear()
            fromZip.clear()
        }
    }

    @Test
    fun parseZipRejectsZipSlipAndZipBombLimits() {
        val slipBytes = ByteArrayOutputStream().also { baos ->
            ZipOutputStream(baos).use { zos ->
                zos.putNextEntry(ZipEntry("../evil-key-0001"))
                zos.write(ByteArray(32))
                zos.closeEntry()
            }
        }.toByteArray()
        try {
            BinaryKeyBundleParser.parseZip(ByteArrayInputStream(slipBytes))
            fail("Esperava rejeição de Zip Slip")
        } catch (e: KeyParseException) {
            assertEquals(KeyParseErrorKind.INVALID_BINARY_BUNDLE, e.kind)
        }

        val bombBytes = ByteArrayOutputStream().also { baos ->
            ZipOutputStream(baos).use { zos ->
                zos.putNextEntry(ZipEntry("app-key-0001"))
                val chunk = ByteArray(64 * 1024)
                repeat(65) { zos.write(chunk) } // 4 MiB + 64 KiB
                zos.closeEntry()
            }
        }.toByteArray()
        try {
            BinaryKeyBundleParser.parseZip(ByteArrayInputStream(bombBytes))
            fail("Esperava rejeição de Zip Bomb")
        } catch (e: KeyParseException) {
            assertEquals(KeyParseErrorKind.BUNDLE_TOO_LARGE, e.kind)
        }

        // Directory entry carrying unexpected payload bytes must be rejected
        // (includes a valid key entry so failure cannot be caused by an empty bundle)
        val dirWithData = ByteArrayOutputStream().also { baos ->
            ZipOutputStream(baos).use { zos ->
                zos.putNextEntry(ZipEntry("app-key-0001"))
                zos.write(ByteArray(32) { 0x11 })
                zos.closeEntry()
                zos.putNextEntry(ZipEntry("fake_dir/"))
                zos.write(ByteArray(32) { 0x42 })
                zos.closeEntry()
            }
        }.toByteArray()
        try {
            BinaryKeyBundleParser.parseZip(ByteArrayInputStream(dirWithData))
            fail("Esperava rejeição de diretório ZIP com conteúdo")
        } catch (e: KeyParseException) {
            assertEquals(KeyParseErrorKind.INVALID_BINARY_BUNDLE, e.kind)
        }

        // Curve with prime order n that does NOT satisfy n * G == O must be rejected
        val wrongOrderCurve = EcCurveParams(
            name = "bad-order",
            p = brainpoolP160r1.p,
            a = brainpoolP160r1.a,
            b = brainpoolP160r1.b,
            n = secp160r1.n,
            gx = brainpoolP160r1.gx,
            gy = brainpoolP160r1.gy,
        )
        val badOrderTable = buildCurvesTable(mapOf(1 to wrongOrderCurve), xorMask = 0x00)
        try {
            BinaryKeyBundleParser.parseCurvesBinary(badOrderTable)
            fail("Esperava rejeição de curva com ordem n incompatível com o gerador G")
        } catch (e: KeyParseException) {
            assertEquals(KeyParseErrorKind.INVALID_BINARY_BUNDLE, e.kind)
        }

        // ZeroingByteAccumulator clears buffer on close including after resizing
        val acc = ZeroingByteAccumulator(initialCapacity = 16)
        acc.write(ByteArray(64) { 0x5A })
        assertEquals(64, acc.size)
        acc.close()
        assertEquals(0, acc.size)
    }

    @Test
    fun validateLocalRawKeyBundleWhenEnvSet() {
        val rawDirPath = System.getenv("CDK_RAW_KEY_BUNDLE_DIR")?.trim().orEmpty()
        val rawZipPath = System.getenv("CDK_RAW_KEY_BUNDLE_ZIP")?.trim().orEmpty()
        assumeTrue(
            "CDK_RAW_KEY_BUNDLE_DIR/ZIP unset; skipping local raw key bundle test",
            rawDirPath.isNotEmpty() || rawZipPath.isNotEmpty(),
        )

        val candidates = mutableListOf<Pair<String, UserKeySet>>()
        try {
            if (rawDirPath.isNotEmpty()) {
                val dir = File(rawDirPath)
                assumeTrue("CDK_RAW_KEY_BUNDLE_DIR missing", dir.isDirectory)
                candidates += "dir" to BinaryKeyBundleParser.parseDirectory(dir)
            }
            if (rawZipPath.isNotEmpty()) {
                val zipFile = File(rawZipPath)
                assumeTrue("CDK_RAW_KEY_BUNDLE_ZIP missing", zipFile.isFile)
                zipFile.inputStream().use { input ->
                    candidates += "zip" to BinaryKeyBundleParser.parseZip(input)
                }
            }

            val elf = temp.newFile("synthetic_local_bundle.elf")
            val elfBytes = ByteArray(512) { ((it * 13 + 5) and 0xFF).toByte() }.also {
                it[0] = 0x7F; it[1] = 'E'.code.toByte(); it[2] = 'L'.code.toByte(); it[3] = 'F'.code.toByte()
            }
            elf.writeBytes(elfBytes)

            for ((origin, ks) in candidates) {
                assertEquals("Expected 64 curves ($origin)", 64, ks.curves.size)
                assertTrue("Expected >= 29 entries ($origin)", ks.scetoolKeys.size >= 29)
                val caps = ks.capabilities()
                assertTrue("Missing DECRYPT_SELF ($origin)", KeyCapability.DECRYPT_SELF in caps)
                assertTrue("Missing SIGN_SELF ($origin)", KeyCapability.SIGN_SELF in caps)

                var signableCount = 0
                for (entry in ks.scetoolKeys) {
                    if (entry.priv != null && entry.ctype != null) {
                        val curve = ks.curves[entry.ctype]
                        assertNotNull("Missing curve for signable entry ($origin)", curve)
                        val derived = GenericEcdsa160.derivePublicKey(curve!!, entry.priv!!)
                        if (entry.pub != null) {
                            assertTrue("Derived pub mismatch ($origin)", derived.contentEquals(entry.pub))
                        }
                        signableCount++
                    }
                }
                assertTrue("Expected >= 5 signable entries ($origin)", signableCount >= 5)

                val (serializedKeys, serializedCurves) = ScetoolKeyParser.serialize(ks)
                val reparsed = ScetoolKeyParser.parse(serializedKeys, serializedCurves)
                try {
                    assertEquals(ks.curves.size, reparsed.curves.size)
                    assertEquals(ks.scetoolKeys.size, reparsed.scetoolKeys.size)
                    val outSelf = File(temp.root, "bundle_${origin}.self")
                    val outElf = File(temp.root, "bundle_${origin}.elf")
                    val signer = SelfSignerEngine()
                    signer.signElfToSelf(elf, outSelf, reparsed)
                    signer.decryptSelfToElf(outSelf, outElf, reparsed)
                    assertArrayEquals(elfBytes, outElf.readBytes())
                } finally {
                    reparsed.clear()
                }
                println("RAW BUNDLE PASS ($origin): entries=${ks.scetoolKeys.size}, signable=$signableCount, curves=${ks.curves.size}")
            }
        } finally {
            candidates.forEach { it.second.clear() }
        }
    }

    private fun hex(s: String): ByteArray = ScetoolKeyParser.decodeHexStrict(s)
}
