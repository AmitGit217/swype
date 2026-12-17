package com.draven.phonecontroller

/** Sizes of the call screen's three round buttons (dp). Icons are 24dp, centred, like the rest of the app. */
object CallIcons {
    const val ICON_DP = 24
    const val SIDE_DP = 56
    const val END_DP = 68
    const val GAP_DP = 16
    /** The call orb's glow box (dp); the warm core sits in the middle and fades out to the edges. */
    const val ORB_DP = 190

    /** Padding that centres a 24dp icon in a round button of [size] dp. */
    fun padding(size: Int) = (size - ICON_DP) / 2
}
