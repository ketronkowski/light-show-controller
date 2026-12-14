package com.ketronkowski.xlights.measure

import com.fasterxml.jackson.databind.ObjectMapper
import com.ketronkowski.xlights.domain.WledBus
import com.ketronkowski.xlights.xlights.XLightsConfigParser
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

class XLightsLayoutWriterTest {

    @TempDir
    lateinit var dir: Path

    // Port 1 (pixels 0-9) has an eave; port 2 (pixels 10-109) has two windows with one null between.
    private val effects = """
        <xrgb>
          <models>
            <model name="Eave" Controller="Octa6" StartChannel="!Octa6:1" NumStrings="1" NodesPerString="10" StringType="RGB Nodes"/>
            <model name="Window - A" DisplayAs="Window Frame" Controller="Octa6" StartChannel="!Octa6:31" TopNodes="10" SideNodes="10" BottomNodes="10" StringType="RGB Nodes">
              <ControllerConnection Port="2"/>
            </model>
            <model name="Null - A" DisplayAs="Single Line" LayoutGroup="Nulls" Controller="Octa6" StartChannel="!Octa6:151" NumStrings="1" NodesPerString="5" StringType="RGB Nodes">
              <ControllerConnection Port="2"/>
            </model>
            <model name="Window - B" DisplayAs="Window Frame" Controller="Octa6" StartChannel="!Octa6:166" TopNodes="10" SideNodes="10" BottomNodes="10" StringType="RGB Nodes"/>
          </models>
        </xrgb>
    """.trimIndent()

    private fun setUp(): List<com.ketronkowski.xlights.domain.XLightsController> {
        dir.resolve("xlights_networks.xml").toFile().writeText(
            """<Networks><Controller Name="Octa6" IP="1.2.3.4"><network MaxChannels="330"/></Controller></Networks>""")
        dir.resolve("xlights_rgbeffects.xml").toFile().writeText(effects)
        return XLightsConfigParser().parse(dir)
    }

    private val busses = listOf(WledBus(0, 10), WledBus(10, 100))

    private fun plan(json: String) = ObjectMapper().readTree(json)

