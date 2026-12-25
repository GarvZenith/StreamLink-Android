package com.streamlink.android

import com.streamlink.android.host.CaptureDimensionHelper
import com.streamlink.android.input.CoordinateMapper
import com.streamlink.android.util.PairedDevicesStore
import com.streamlink.android.webrtc.IceCandidateQueue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamLinkUnitTest {

    @Test
    fun coordinateMapper_fitLetterboxMapping_isAccurate() {
        val mapper = CoordinateMapper()
        // Portrait phone (1080x2000) viewing 16:9 laptop (1920x1080)
        mapper.updateViewSize(1080f, 2000f)
        mapper.updateVideoSize(1920f, 1080f)
        mapper.scaleToFit = true

        val bounds = mapper.getVideoBounds()
        // Rendered width = 1080, height = 1080 / (16/9) = 607.5, centered vertically
        assertEquals(0f, bounds.offsetX, 0.5f)
        assertEquals(1080f, bounds.renderedWidth, 0.5f)
        assertEquals(607.5f, bounds.renderedHeight, 0.5f)
        assertEquals((2000f - 607.5f) / 2f, bounds.offsetY, 0.5f)

        // Touching exact center of phone screen hits (0.5, 0.5)
        val center = mapper.mapDirectTouch(540f, 1000f)
        assertEquals(0.5f, center.first, 0.01f)
        assertEquals(0.5f, center.second, 0.01f)

        // Touching top edge of rendered video hits y = 0.0, bottom edge hits y = 1.0
        val topVideo = mapper.mapDirectTouch(0f, bounds.offsetY)
        val bottomVideo = mapper.mapDirectTouch(1080f, bounds.offsetY + bounds.renderedHeight)
        assertEquals(0f, topVideo.second, 0.01f)
        assertEquals(1f, bottomVideo.second, 0.01f)

        // Touching top gray bar clamps safely to 0.0 (does not jump negative)
        val topBar = mapper.mapDirectTouch(540f, 100f)
        assertEquals(0f, topBar.second, 0.001f)
    }

    @Test
    fun coordinateMapper_touchpadDelta_movesAndClampsCursor() {
        val mapper = CoordinateMapper()
        mapper.updateViewSize(1000f, 1000f)
        mapper.updateVideoSize(1000f, 1000f)

        val (x1, y1) = mapper.applyTouchpadDelta(100f, -100f, sensitivity = 1f)
        assertEquals(0.6f, x1, 0.01f)
        assertEquals(0.4f, y1, 0.01f)

        // Large delta clamps inside [0, 1]
        val (x2, y2) = mapper.applyTouchpadDelta(5000f, 5000f, sensitivity = 1f)
        assertEquals(1f, x2, 0.001f)
        assertEquals(1f, y2, 0.001f)
    }

    @Test
    fun coordinateMapper_zoomClamp_preventsVerticalDriftWhenHeightFitsViewport() {
        val mapper = CoordinateMapper()
        // Portrait phone (1080x2290) viewing 16:9 desktop surface (1080x608) at 2.0x zoom:
        // scaledW = 2160 (> 1080 -> maxPanX = 540), scaledH = 1216 (< 2290 -> maxPanY = 0!)
        mapper.applyZoomAroundFocus(
            newScale = 2.0f,
            focusX = 270f,
            focusY = 1145f,
            viewW = 1080f,
            viewH = 2290f,
            surfaceW = 1080f,
            surfaceH = 608f
        )
        assertEquals(2.0f, mapper.zoomScale, 0.01f)
        assertEquals(270f, mapper.panX, 0.5f)
        assertEquals(0f, mapper.panY, 0.01f)

        // Attempt extreme vertical/horizontal pan -> clamped strictly inside viewport overflow
        mapper.panX = 5000f
        mapper.panY = 5000f
        mapper.clampPan(1080f, 2290f, 1080f, 608f)
        assertEquals(540f, mapper.panX, 0.5f)
        assertEquals(0f, mapper.panY, 0.01f)

        // Pinching back down <= 1.02 resets pan cleanly to 0
        mapper.applyZoomAroundFocus(1.01f, 540f, 1145f, 1080f, 2290f, 1080f, 608f)
        assertEquals(1.0f, mapper.zoomScale, 0.001f)
        assertEquals(0f, mapper.panX, 0.001f)
        assertEquals(0f, mapper.panY, 0.001f)
    }

    @Test
    fun iceQueue_buffersEarlyCandidates_andDrainsFifoAfterRemoteSdp() {
        val queue = IceCandidateQueue<String>()
        val applied = mutableListOf<String>()

        assertFalse(queue.enqueueOrApply("c1") { applied.add(it) })
        assertFalse(queue.enqueueOrApply("c2") { applied.add(it) })
        assertEquals(2, queue.size())
        assertTrue(applied.isEmpty())

        queue.onRemoteDescriptionSet { applied.add(it) }
        assertEquals(listOf("c1", "c2"), applied)
        assertEquals(0, queue.size())

        // Subsequent candidate applies immediately
        assertTrue(queue.enqueueOrApply("c3") { applied.add(it) })
        assertEquals(listOf("c1", "c2", "c3"), applied)

        // Reset clears readiness
        queue.reset()
        assertFalse(queue.enqueueOrApply("c4") { applied.add(it) })
        assertEquals(1, queue.size())
    }

    @Test
    fun captureDimensionHelper_handlesPortraitAndLandscapeWithoutSquashing() {
        val portrait = CaptureDimensionHelper.computeMacroblockAlignedSize(1080, 2400, 720, 1560)
        assertTrue(portrait.first % 16 == 0)
        assertTrue(portrait.second % 16 == 0)
        assertTrue(portrait.first <= 720)

        // Landscape rotation MUST swap max caps so landscape stays crisp HD
        val landscape = CaptureDimensionHelper.computeMacroblockAlignedSize(2400, 1080, 720, 1560)
        assertTrue(landscape.first % 16 == 0)
        assertTrue(landscape.second % 16 == 0)
        assertTrue("Landscape width should exceed 1200, got ${landscape.first}", landscape.first >= 1200)
        assertTrue(landscape.second <= 720)
    }

    @Test
    fun qrParser_supportsJsonUriAndPlainCodes() {
        val fromJson = PairedDevicesStore.parseQrPayload(
            """{"app":"streamlink","code":"482910","name":"Work Laptop","server":"http://192.168.1.50:3000"}"""
        )
        assertNotNull(fromJson)
        assertEquals("482910", fromJson?.code)
        assertEquals("Work Laptop", fromJson?.name)
        assertEquals("http://192.168.1.50:3000", fromJson?.serverUrl)

        val fromUri = PairedDevicesStore.parseQrPayload(
            "streamlink://pair?code=123456&name=Home%20PC&server=https://streamlink-server.onrender.com"
        )
        assertNotNull(fromUri)
        assertEquals("123456", fromUri?.code)
        assertEquals("Home PC", fromUri?.name)

        val fromPlain = PairedDevicesStore.parseQrPayload("654321")
        assertNotNull(fromPlain)
        assertEquals("654321", fromPlain?.code)

        assertNull(PairedDevicesStore.parseQrPayload("12345"))
        assertNull(PairedDevicesStore.parseQrPayload("not-a-qr"))
    }
}
