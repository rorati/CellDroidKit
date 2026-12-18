package dev.celldroid.kit

import dev.celldroid.kit.model.ContentIdValidator
import dev.celldroid.kit.model.PkgPackProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ContentIdValidatorTest {
    @Test
    fun acceptsStandardAndCustomContentIds() {
        assertTrue(ContentIdValidator.validateContentId("UP0001-HOME00001_00-0000000000000000").isValid)
        assertTrue(ContentIdValidator.validateContentId("UP2054-NPUB30373_00-AVENTURAGAME0001").isValid)
        assertTrue(ContentIdValidator.validateContentId(ContentIdValidator.CUSTOM_PATH_DEFAULT_CONTENT_ID).isValid)
    }

    @Test
    fun rejectsMalformedContentIds() {
        assertFalse(ContentIdValidator.validateContentId("").isValid)
        assertFalse(ContentIdValidator.validateContentId("CURTO-DEMAIS").isValid)
        assertFalse(ContentIdValidator.validateContentId("UP0001-HOME00001-00-0000000000000000").isValid)
        assertFalse(ContentIdValidator.validateContentId("UP0001-HOME00001_00-000000000000000!").isValid)
    }

    @Test
    fun validatesTitleIdAndSuggestsIdsByProfile() {
        assertTrue(ContentIdValidator.validateTitleId("NPUB30373").isValid)
        assertTrue(ContentIdValidator.validateTitleId("HOME00001").isValid)
        assertTrue(ContentIdValidator.validateTitleId("TEST0PAD1").isValid)
        assertTrue(ContentIdValidator.validateTitleId("LOADWMMOD").isValid)
        assertFalse(ContentIdValidator.validateTitleId("INVALID").isValid)
        assertFalse(ContentIdValidator.validateTitleId("TOO_LONG_10").isValid)
        assertFalse(ContentIdValidator.validateTitleId("TEST0PAD!").isValid)

        val std = ContentIdValidator.suggestContentId("npub30373", PkgPackProfile.STANDARD_APP)
        assertEquals(36, std.length)
        assertTrue(ContentIdValidator.validateContentId(std).isValid)

        val custom = ContentIdValidator.suggestContentId("ANY", PkgPackProfile.CUSTOM_HDD_PATH)
        assertEquals(ContentIdValidator.CUSTOM_PATH_DEFAULT_CONTENT_ID, custom)
    }

    @Test
    fun validatesAppVersionFormat() {
        assertTrue(ContentIdValidator.validateAppVersion("01.00").isValid)
        assertFalse(ContentIdValidator.validateAppVersion("1.0").isValid)
    }
}
