package dev.celldroid.kit.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PackageMediaMathTest {
    @Test
    fun sampleSizeHalvesPowerOfTwoWhileRespectingMinimumBounds() {
        assertEquals(1, PackageMediaMath.computeSampleSize(320, 176, 320, 176))
        assertEquals(1, PackageMediaMath.computeSampleSize(1920, 1080, 1920, 1080))
        assertEquals(2, PackageMediaMath.computeSampleSize(3840, 2160, 1920, 1080))
        assertEquals(4, PackageMediaMath.computeSampleSize(3840, 2160, 960, 540))
        assertEquals(8, PackageMediaMath.computeSampleSize(4000, 3000, 320, 176))
    }

    @Test
    fun computeDrawRectsCoversCropContainAndStretchAcrossRatios() {
        // Stretch sempre usa retângulos completos
        val (s1, d1) = PackageMediaMath.computeDrawRects(800, 1200, 1920, 1080, MediaScaleMode.STRETCH)
        assertEquals(IntRect(0, 0, 800, 1200), s1)
        assertEquals(IntRect(0, 0, 1920, 1080), d1)

        // Crop center de entrada retrato (1000x2000) em ICON0 320x176 recorta faixa central horizontal
        val (s2, d2) = PackageMediaMath.computeDrawRects(1000, 2000, 320, 176, MediaScaleMode.CROP_CENTER)
        assertEquals(IntRect(0, 0, 320, 176), d2)
        assertEquals(1000, s2.width)
        assertEquals(550, s2.height)
        assertEquals((2000 - 550) / 2, s2.top)

        // Crop center de entrada ultrawide (2560x1080) em PIC1 1920x1080 recorta laterais
        val (s3, d3) = PackageMediaMath.computeDrawRects(2560, 1080, 1920, 1080, MediaScaleMode.CROP_CENTER)
        assertEquals(IntRect(0, 0, 1920, 1080), d3)
        assertEquals(1920, s3.width)
        assertEquals(1080, s3.height)
        assertEquals(320, s3.left)

        // Fit contain de quadrado (1000x1000) em PIC0 1000x560 cria faixas laterais iguais
        val (s4, d4) = PackageMediaMath.computeDrawRects(1000, 1000, 1000, 560, MediaScaleMode.FIT_CONTAIN)
        assertEquals(IntRect(0, 0, 1000, 1000), s4)
        assertEquals(560, d4.width)
        assertEquals(560, d4.height)
        assertTrue(d4.left > 0 && d4.right < 1000)
    }
}