    @Test
    fun `writes measured sides, start, orientation and splits the gap into nulls`() {
        val controllers = setUp()
        // A: starts 2 pixels into the port (leading spares), 9 up each side, 11 top, 10 bottom.
        // B: starts at 50 with 3 pre-null pixels of its own; gap 41..50 = 6 post (A) + 3 pre (B).
        val p = plan("""
          {"controllers":[{"name":"Octa6","ip":"1.2.3.4","ports":[{"port":2,"items":[
            {"name":"Window - A","kind":"frame","sideNames":["right","top","left","bottom"],"sides":[9,11,9,10],"first":2,"lead":2,"corner":"br","dir":"ccw","saved":true},
            {"name":"Window - B","kind":"frame","sideNames":["bottom","left","top","right"],"sides":[10,10,10,10],"first":50,"lead":3,"corner":"br","dir":"cw","saved":true}
          ]}]}]}
        """)
        val r = XLightsLayoutWriter.apply(effects, controllers, p, { busses }, { 3 })
        val xml = r.xml

        assertTrue(xml.contains("""name="Window - A" DisplayAs="Window Frame" Controller="Octa6" StartChannel="!Octa6:37" TopNodes="11" SideNodes="9" BottomNodes="10""""), xml)
        assertTrue(xml.contains("""StartSide="B" Dir="R" Rotation="CCW""""), xml)
        // A ends at 2 + 39 = 41; post-null 41..47 (6), reusing "Null - A".
        assertTrue(xml.contains("""name="Null - A" DisplayAs="Single Line" LayoutGroup="Nulls" Controller="Octa6" StartChannel="!Octa6:154" NumStrings="1" NodesPerString="6""""), xml)
        // B's pre-null (47..50) is a new null cloned from "Null - A".
        assertTrue(xml.contains("""name="Null - Window - B pre""""), xml)
        assertTrue(xml.contains("""StartChannel="!Octa6:172" NumStrings="1" NodesPerString="3""""), xml)
        assertTrue(xml.contains("""name="Window - B" DisplayAs="Window Frame" Controller="Octa6" StartChannel="!Octa6:181""""), xml)
        assertTrue(xml.contains("""Rotation="CW""""), xml)
        // Leading spares before A: a new 2-pixel null at the port start.
        assertTrue(xml.contains("""name="Null - Window - A pre""""), xml)
        assertTrue(xml.contains("""StartChannel="!Octa6:31" NumStrings="1" NodesPerString="2""""), xml)
        // Untouched model is byte-identical.
        assertTrue(xml.contains("""<model name="Eave" Controller="Octa6" StartChannel="!Octa6:1" NumStrings="1" NodesPerString="10" StringType="RGB Nodes"/>"""))

        // The result parses back with the measured positions.
        dir.resolve("xlights_rgbeffects.xml").toFile().writeText(xml)
        val back = XLightsConfigParser().parse(dir).single().models.associateBy { it.name }
        assertEquals(39 * 3, back.getValue("Window - A").channelCount)
        assertEquals(3, back.getValue("Null - Window - B pre").channelCount / 3)
    }

    @Test
    fun `unequal sides use the longer count when it fits, else the shorter`() {
        val controllers = setUp()
        // A: left 10, right 11, top 10, bottom 10 = 41 measured; B starts right after at 41.
        // The longer side (11) would make A 42 long and run into B, so A gets 10 (40 pixels).
        val tight = XLightsLayoutWriter.apply(effects, controllers, plan("""
          {"controllers":[{"name":"Octa6","ports":[{"port":2,"items":[
            {"name":"Window - A","kind":"frame","sideNames":["right","top","left","bottom"],"sides":[11,10,10,10],"first":0,"saved":true},
            {"name":"Window - B","kind":"frame","sideNames":["right","top","left","bottom"],"sides":[10,10,10,10],"first":41,"saved":true}
          ]}]}]}
        """), { busses }, { 3 })
        assertTrue(tight.xml.contains("""name="Window - A" DisplayAs="Window Frame" Controller="Octa6" StartChannel="!Octa6:31" TopNodes="10" SideNodes="10""""), tight.xml)
        assertTrue(tight.warnings.any { it.contains("no room for the longer side") }, tight.warnings.toString())
        // The pixel left over between A (ends 40) and B (41) is a 1-pixel null: "Null - A" reused.
        assertTrue(tight.xml.contains("""name="Null - A" DisplayAs="Single Line" LayoutGroup="Nulls" Controller="Octa6" StartChannel="!Octa6:151" NumStrings="1" NodesPerString="1""""), tight.xml)

        // With room before B, A gets the longer side (11).
        val roomy = XLightsLayoutWriter.apply(effects, controllers, plan("""
          {"controllers":[{"name":"Octa6","ports":[{"port":2,"items":[
            {"name":"Window - A","kind":"frame","sideNames":["right","top","left","bottom"],"sides":[11,10,10,10],"first":0,"saved":true},
            {"name":"Window - B","kind":"frame","sideNames":["right","top","left","bottom"],"sides":[10,10,10,10],"first":45,"saved":true}
          ]}]}]}
        """), { busses }, { 3 })
        assertTrue(roomy.xml.contains("""TopNodes="10" SideNodes="11""""), roomy.xml)
    }

    @Test
    fun `chained models are re-linked in the new order, and pre and post nulls keep their roles`() {
        val chained = effects
            .replace("""name="Window - A" DisplayAs""", """name="Window - A" ModelChain="" DisplayAs""")
            .replace("""name="Null - A" DisplayAs""", """name="Null - A" ModelChain="&gt;Window - A" DisplayAs""")
            .replace("""name="Window - B" DisplayAs""", """name="Window - B" ModelChain="&gt;Null - A" DisplayAs""")
        dir.resolve("xlights_networks.xml").toFile().writeText(
            """<Networks><Controller Name="Octa6" IP="1.2.3.4"><network MaxChannels="330"/></Controller></Networks>""")
        dir.resolve("xlights_rgbeffects.xml").toFile().writeText(chained)
        val controllers = XLightsConfigParser().parse(dir)
        // A at 0 (no leading spares), B at 45 with 5 pre-null pixels: the gap is all B's pre-null.
        val r = XLightsLayoutWriter.apply(chained, controllers, plan("""
          {"controllers":[{"name":"Octa6","ports":[{"port":2,"items":[
            {"name":"Window - A","kind":"frame","sideNames":["right","top","left","bottom"],"sides":[10,10,10,10],"first":0,"saved":true},
            {"name":"Window - B","kind":"frame","sideNames":["right","top","left","bottom"],"sides":[10,10,10,10],"first":45,"lead":5,"saved":true}
          ]}]}]}
        """), { busses }, { 3 })
        val xml = r.xml
        // "Null - A" (no pre/post in its name) takes the only target: B's 5-pixel pre-null at 40.
        assertTrue(xml.contains("""name="Null - A" ModelChain="&gt;Window - A" DisplayAs="Single Line" LayoutGroup="Nulls" Controller="Octa6" StartChannel="!Octa6:151" NumStrings="1" NodesPerString="5""""), xml)
        assertTrue(xml.contains("""name="Window - B" ModelChain="&gt;Null - A""""), xml)
        assertTrue(r.changes.none { it.contains("ModelChain") }, r.changes.toString())

        // Now no spares at all between them: the null goes, and B chains straight to A.
        val r2 = XLightsLayoutWriter.apply(chained, controllers, plan("""
          {"controllers":[{"name":"Octa6","ports":[{"port":2,"items":[
            {"name":"Window - A","kind":"frame","sideNames":["right","top","left","bottom"],"sides":[10,10,10,10],"first":0,"saved":true},
            {"name":"Window - B","kind":"frame","sideNames":["right","top","left","bottom"],"sides":[10,10,10,10],"first":40,"saved":true}
          ]}]}]}
        """), { busses }, { 3 })
        assertFalse(r2.xml.contains("""name="Null - A""""), r2.xml)
        assertTrue(r2.xml.contains("""name="Window - B" ModelChain="&gt;Window - A""""), r2.xml)
    }

    @Test
    fun `rotation keeps xLights' long spelling`() {
        val long = effects.replace("""name="Window - A" DisplayAs="Window Frame"""", """name="Window - A" Rotation="Counter Clockwise" DisplayAs="Window Frame"""")
        dir.resolve("xlights_networks.xml").toFile().writeText(
            """<Networks><Controller Name="Octa6" IP="1.2.3.4"><network MaxChannels="330"/></Controller></Networks>""")
        dir.resolve("xlights_rgbeffects.xml").toFile().writeText(long)
        val r = XLightsLayoutWriter.apply(long, XLightsConfigParser().parse(dir), plan("""
          {"controllers":[{"name":"Octa6","ports":[{"port":2,"items":[
            {"name":"Window - A","kind":"frame","sideNames":["right","top","left","bottom"],"sides":[10,10,10,10],"first":0,"corner":"br","dir":"ccw","saved":true}
          ]}]}]}
        """), { busses }, { 3 })
        assertTrue(r.xml.contains("""Rotation="Counter Clockwise""""), r.xml)
        assertTrue(r.changes.none { it.contains("Rotation") }, r.changes.toString())
    }

    @Test
    fun `a model on the next port is never treated as this port's spare`() {
        // Port 2 grew in WLED (100 -> 110) but xLights still has port 3's placeholder null at
        // old pixel 110 (port-relative 100), now inside port 2's range.
        val withNext = effects.replace("</models>", """  <model name="Null - Octa6 Port3" DisplayAs="Single Line" LayoutGroup="Nulls" Controller="Octa6" StartChannel="!Octa6:331" NumStrings="1" NodesPerString="1" StringType="RGB Nodes">
              <ControllerConnection Port="3"/>
            </model>
          </models>""")
        dir.resolve("xlights_networks.xml").toFile().writeText(
            """<Networks><Controller Name="Octa6" IP="1.2.3.4"><network MaxChannels="333"/></Controller></Networks>""")
        dir.resolve("xlights_rgbeffects.xml").toFile().writeText(withNext)
        val r = XLightsLayoutWriter.apply(withNext, XLightsConfigParser().parse(dir), plan("""
          {"controllers":[{"name":"Octa6","ports":[{"port":2,"items":[
            {"name":"Window - A","kind":"frame","sideNames":["right","top","left","bottom"],"sides":[10,10,10,10],"first":0,"saved":true},
            {"name":"Window - B","kind":"frame","sideNames":["right","top","left","bottom"],"sides":[10,10,10,10],"first":45,"saved":true}
          ]}]}]}
        """), { listOf(WledBus(0, 10), WledBus(10, 110), WledBus(120, 1)) }, { 3 })
        assertTrue(r.xml.contains("""name="Null - Octa6 Port3""""), r.xml)
        assertTrue(r.changes.none { it.contains("Port3") }, r.changes.toString())
    }

    @Test
    fun `ports with nothing saved are left alone, and overlaps stop the port`() {
        val controllers = setUp()
        val none = XLightsLayoutWriter.apply(effects, controllers, plan("""
          {"controllers":[{"name":"Octa6","ports":[{"port":2,"items":[{"name":"Window - A","kind":"frame","sideNames":["right"],"sides":[1],"first":0,"saved":false}]}]}]}
        """), { busses }, { 3 })
        assertEquals(effects, none.xml)
        assertTrue(none.changes.isEmpty())

        val overlap = XLightsLayoutWriter.apply(effects, controllers, plan("""
          {"controllers":[{"name":"Octa6","ports":[{"port":2,"items":[
            {"name":"Window - A","kind":"frame","sideNames":["right","top","left","bottom"],"sides":[10,10,10,10],"first":0,"saved":true},
            {"name":"Window - B","kind":"frame","sideNames":["right","top","left","bottom"],"sides":[10,10,10,10],"first":30,"saved":true}
          ]}]}]}
        """), { busses }, { 3 })
        assertEquals(effects, overlap.xml)
        assertFalse(overlap.warnings.none { it.contains("runs into") })
    }
}
