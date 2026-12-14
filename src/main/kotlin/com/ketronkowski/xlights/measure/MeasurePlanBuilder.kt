package com.ketronkowski.xlights.measure

import com.ketronkowski.xlights.domain.WledBus
import com.ketronkowski.xlights.domain.XLightsController
import com.ketronkowski.xlights.domain.XLightsModel

/**
 * Builds the boundary finder's starting plan from the uploaded xLights layout, so a fresh
 * measuring pass starts from what xLights has now instead of the bundled 2026 guesses.
 *
 * Every WLED port that carries at least one Window Frame model becomes a port in the plan;
 * each non-null model on it becomes an item at its port-relative pixel, in wiring order.
 * Window Frames get their side counts and start corner/direction from xLights (bottom right,
 * counter-clockwise when the file doesn't say); other models become one-sided "line" items.
 * Nulls are left as gaps: the page shows a gap as the earlier model's post-null (lead 0),
 * except before a port's first model, where it is that model's pre-null.
 */
object MeasurePlanBuilder {

    const val DEFAULT_CORNER = "br"
    const val DEFAULT_DIR = "ccw"

    private val CYCLE = mapOf(
        "ccw" to listOf("right", "top", "left", "bottom"),
        "cw" to listOf("right", "bottom", "left", "top"),
    )
    private val FIRST_SIDE = mapOf(
        "ccw" to mapOf("br" to "right", "tr" to "top", "tl" to "left", "bl" to "bottom"),
        "cw" to mapOf("br" to "bottom", "bl" to "left", "tl" to "top", "tr" to "right"),
    )
    private val NULL_NAME = Regex("^null", RegexOption.IGNORE_CASE)

    /** Same order as the page's sideOrder(): the sides in wiring order from [corner] going [dir]. */
    fun sideOrder(corner: String, dir: String): List<String> {
        val cyc = CYCLE.getValue(dir)
        val i = cyc.indexOf(FIRST_SIDE.getValue(dir).getValue(corner))
        return cyc.drop(i) + cyc.take(i)
    }

    /**
     * [bussesOf] returns a controller's WLED outputs (null if it can't be reached);
     * [channelsPerPixel] its bytes per pixel. Returns the plan as a JSON-ready map.
     */
    fun build(
        controllers: List<XLightsController>,
        uploadedLabel: String?,
        bussesOf: (XLightsController) -> List<WledBus>?,
        channelsPerPixel: (XLightsController) -> Int,
    ): Map<String, Any?> {
        val out = mutableListOf<Map<String, Any?>>()
        val skipped = mutableListOf<String>()
        for (c in controllers) {
            if (c.isFpp || c.ipAddress.isNullOrBlank()) continue
            if (c.models.none { it.frame != null && !it.isNull }) continue
            val busses = bussesOf(c)
            if (busses.isNullOrEmpty()) {
                skipped += c.name
                continue
            }
            val bpp = channelsPerPixel(c)
            val byPort = sortedMapOf<Int, MutableList<Pair<Int, XLightsModel>>>()
            for (m in c.models) {
                if (m.isNull || NULL_NAME.containsMatchIn(m.name) || m.channelCount <= 0) continue
                val pixel = (m.startChannel - 1) / bpp
                val idx = busses.indexOfFirst { pixel >= it.start && pixel < it.start + it.len }
                if (idx < 0) continue
                byPort.getOrPut(idx + 1) { mutableListOf() } += (pixel - busses[idx].start) to m
            }
            val ports = byPort.filterValues { list -> list.any { it.second.frame != null } }.map { (port, list) ->
                val items = list.sortedBy { it.first }.map { (first, m) -> item(m, first, bpp) }
                mapOf(
                    "port" to port,
                    "label" to items.joinToString(", ") { it["name"] as String },
                    "items" to items,
                )
            }
            if (ports.isNotEmpty()) out += mapOf("name" to c.name, "ip" to c.ipAddress, "ports" to ports)
        }
        val note = buildString {
            append("Starting guesses from the uploaded xLights layout")
            if (!uploadedLabel.isNullOrBlank()) append(" ($uploadedLabel)")
            append(". Frames use xLights' side counts and start corner/direction (bottom right, counter-clockwise where xLights doesn't say). ")
            append("Gaps between models start as the earlier model's post-null.")
            if (skipped.isNotEmpty()) append(" Skipped (controller not reachable): ${skipped.joinToString()}.")
        }
        return mapOf("version" to 1, "source" to "xlights", "note" to note, "controllers" to out)
    }

    private fun item(m: XLightsModel, first: Int, bpp: Int): Map<String, Any?> {
        val f = m.frame
        if (f == null) {
            return linkedMapOf(
                "name" to m.name, "kind" to "line",
                "sides" to listOf(m.channelCount / bpp), "sideNames" to listOf("string"),
                "first" to first, "saved" to false, "lead" to 0,
            )
        }
        val corner = f.corner ?: DEFAULT_CORNER
        val dir = f.dir ?: DEFAULT_DIR
        val counts = mapOf("right" to f.side, "left" to f.side, "top" to f.top, "bottom" to f.bottom)
        // A frame with no nodes on a side (a door: no bottom) just leaves that side out.
        val names = sideOrder(corner, dir).filter { counts.getValue(it) > 0 }
        return linkedMapOf(
            "name" to m.name, "kind" to "frame",
            "sides" to names.map { counts.getValue(it) }, "sideNames" to names,
            "first" to first, "saved" to false, "corner" to corner, "dir" to dir, "lead" to 0,
        )
    }
}
