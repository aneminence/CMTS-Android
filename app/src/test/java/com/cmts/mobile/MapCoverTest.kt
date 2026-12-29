package com.cmts.mobile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MapCoverTest {
    @Test fun portraitAnchorStaysInExposedPartOfFullMap() {
        for (bottom in listOf(0, 1, 820, 1128, 2314)) {
            val cover = MapCover(bottom = bottom)
            assertEquals(540f, cover.centerX(1080), 0f)
            assertEquals((2316 - bottom) / 2f, cover.centerY(2316), 0f)
            assertTrue(cover.usable(1080, 2316))
        }
    }

    @Test fun rotatingLandscapeMirrorsOnlyTheHorizontalAnchor() {
        for (width in listOf(0, 501, 1582, 2314)) {
            val a = MapCover(left = width)
            val b = MapCover(right = width)
            assertEquals(2316f, a.centerX(2316) + b.centerX(2316), 0f)
            assertEquals((2316 - width) / 2f, b.centerX(2316), 0f)
            assertEquals(540f, a.centerY(1080), 0f)
        }
    }

    @Test fun noCameraOrTileRequestsForEmptyViewports() {
        assertFalse(MapCover().usable(0, 0))
        assertFalse(MapCover(bottom = 2316).usable(1080, 2316))
        assertFalse(MapCover(right = 2316).usable(2316, 1080))
        assertFalse(MapCover(left = 2316).usable(2316, 1080))
        assertFalse(MapCover(bottom = 1900).usable(2316, 1080))
    }
}
