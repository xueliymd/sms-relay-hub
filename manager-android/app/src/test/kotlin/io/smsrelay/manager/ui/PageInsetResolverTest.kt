package io.smsrelay.manager.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class PageInsetResolverTest {
    @Test
    fun statusBarInsetAlwaysAddedOnTopOfBasePadding() {
        // OnePlus 13 measured values: status bar 160px, density 4 -> base top 40px (10dp).
        val out = PageInsetResolver.topBar(
            InsetEdges(left = 64, top = 40, right = 64, bottom = 24),
            InsetEdges(left = 0, top = 160, right = 0, bottom = 0),
        )
        assertEquals(200, out.top)
        assertEquals(64, out.left)
        assertEquals(64, out.right)
        assertEquals(24, out.bottom)
    }

    @Test
    fun negativeInsetsNeverShrinkPaddingAndImeWinsOverNavBar() {
        val out = PageInsetResolver.topBar(
            InsetEdges(16, 12, 16, 8),
            InsetEdges(-5, -3, 0, 0),
        )
        assertEquals(12, out.top)
        assertEquals(16, out.left)

        val ime = PageInsetResolver.bottomBar(
            InsetEdges(0, 0, 0, 0),
            InsetEdges(0, 0, 0, 60),
            imeBottom = 800,
        )
        assertEquals(800, ime.bottom)
        val gesture = PageInsetResolver.bottomBar(
            InsetEdges(0, 0, 0, 0),
            InsetEdges(0, 0, 0, 60),
            imeBottom = 0,
        )
        assertEquals(60, gesture.bottom)
    }

    @Test
    fun contentBelowTopBarUsesSafeBottomAndCutoutSides() {
        val bars = InsetEdges(left = 24, top = 160, right = 12, bottom = 60)
        val withBar = PageInsetResolver.contentWithBottomBar(InsetEdges(8, 2, 8, 4), bars)
        assertEquals(32, withBar.left)
        assertEquals(2, withBar.top)
        assertEquals(20, withBar.right)
        assertEquals(4, withBar.bottom)

        val noBar = PageInsetResolver.contentWithoutBottomBar(InsetEdges(8, 2, 8, 4), bars, imeBottom = 700)
        assertEquals(704, noBar.bottom)
    }
}
