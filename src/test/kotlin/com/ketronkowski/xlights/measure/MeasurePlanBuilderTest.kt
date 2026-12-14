package com.ketronkowski.xlights.measure

import com.ketronkowski.xlights.domain.WindowFrameShape
import com.ketronkowski.xlights.domain.WledBus
import com.ketronkowski.xlights.domain.XLightsController
import com.ketronkowski.xlights.domain.XLightsModel
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class MeasurePlanBuilderTest {

    private fun model(name: String, startPixel: Int, pixels: Int, frame: WindowFrameShape? = null, isNull: Boolean = false) =
        XLightsModel(name, "Octa6", startPixel * 3 + 1, pixels * 3, isNull, frame = frame)

    private val octa6 = XLightsController(
        name = "Octa6", ipAddress = "octa6.show.nh.tronkowski.net", protocol = "DDP", totalChannels = 5091,
        models = listOf(
            model("Eave", 0, 296),                                                     // port 1: no frame -> left out
            model("Null-1", 296, 3, isNull = true),
            model("Window - UFR", 299, 92, WindowFrameShape(17, 29, 17)),              // port 2, no orientation -> br/ccw
            model("Null-2", 391, 9, isNull = true),
            model("Front Door", 400, 61, WindowFrameShape(19, 21, 0, corner = "bl", dir = "cw")),
            model("Snowflake", 461, 48),
        ),
    )
    private val busses = listOf(WledBus(0, 296), WledBus(296, 700))

    @Suppress("UNCHECKED_CAST")
    private fun build(): Map<String, Any?> = MeasurePlanBuilder.build(listOf(octa6), "2026/Christmas", { busses }, { 3 })

    @Suppress("UNCHECKED_CAST")
    @Test
    fun `builds window ports from xLights with port-relative positions`() {
        val plan = build()
        val ctrls = plan["controllers"] as List<Map<String, Any?>>
        assertEquals(1, ctrls.size)
        assertEquals("octa6.show.nh.tronkowski.net", ctrls[0]["ip"])
        val ports = ctrls[0]["ports"] as List<Map<String, Any?>>
        assertEquals(listOf(2), ports.map { it["port"] })
        val items = ports[0]["items"] as List<Map<String, Any?>>
        assertEquals(listOf("Window - UFR", "Front Door", "Snowflake"), items.map { it["name"] })

        val w = items[0]
        assertEquals(3, w["first"])
        assertEquals("br", w["corner"]); assertEquals("ccw", w["dir"])
        assertEquals(listOf("right", "top", "left", "bottom"), w["sideNames"])
        assertEquals(listOf(29, 17, 29, 17), w["sides"])

        val door = items[1]
        assertEquals(104, door["first"])
        // bottom-left clockwise: left, top, right (no bottom)
        assertEquals(listOf("left", "top", "right"), door["sideNames"])
        assertEquals(listOf(21, 19, 21), door["sides"])

        val flake = items[2]
        assertEquals("line", flake["kind"]); assertEquals(listOf(48), flake["sides"]); assertEquals(165, flake["first"])
        assertTrue((plan["note"] as String).contains("2026/Christmas"))
    }

    @Suppress("UNCHECKED_CAST")
    @Test
    fun `unreachable controllers are skipped and named in the note`() {
        val plan = MeasurePlanBuilder.build(listOf(octa6), null, { null }, { 3 })
        assertTrue((plan["controllers"] as List<Any>).isEmpty())
        assertTrue((plan["note"] as String).contains("Octa6"))
    }

    @Test
    fun `side order matches the page`() {
        assertEquals(listOf("right", "top", "left", "bottom"), MeasurePlanBuilder.sideOrder("br", "ccw"))
        assertEquals(listOf("bottom", "left", "top", "right"), MeasurePlanBuilder.sideOrder("br", "cw"))
        assertEquals(listOf("top", "right", "bottom", "left"), MeasurePlanBuilder.sideOrder("tl", "cw"))
    }
}
