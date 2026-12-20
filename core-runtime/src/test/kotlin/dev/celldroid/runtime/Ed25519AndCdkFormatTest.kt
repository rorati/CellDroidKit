package dev.celldroid.runtime

import dev.celldroid.api.CdkFileDigest
import dev.celldroid.api.ModuleManifest
import kotlinx.serialization.json.Json
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FileOutputStream
import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.spec.EdECPrivateKeySpec
import java.security.spec.NamedParameterSpec
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class Ed25519AndCdkFormatTest {

    @get:Rule
    val tmp = TemporaryFolder()

    // ------------------------------------------------------------------
    // Ed25519 — RFC 8032 §7.1
    // ------------------------------------------------------------------

    private data class Vector(val secret: String, val public: String, val message: String, val signature: String)

    private val rfcVectors = listOf(
        Vector(
            "9d61b19deffd5a60ba844af492ec2cc44449c5697b326919703bac031cae7f60",
            "d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a",
            "",
            "e5564300c360ac729086e2cc806e828a84877f1eb8e5d974d873e065224901555fb8821590a33bacc61e39701cf9b46bd25bf5f0595bbe24655141438e7a100b",
        ),
        Vector(
            "4ccd089b28ff96da9db6c346ec114e0f5b8a319f35aba624da8cf6ed4fb8a6fb",
            "3d4017c3e843895a92b70aa74d1b7ebc9c982ccf2ec4968cc0cd55f12af4660c",
            "72",
            "92a009a9f0d4cab8720e820b5f642540a2b27b5416503f8fb3762223ebdb69da085ac1e43e15996e458f3613d0f11d8c387b2eaeb4302aeeb00d291612bb0c00",
        ),
        Vector(
            "c5aa8df43f9f837bedb7442f31dcb7b166d38535076f094b85ce3a2e0b4458f7",
            "fc51cd8e6218a1a38da47ed00230f0580816ed13ba3303ac5deb911548908025",
            "af82",
            "6291d657deec24024827e69c3abe01a30ce548a284743a445e3680d7db5ac3ac18ff9b538d16f290ae67f760984dc6594a7c15e9716ed28dc027beceea1ec40a",
        ),
        Vector(
            "833fe62409237b9d62ec77587520911e9a759cec1d19755b7da901b96dca3d42",
            "ec172b93ad5e563bf4932c70e1245034c35467ef2efd4d64ebf819683467e2bf",
            "ddaf35a193617abacc417349ae20413112e6fa4e89a97ea20a9eeee64b55d39a2192992a274fc1a836ba3c23a3feebbd454d4423643ce80e2a9ac94fa54ca49f",
            "dc2a4459e7369633a52b1bf277839a00201009a3efbf3ecb69bea2186c26b58909351fc9ac90b3ecfdfbc7c66431e0303dca179c138ac17ad9bef1177331a704",
        ),
    )

    @Test
    fun rfc8032VectorsVerify() {
        for (v in rfcVectors) {
            assertTrue("vetor ${v.public}", Ed25519JvmVerifier.verify(hex(v.public), hex(v.message), hex(v.signature)))
        }
    }

    @Test
    fun rfc8032VectorsMatchJdkSigner() {
        for (v in rfcVectors) {
            assertArrayEquals(hex(v.signature), jdkSign(jdkPrivateKey(hex(v.secret)), hex(v.message)))
        }
    }

    @Test
    fun rfc8032VectorsRejectSingleBitFlips() {
        val v = rfcVectors[2]
        val pk = hex(v.public)
        val msg = hex(v.message)
        val sig = hex(v.signature)
        for (bit in 0 until sig.size * 8) {
            assertFalse("bit $bit da assinatura", Ed25519JvmVerifier.verify(pk, msg, flipBit(sig, bit)))
        }
        for (bit in 0 until msg.size * 8) {
            assertFalse("bit $bit da mensagem", Ed25519JvmVerifier.verify(pk, flipBit(msg, bit), sig))
        }
        for (bit in 0 until pk.size * 8) {
            assertFalse("bit $bit da chave", Ed25519JvmVerifier.verify(flipBit(pk, bit), msg, sig))
        }
    }

    @Test
    fun randomParityWithJdkEd25519() {
        val random = SecureRandom.getInstance("SHA1PRNG").apply { setSeed(0xC0FFEEL) }
        val generator = KeyPairGenerator.getInstance("Ed25519")
        generator.initialize(NamedParameterSpec.ED25519, random)
        repeat(24) { i ->
            val pair = generator.generateKeyPair()
            val pk = rawPublicKey(pair.public.encoded)
            val message = ByteArray(random.nextInt(300)).also(random::nextBytes)
            val sig = jdkSign(pair.private, message)

            val jdkVerifier = Signature.getInstance("Ed25519")
            jdkVerifier.initVerify(pair.public)
            jdkVerifier.update(message)
            assertTrue(jdkVerifier.verify(sig))
            assertTrue("iteração $i", Ed25519JvmVerifier.verify(pk, message, sig))

            val tampered = flipBit(sig, random.nextInt(512))
            val jdkTampered = Signature.getInstance("Ed25519").run {
                initVerify(pair.public)
                update(message)
                runCatching { verify(tampered) }.getOrDefault(false)
            }
            assertEquals("paridade adulterada $i", jdkTampered, Ed25519JvmVerifier.verify(pk, message, tampered))
            assertFalse(Ed25519JvmVerifier.verify(pk, message + byteArrayOf(1), sig))
        }
    }

    @Test
    fun rejectsMalformedInputs() {
        val v = rfcVectors[0]
        val pk = hex(v.public)
        val sig = hex(v.signature)
        assertFalse(Ed25519JvmVerifier.verify(pk.copyOf(31), ByteArray(0), sig))
        assertFalse(Ed25519JvmVerifier.verify(pk, ByteArray(0), sig.copyOf(63)))
        assertFalse(Ed25519JvmVerifier.verify(pk + byteArrayOf(0), ByteArray(0), sig))
    }

    @Test
    fun rejectsNonCanonicalScalar() {
        val v = rfcVectors[0]
        val sig = hex(v.signature)
        val l = BigInteger.ONE.shiftLeft(252).add(BigInteger("27742317777372353535851937790883648493"))
        val s = leToBig(sig.copyOfRange(32, 64))
        val malleable = sig.copyOfRange(0, 32) + bigToLe(s.add(l), 32)
        assertFalse(Ed25519JvmVerifier.verify(hex(v.public), ByteArray(0), malleable))
    }

    @Test
    fun rejectsNonCanonicalAndSmallOrderPoints() {
        val v = rfcVectors[0]
        val msg = ByteArray(0)
        val sig = hex(v.signature)
        // y = p (não canônico, equivale a y = 0).
        val p = BigInteger.ONE.shiftLeft(255).subtract(BigInteger.valueOf(19))
        assertFalse(Ed25519JvmVerifier.verify(bigToLe(p, 32), msg, sig))
        // y = p + 1 (não canônico de y = 1, identidade).
        assertFalse(Ed25519JvmVerifier.verify(bigToLe(p.add(BigInteger.ONE), 32), msg, sig))
        // Identidade (y = 1): ordem pequena.
        val identity = ByteArray(32).also { it[0] = 1 }
        assertFalse(Ed25519JvmVerifier.verify(identity, msg, sig))
        // x = 0 com bit de sinal 1 (y = 1).
        val negZero = identity.copyOf().also { it[31] = 0x80.toByte() }
        assertFalse(Ed25519JvmVerifier.verify(negZero, msg, sig))
        // Ponto de ordem 2 (y = -1 = p - 1).
        assertFalse(Ed25519JvmVerifier.verify(bigToLe(p.subtract(BigInteger.ONE), 32), msg, sig))

        // Assinatura forjada com A de pequena ordem e R = identidade, S = 0: [0]B == R + [k]A seria aceita sem a checagem.
        val forged = identity + ByteArray(32)
        assertFalse(Ed25519JvmVerifier.verify(identity, "qualquer".toByteArray(), forged))
        // R de pequena ordem com chave legítima.
        val smallR = identity + sig.copyOfRange(32, 64)
        assertFalse(Ed25519JvmVerifier.verify(hex(v.public), msg, smallR))
        // y que não está na curva (y = 2 não tem raiz quadrada para x²).
        val notOnCurve = ByteArray(32).also { it[0] = 2 }
        assertFalse(Ed25519JvmVerifier.verify(notOnCurve, msg, sig))
    }

    // ------------------------------------------------------------------
    // Formato CDK
    // ------------------------------------------------------------------

    private val signingSeed = hex(rfcVectors[0].secret)
    private val signingPublic = hex(rfcVectors[0].public)
    private val signingKey = jdkPrivateKey(signingSeed)
    private val trusted = listOf(CdkTrustedKey.fromPublicKey(signingPublic))

    private val otherSeed = hex(rfcVectors[1].secret)
    private val otherKey = jdkPrivateKey(otherSeed)
    private val otherPublic = hex(rfcVectors[1].public)

    private val dexBytes = ByteArray(2048) { (it * 31 + 7).toByte() }
    private val ptBr = """{"module.name":"Editor de teste"}""".toByteArray()
    private val enUs = """{"module.name":"Test editor"}""".toByteArray()

    private fun baseFiles(): LinkedHashMap<String, ByteArray> = linkedMapOf(
        CLASSES_DEX_ENTRY to dexBytes,
        I18N_PT_BR_ENTRY to ptBr,
        I18N_EN_US_ENTRY to enUs,
    )

    private fun manifestFor(
        files: Map<String, ByteArray>,
        id: String = "test-module",
        minApi: Int = 1,
        maxApi: Int = 1,
    ) = ModuleManifest(
        id = id,
        version = "1.0.0",
        versionCode = 1,
        minApiVersion = minApi,
        maxApiVersion = maxApi,
        entryClass = "dev.celldroid.modules.test.TestModule",
        displayNameKey = "module.name",
        descriptionKey = "module.description",
        files = files.mapValues { (_, data) -> CdkFileDigest(sha256Hex(data), data.size.toLong()) },
    )

    private fun manifestJson(manifest: ModuleManifest): ByteArray =
        Json.encodeToString(ModuleManifest.serializer(), manifest).toByteArray()

    private fun sigBlob(data: ByteArray, key: PrivateKey = signingKey, pub: ByteArray = signingPublic): ByteArray =
        encodeSignatureBlob(computeKeyId(pub), jdkSign(key, data))

    private fun writeZip(entries: List<Pair<String, ByteArray?>>, name: String = "mod.cdk", stored: Boolean = false): File {
        val file = tmp.newFile(name + System.nanoTime())
        ZipOutputStream(FileOutputStream(file)).use { zip ->
            for ((entryName, data) in entries) {
                val entry = ZipEntry(entryName)
                if (stored && data != null) {
                    entry.method = ZipEntry.STORED
                    entry.size = data.size.toLong()
                    entry.compressedSize = data.size.toLong()
                    entry.crc = CRC32().apply { update(data) }.value
                }
                zip.putNextEntry(entry)
                if (data != null) zip.write(data)
                zip.closeEntry()
            }
        }
        return file
    }

    private fun buildValidEntries(
        files: Map<String, ByteArray> = baseFiles(),
        manifest: ModuleManifest = manifestFor(files),
    ): MutableList<Pair<String, ByteArray?>> {
        val mJson = manifestJson(manifest)
        val list = mutableListOf<Pair<String, ByteArray?>>(MANIFEST_ENTRY to mJson, SIG_ENTRY to sigBlob(mJson))
        files.forEach { (k, v) -> list += k to v }
        return list
    }

    private fun assertRejected(file: File, expectedFragment: String, hostApi: Int = 1) {
        try {
            CdkArchiveVerifier.verifyCdkFile(file, trusted, hostApiVersion = hostApi)
            fail("Esperava CdkSecurityException contendo '$expectedFragment'")
        } catch (e: CdkSecurityException) {
            assertTrue("Mensagem inesperada: ${e.message}", e.message!!.contains(expectedFragment, ignoreCase = true))
        }
    }

    @Test
    fun keyIdAndSignatureBlobRoundTrip() {
        val keyId = computeKeyId(signingPublic)
        val h = MessageDigest.getInstance("SHA-256").digest(signingPublic)
        assertEquals(BigInteger(1, h.copyOf(4)).toInt(), keyId)
        val sig = ByteArray(64) { it.toByte() }
        val blob = encodeSignatureBlob(keyId, sig)
        assertEquals(SIG_BLOB_SIZE, blob.size)
        assertArrayEquals(MAGIC_CDKS, blob.copyOf(4))
        assertEquals(CdkSignatureBlob(keyId, sig), parseSignatureBlob(blob))
        assertThrowsSecurity { parseSignatureBlob(blob.copyOf(71)) }
        assertThrowsSecurity { parseSignatureBlob(blob.copyOf().also { it[0] = 0 }) }
    }

    @Test
    fun idRegexIsStrict() {
        assertTrue(ID_REGEX.matches("ab"))
        assertTrue(ID_REGEX.matches("sfo-editor-2"))
        assertFalse(ID_REGEX.matches("a"))
        assertFalse(ID_REGEX.matches("-ab"))
        assertFalse(ID_REGEX.matches("Ab"))
        assertFalse(ID_REGEX.matches("a_b"))
        assertFalse(ID_REGEX.matches("a".repeat(49)))
        assertTrue(ID_REGEX.matches("a".repeat(48)))
    }

    @Test
    fun validArchiveVerifies() {
        val file = writeZip(buildValidEntries())
        val verified = CdkArchiveVerifier.verifyCdkFile(file, trusted)
        assertEquals("test-module", verified.manifest.id)
        assertArrayEquals(dexBytes, verified.dexBytes)
        assertEquals(setOf(I18N_EN_US_ENTRY, I18N_PT_BR_ENTRY), verified.i18nFiles.keys)
        assertArrayEquals(ptBr, verified.i18nFiles[I18N_PT_BR_ENTRY])
        assertEquals(computeKeyId(signingPublic), verified.signatureBlob.keyId)

        // Também aceita entradas STORED e diretório declarado implicitamente.
        val entries = buildValidEntries()
        entries.add(2, "i18n/" to null)
        assertNotNull(CdkArchiveVerifier.verifyCdkFile(writeZip(entries, stored = true), trusted))
    }

    @Test
    fun manifestBitFlipIsRejected() {
        val files = baseFiles()
        val mJson = manifestJson(manifestFor(files))
        val sig = sigBlob(mJson)
        val tampered = flipBit(mJson, 8 * 10 + 1)
        val entries = mutableListOf<Pair<String, ByteArray?>>(MANIFEST_ENTRY to tampered, SIG_ENTRY to sig)
        files.forEach { (k, v) -> entries += k to v }
        assertRejected(writeZip(entries), "Assinatura do manifesto inválida")

        val badSig = sig.copyOf().also { it[40] = (it[40].toInt() xor 1).toByte() }
        val entries2 = mutableListOf<Pair<String, ByteArray?>>(MANIFEST_ENTRY to mJson, SIG_ENTRY to badSig)
        files.forEach { (k, v) -> entries2 += k to v }
        assertRejected(writeZip(entries2), "Assinatura do manifesto inválida")
    }

    @Test
    fun payloadBitFlipIsRejected() {
        val files = baseFiles()
        val manifest = manifestFor(files)
        val tamperedFiles = LinkedHashMap(files).apply { put(CLASSES_DEX_ENTRY, flipBit(dexBytes, 100)) }
        assertRejected(writeZip(buildValidEntries(tamperedFiles, manifest)), "SHA-256 divergente em classes.dex")

        val truncated = LinkedHashMap(files).apply { put(I18N_EN_US_ENTRY, enUs.copyOf(enUs.size - 1)) }
        assertRejected(writeZip(buildValidEntries(truncated, manifest)), "Tamanho divergente")
    }

    @Test
    fun untrustedKeyIsRejected() {
        val files = baseFiles()
        val mJson = manifestJson(manifestFor(files))
        val entries = mutableListOf<Pair<String, ByteArray?>>(
            MANIFEST_ENTRY to mJson,
            SIG_ENTRY to sigBlob(mJson, otherKey, otherPublic),
        )
        files.forEach { (k, v) -> entries += k to v }
        assertRejected(writeZip(entries), "chave não confiável")

        // keyId confiável, mas assinatura feita com outra chave.
        val forged = encodeSignatureBlob(computeKeyId(signingPublic), jdkSign(otherKey, mJson))
        val entries2 = mutableListOf<Pair<String, ByteArray?>>(MANIFEST_ENTRY to mJson, SIG_ENTRY to forged)
        files.forEach { (k, v) -> entries2 += k to v }
        assertRejected(writeZip(entries2), "Assinatura do manifesto inválida")
    }

    @Test
    fun extraUndeclaredFileIsRejected() {
        val entries = buildValidEntries()
        entries += "extra.bin" to byteArrayOf(1, 2, 3)
        assertRejected(writeZip(entries), "não declarado")

        val dirEntries = buildValidEntries()
        dirEntries += "assets/" to null
        assertRejected(writeZip(dirEntries), "Diretório inesperado")
    }

    @Test
    fun missingDeclaredFileIsRejected() {
        val entries = buildValidEntries().filterNot { it.first == I18N_EN_US_ENTRY }
        assertRejected(writeZip(entries), "ausente")
    }

    @Test
    fun missingRequiredDeclarationIsRejected() {
        val files = baseFiles().apply { remove(I18N_PT_BR_ENTRY) }
        assertRejected(writeZip(buildValidEntries(files)), "não declara i18n/pt-BR.json")
        val noDex = baseFiles().apply { remove(CLASSES_DEX_ENTRY) }
        assertRejected(writeZip(buildValidEntries(noDex)), "não declara classes.dex")
    }

    @Test
    fun duplicateEntryIsRejected() {
        // ZipOutputStream recusa nomes repetidos; usa-se um nome de mesmo tamanho e corrige-se os bytes depois.
        val entries = buildValidEntries()
        entries += "classes.dey" to dexBytes
        val file = writeZip(entries)
        val bytes = file.readBytes()
        val from = "classes.dey".toByteArray()
        val to = "classes.dex".toByteArray()
        var i = 0
        var replaced = 0
        while (i <= bytes.size - from.size) {
            if (bytes.copyOfRange(i, i + from.size).contentEquals(from)) {
                to.copyInto(bytes, i)
                replaced++
                i += from.size
            } else {
                i++
            }
        }
        assertEquals(2, replaced) // cabeçalho local + diretório central
        file.writeBytes(bytes)
        assertRejected(file, "Entrada duplicada")
    }

    @Test
    fun pathTraversalIsRejected() {
        for (evil in listOf("../evil.dex", "i18n/../../x", "/abs.dex", "a\\b.dex", "i18n//x.json", "./classes.dex", "C:x")) {
            val entries = buildValidEntries()
            entries += evil to byteArrayOf(0)
            assertRejected(writeZip(entries), "Caminho de entrada inválido")
        }
        // Caminho malicioso declarado (e assinado) no manifesto também é recusado.
        val files = baseFiles().apply { put("../escape.bin", byteArrayOf(9)) }
        val manifest = manifestFor(files)
        val mJson = manifestJson(manifest)
        val entries = mutableListOf<Pair<String, ByteArray?>>(MANIFEST_ENTRY to mJson, SIG_ENTRY to sigBlob(mJson))
        baseFiles().forEach { (k, v) -> entries += k to v }
        assertRejected(writeZip(entries), "Caminho de entrada inválido")
    }

    @Test
    fun incompatibleApiIsRejected() {
        val files = baseFiles()
        assertRejected(writeZip(buildValidEntries(files, manifestFor(files, minApi = 2, maxApi = 3))), "incompatível")
        CdkArchiveVerifier.verifyCdkFile(writeZip(buildValidEntries()), trusted, hostApiVersion = 2)
        assertRejected(writeZip(buildValidEntries(files, manifestFor(files, minApi = 3, maxApi = 2))), "Faixa de API")
    }

    @Test
    fun invalidIdIsRejected() {
        val files = baseFiles()
        assertRejected(writeZip(buildValidEntries(files, manifestFor(files, id = "Bad_Id"))), "Id de módulo inválido")
    }

    @Test
    fun missingManifestOrSignatureIsRejected() {
        assertRejected(writeZip(buildValidEntries().filterNot { it.first == SIG_ENTRY }), "sem manifest.sig")
        assertRejected(writeZip(buildValidEntries().filterNot { it.first == MANIFEST_ENTRY }), "sem manifest.json")
    }

    @Test
    fun oversizedOrGarbageArchiveIsRejected() {
        val file = writeZip(buildValidEntries())
        try {
            CdkArchiveVerifier.verifyCdkFile(file, trusted, maxArchiveBytes = 16)
            fail()
        } catch (e: CdkSecurityException) {
            assertTrue(e.message!!.contains("limite"))
        }
        val garbage = tmp.newFile("garbage.cdk").apply { writeBytes(ByteArray(64) { 0x41 }) }
        assertRejected(garbage, "sem manifest.json")
        // Dados prefixados (arquivo híbrido) não são aceitos.
        val hybrid = tmp.newFile("hybrid.cdk").apply { writeBytes(ByteArray(10) { 0x7F } + file.readBytes()) }
        assertRejected(hybrid, "sem manifest.json")
    }

    // ------------------------------------------------------------------
    // Catálogo
    // ------------------------------------------------------------------

    private fun catalogBytes(modules: List<CdkCatalogEntry> = listOf(catalogEntry("test-module"))): ByteArray =
        Json.encodeToString(CdkCatalogDocument.serializer(), CdkCatalogDocument(1, 1_700_000_000L, modules)).toByteArray()

    private fun catalogEntry(id: String, sha: String = "ab".repeat(32)) = CdkCatalogEntry(
        id = id,
        version = "1.0.0",
        versionCode = 1,
        minApiVersion = 1,
        maxApiVersion = 1,
        displayNameKey = "module.name",
        descriptionKey = "module.description",
        downloadUrl = "https://example.invalid/$id.cdk",
        sha256 = sha,
        sizeBytes = 4096,
    )

    @Test
    fun validCatalogVerifies() {
        val bytes = catalogBytes()
        val doc = CdkArchiveVerifier.verifyCatalog(bytes, sigBlob(bytes), trusted)
        assertEquals(1, doc.modules.size)
        assertEquals("test-module", doc.modules[0].id)
        assertEquals(1_700_000_000L, doc.generatedAtEpochSec)
    }

    @Test
    fun tamperedCatalogIsRejected() {
        val bytes = catalogBytes()
        val sig = sigBlob(bytes)
        assertThrowsSecurity { CdkArchiveVerifier.verifyCatalog(flipBit(bytes, 77), sig, trusted) }
        assertThrowsSecurity { CdkArchiveVerifier.verifyCatalog(bytes, flipBit(sig, 8 * 20), trusted) }
        assertThrowsSecurity { CdkArchiveVerifier.verifyCatalog(bytes, sigBlob(bytes, otherKey, otherPublic), trusted) }
        assertThrowsSecurity { CdkArchiveVerifier.verifyCatalog(bytes, sig.copyOf(70), trusted) }
        assertThrowsSecurity { CdkArchiveVerifier.verifyCatalog(ByteArray(MAX_CATALOG_BYTES + 1), sig, trusted) }
    }

    @Test
    fun signedButInvalidCatalogContentIsRejected() {
        val dup = catalogBytes(listOf(catalogEntry("a1"), catalogEntry("a1")))
        assertThrowsSecurity { CdkArchiveVerifier.verifyCatalog(dup, sigBlob(dup), trusted) }
        val badSha = catalogBytes(listOf(catalogEntry("a1", sha = "AB".repeat(32))))
        assertThrowsSecurity { CdkArchiveVerifier.verifyCatalog(badSha, sigBlob(badSha), trusted) }
        val badId = catalogBytes(listOf(catalogEntry("../x")))
        assertThrowsSecurity { CdkArchiveVerifier.verifyCatalog(badId, sigBlob(badId), trusted) }
        val notJson = "nada".toByteArray()
        assertThrowsSecurity { CdkArchiveVerifier.verifyCatalog(notJson, sigBlob(notJson), trusted) }
    }

    // ------------------------------------------------------------------
    // RuntimeSafeXmlParser
    // ------------------------------------------------------------------

    @Test
    fun safeXmlParsesPlainDocuments() {
        val doc = RuntimeSafeXmlParser.parse("""<?xml version="1.0" encoding="UTF-8"?><root a="1"><item>olá</item></root>""")
        assertEquals("root", doc.documentElement.tagName)
        assertEquals("olá", doc.getElementsByTagName("item").item(0).textContent)

        val utf8Bom = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + "<r>é</r>".toByteArray()
        assertEquals("é", RuntimeSafeXmlParser.parse(utf8Bom).documentElement.textContent)

        val utf16 = "<r>ç</r>".toByteArray(Charsets.UTF_16) // com BOM
        assertEquals("ç", RuntimeSafeXmlParser.parse(utf16).documentElement.textContent)

        val latin1 = """<?xml version="1.0" encoding="ISO-8859-1"?><r>ã</r>""".toByteArray(Charsets.ISO_8859_1)
        assertEquals("ã", RuntimeSafeXmlParser.parse(latin1).documentElement.textContent)
    }

    @Test
    fun safeXmlBlocksDoctypeAndEntities() {
        val xxe = """<?xml version="1.0"?><!DOCTYPE r [<!ENTITY x SYSTEM "file:///etc/passwd">]><r>&x;</r>"""
        assertUnsafe { RuntimeSafeXmlParser.parse(xxe) }
        assertUnsafe { RuntimeSafeXmlParser.parse(xxe.toByteArray()) }
        assertUnsafe { RuntimeSafeXmlParser.parse("<!doctype r><r/>") }
        val bomb = """<!DOCTYPE lolz [<!ENTITY lol "lol"><!ENTITY lol2 "&lol;&lol;">]><r>&lol2;</r>"""
        assertUnsafe { RuntimeSafeXmlParser.parse(bomb) }
        // Tentativa de ocultar o DOCTYPE em UTF-16.
        assertUnsafe { RuntimeSafeXmlParser.parse(xxe.toByteArray(Charsets.UTF_16LE)) }
    }

    @Test
    fun safeXmlRejectsOversizedMalformedAndExoticEncodings() {
        try {
            RuntimeSafeXmlParser.parse("<r>${"a".repeat(100)}</r>", maxBytes = 50)
            fail()
        } catch (e: RuntimeXmlParseException) {
            assertTrue(e.message!!.contains("limite"))
        }
        try {
            RuntimeSafeXmlParser.parse("<r><unclosed></r>")
            fail()
        } catch (ignored: RuntimeXmlParseException) {
        }
        try {
            RuntimeSafeXmlParser.parse("""<?xml version="1.0" encoding="EBCDIC-CP-US"?><r/>""".toByteArray())
            fail()
        } catch (ignored: RuntimeXmlParseException) {
        }
        try {
            RuntimeSafeXmlParser.parse(byteArrayOf(0, 0, 0, 0x3C, 0, 0, 0, 0x72))
            fail()
        } catch (ignored: RuntimeXmlParseException) {
        }
    }

    @Test
    fun runtimeSourcesHaveNoAndroidImports() {
        val userDir = File(System.getProperty("user.dir"))
        val root = listOf(File(userDir, "src/main/kotlin"), File(userDir, "core-runtime/src/main/kotlin"))
            .first { it.isDirectory }
        val forbidden = Regex("^\\s*import\\s+(android|androidx)\\.", RegexOption.MULTILINE)
        val offenders = root.walkTopDown().filter { it.isFile && it.extension == "kt" }
            .filter { forbidden.containsMatchIn(it.readText()) }.map { it.name }.toList()
        assertTrue("Imports de plataforma proibidos em: $offenders", offenders.isEmpty())
    }

    // ------------------------------------------------------------------
    // Utilitários
    // ------------------------------------------------------------------

    private fun assertThrowsSecurity(block: () -> Unit) {
        try {
            block()
            fail("Esperava CdkSecurityException")
        } catch (ignored: CdkSecurityException) {
        }
    }

    private fun assertUnsafe(block: () -> Unit) {
        try {
            block()
            fail("Esperava UnsafeXmlException")
        } catch (ignored: UnsafeXmlException) {
        }
    }

    private fun jdkPrivateKey(seed: ByteArray): PrivateKey =
        KeyFactory.getInstance("Ed25519").generatePrivate(EdECPrivateKeySpec(NamedParameterSpec.ED25519, seed))

    private fun jdkSign(key: PrivateKey, message: ByteArray): ByteArray =
        Signature.getInstance("Ed25519").run {
            initSign(key)
            update(message)
            sign()
        }

    /** Chave X.509 SubjectPublicKeyInfo Ed25519 = prefixo de 12 bytes + 32 bytes brutos. */
    private fun rawPublicKey(encoded: ByteArray): ByteArray = encoded.copyOfRange(encoded.size - 32, encoded.size)

    private fun sha256Hex(data: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }

    private fun flipBit(data: ByteArray, bit: Int): ByteArray =
        data.copyOf().also { it[bit / 8] = (it[bit / 8].toInt() xor (1 shl (bit % 8))).toByte() }

    private fun hex(s: String): ByteArray = ByteArray(s.length / 2) { s.substring(2 * it, 2 * it + 2).toInt(16).toByte() }

    private fun leToBig(le: ByteArray): BigInteger = BigInteger(1, le.reversedArray())

    private fun bigToLe(value: BigInteger, size: Int): ByteArray {
        val be = value.toByteArray()
        val out = ByteArray(size)
        for (i in be.indices) {
            val idx = be.size - 1 - i
            if (i < size) out[i] = be[idx]
        }
        return out
    }
}
