package io.smsrelay.manager.ui

internal data class InsetEdges(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
)

internal object PageInsetResolver {
    fun topBar(base: InsetEdges, systemBars: InsetEdges): InsetEdges = InsetEdges(
        left = base.left + systemBars.left.nonNegative(),
        top = base.top + systemBars.top.nonNegative(),
        right = base.right + systemBars.right.nonNegative(),
        bottom = base.bottom,
    )

    fun bottomBar(base: InsetEdges, systemBars: InsetEdges, imeBottom: Int): InsetEdges = InsetEdges(
        left = base.left + systemBars.left.nonNegative(),
        top = base.top,
        right = base.right + systemBars.right.nonNegative(),
        bottom = base.bottom + maxOf(systemBars.bottom, imeBottom).nonNegative(),
    )

    fun contentWithBottomBar(base: InsetEdges, systemBars: InsetEdges): InsetEdges = InsetEdges(
        left = base.left + systemBars.left.nonNegative(),
        top = base.top,
        right = base.right + systemBars.right.nonNegative(),
        bottom = base.bottom,
    )

    fun contentWithoutBottomBar(base: InsetEdges, systemBars: InsetEdges, imeBottom: Int): InsetEdges = InsetEdges(
        left = base.left + systemBars.left.nonNegative(),
        top = base.top,
        right = base.right + systemBars.right.nonNegative(),
        bottom = base.bottom + maxOf(systemBars.bottom, imeBottom).nonNegative(),
    )

    private fun Int.nonNegative(): Int = coerceAtLeast(0)
}
