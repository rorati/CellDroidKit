package dev.celldroid.core

import dev.celldroid.core.crypto.PkgCryptoConstants
import dev.celldroid.core.project.FolderProfile
import dev.celldroid.core.self.BinaryInspection
import dev.celldroid.core.self.BinaryKind
import dev.celldroid.core.self.FselfBuilder
import dev.celldroid.core.self.SelfBuildOptions
import dev.celldroid.core.self.SelfInspector
import dev.celldroid.core.service.AuditSeverity
import dev.celldroid.core.service.PackOptions
import dev.celldroid.core.service.PkgCompatibilityAuditor
import dev.celldroid.core.service.PkgInspector
import dev.celldroid.core.service.PkgPacker
import dev.celldroid.core.sfo.SfoTemplateFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

class PkgCompatibilityAuditorTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private fun sampleElf64(): ByteArray {
        val ehdr = 64
        val phdr = 56
        val payload = ByteArray(128) { (it + 7).toByte() }
        val out = ByteArray(ehdr + phdr + payload.size)
        val bb = ByteBuffer.wrap(out).order(ByteOrder.BIG_ENDIAN)
        bb.putInt(0x00, FselfBuilder.ELF_MAGIC)
        out[4] = 2
        out[5] = 2
        out[6] = 1
        bb.putShort(0x10, 2)
        bb.putShort(0x12, FselfBuilder.EM_PPC64.toShort())
        bb.putInt(0x14, 1)
        bb.putLong(0x18, 0x10000L)
        bb.putLong(0x20, ehdr.toLong())
        bb.putShort(0x34, ehdr.toShort())
        bb.putShort(0x36, phdr.toShort())
        bb.putShort(0x38, 1)
        bb.putInt(ehdr, 1)
        bb.putLong(ehdr + 0x08, (ehdr + phdr).toLong())
        bb.putLong(ehdr + 0x20, payload.size.toLong())
        bb.putLong(ehdr + 0x28, payload.size.toLong())
        System.arraycopy(payload, 0, out, ehdr + phdr, payload.size)
        return out
    }

    private fun packSample(finalized: Boolean, withIcon: Boolean = true): File {
        val dir = tmp.newFolder(if (finalized) "final_$withIcon" else "debug_$withIcon")
        File(dir, "PARAM.SFO").writeBytes(SfoTemplateFactory.homebrewAppBytes("Auditoria App", "AUDT00001"))
        File(dir, "USRDIR").mkdirs()
        val fself = FselfBuilder.build(
            sampleElf64(),
            SelfBuildOptions(npdrm = true, contentId = "UP0001-AUDT00001_00-0000000000000001"),
        )
        File(dir, "USRDIR/EBOOT.BIN").writeBytes(fself)
        if (withIcon) {
            File(dir, "ICON0.PNG").writeBytes(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
        }
        val outPkg = File(tmp.root, "${dir.name}.pkg")
        PkgPacker().pack(
            dir,
            outPkg,
            PackOptions(
                contentId = "UP0001-AUDT00001_00-0000000000000001",
                finalized = finalized,
                profile = FolderProfile.STANDARD,
            ),
        )
        return outPkg
    }

    @Test
    fun reportsOkForCleanFinalizedFselfPackageWithIcon() {
        val pkg = packSample(finalized = true, withIcon = true)
        val inspection = PkgInspector().inspect(pkg)
        val fself = FselfBuilder.build(sampleElf64(), SelfBuildOptions(npdrm = false))
        val eboot = SelfInspector.inspect(fself, fself.size.toLong())

        val audit = PkgCompatibilityAuditor.audit(inspection, eboot)
        assertEquals(AuditSeverity.OK, audit.overallSeverity)
        assertFalse(audit.exceedsFat32SingleFile)
        assertEquals(SfoTemplateFactory.DEFAULT_SYSTEM_VERSION, audit.minSystemVersion)
        assertTrue(audit.checks.any { it.title == "Modo Finalizado" && it.severity == AuditSeverity.OK })
        assertTrue(audit.checks.any { it.title == "Executável FSELF pronto" && it.severity == AuditSeverity.OK })
    }

    @Test
    fun detectsRawElf64WarningBadDigestErrorAndOversizedFat32() {
        val pkg = packSample(finalized = false, withIcon = false)
        val inspection = PkgInspector().inspect(pkg)

        val rawElfIns = SelfInspector.inspect(sampleElf64(), sampleElf64().size.toLong())
        val rawAudit = PkgCompatibilityAuditor.audit(inspection, rawElfIns)
        assertEquals(AuditSeverity.WARNING, rawAudit.overallSeverity)
        assertTrue(rawAudit.checks.any { it.title == "EBOOT.BIN não convertido" && it.severity == AuditSeverity.WARNING })
        assertTrue(rawAudit.checks.any { it.title == "Sem ICON0.PNG" && it.severity == AuditSeverity.WARNING })

        val badFself = BinaryInspection(
            kind = BinaryKind.FSELF,
            totalSize = 1024L,
            isTruncatedPrefix = false,
            elfDigestVerified = false,
        )
        val badAudit = PkgCompatibilityAuditor.audit(
            inspection.copy(sourceSize = PkgCryptoConstants.FAT32_SAFE_SPLIT_SIZE + 1024L),
            badFself,
        )
        assertEquals(AuditSeverity.ERROR, badAudit.overallSeverity)
        assertTrue(badAudit.exceedsFat32SingleFile)
        assertTrue(badAudit.checks.any { it.title == "EBOOT.BIN com digest inválido" && it.severity == AuditSeverity.ERROR })
        assertTrue(badAudit.checks.any { it.title == "Maior que 4 GiB" && it.severity == AuditSeverity.WARNING })
    }
}
