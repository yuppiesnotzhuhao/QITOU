package app.qitou.bridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PhonePreviewGeometryTest {
    @Test
    fun issue11PortraitFeedUsesThePreviewWidthAndKeepsItsAspect() {
        assertTrue(isPortraitPreviewSource(592, 720))
        assertEquals(418, projectionPreviewHeight(328, 800, 19, 200, 592, 720))
    }

    @Test
    fun tallFeedDoesNotPushTheControlsBeyondTheWholeWindow() {
        assertEquals(420, projectionPreviewHeight(350, 560, 12, 200, 480, 1280))
    }

    @Test
    fun landscapeSquareAndUnknownFeedsKeepTheCompactPreview() {
        for ((w, h) in listOf(1280 to 720, 720 to 720, 0 to 0)) {
            assertFalse(isPortraitPreviewSource(w, h))
            assertEquals(200, projectionPreviewHeight(350, 800, 12, 200, w, h))
        }
    }

    @Test
    fun touchMatchesPortraitFullscreenAndIgnoresItsLetterboxing() {
        val rect = phonePreviewViewport(1080, 2461, 592f / 720f)
        assertEquals(ViewportRect(0, 573, 1080, 1314), rect)
        assertNull(mapPhonePreviewPoint(12f, 573f, 1080, 2461, 592, 720))
        assertEquals(0 to 0, mapPhonePreviewPoint(0f, 574f, 1080, 2461, 592, 720))
        assertEquals(296 to 360, mapPhonePreviewPoint(540f, 1231f, 1080, 2461, 592, 720))
        assertEquals(591 to 719, mapPhonePreviewPoint(1079f, 1887f, 1080, 2461, 592, 720))
        assertNull(mapPhonePreviewPoint(540f, 1888f, 1080, 2461, 592, 720))
    }

    @Test
    fun landscapeTouchStillMatchesTheOriginalSource() {
        assertNull(mapPhonePreviewPoint(159f, 450f, 1920, 900, 1280, 720))
        assertEquals(640 to 360, mapPhonePreviewPoint(960f, 450f, 1920, 900, 1280, 720))
        assertNull(mapPhonePreviewPoint(1760f, 450f, 1920, 900, 1280, 720))
    }
}
