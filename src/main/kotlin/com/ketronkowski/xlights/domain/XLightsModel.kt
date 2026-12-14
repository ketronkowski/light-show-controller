package com.ketronkowski.xlights.domain

data class XLightsModel(
    val name: String,
    val controllerName: String,
    val startChannel: Int,    // 1-based, absolute within the controller's channel range
    val channelCount: Int,
    val isNull: Boolean,      // true = gap/placeholder model, should map to disabled WLED segment
    val bytesPerNode: Int = 3, // 3 = RGB, 4 = RGBW (from the model's StringType)
    val frame: WindowFrameShape? = null, // set for xLights "Window Frame" models
)

/**
 * A Window Frame model's shape as xLights has it: node counts per side, and where the
 * string starts and which way it runs, seen from the front. [corner] is br/bl/tl/tr and
 * [dir] ccw/cw (the boundary finder's terms); null when the file doesn't say.
 */
data class WindowFrameShape(
    val top: Int,
    val side: Int,
    val bottom: Int,
    val corner: String? = null,
    val dir: String? = null,
)
