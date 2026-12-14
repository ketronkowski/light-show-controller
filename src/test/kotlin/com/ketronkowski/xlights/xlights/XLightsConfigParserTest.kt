package com.ketronkowski.xlights.xlights

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.nio.file.Paths

class XLightsConfigParserTest {

    private val parser = XLightsConfigParser()
    private val showDir = Paths.get(
        requireNotNull(javaClass.classLoader.getResource("xlights")) { "Test fixture directory not found" }.toURI()
    )

    @Test
    fun `parses two controllers from networks xml`() {
        val controllers = parser.parse(showDir)
        assertEquals(2, controllers.size)
        val garage = controllers.find { it.name == "garage-wled" }!!
        // Protocol in xLights is the network protocol (DDP), Vendor is WLED
        assertEquals("DDP", garage.protocol)
        assertEquals("wled-garage.local", garage.ipAddress)
        assertEquals(900, garage.totalChannels)
    }

    @Test
    fun `assigns models to correct controllers`() {
        val controllers = parser.parse(showDir)
        val garage = controllers.find { it.name == "garage-wled" }!!
        assertEquals(5, garage.models.size)

        val roofline = controllers.find { it.name == "roofline-wled" }!!
        assertEquals(2, roofline.models.size)
    }

    @Test
    fun `models sorted by start channel`() {
        val controllers = parser.parse(showDir)
        val garage = controllers.find { it.name == "garage-wled" }!!
        val starts = garage.models.map { it.startChannel }
        assertEquals(starts.sorted(), starts)
    }

    @Test
    fun `detects null gap models by LayoutGroup Nulls`() {
        val controllers = parser.parse(showDir)
        val garage = controllers.find { it.name == "garage-wled" }!!
        val nullModels = garage.models.filter { it.isNull }
        assertEquals(2, nullModels.size)
        // Fixture uses LayoutGroup="Nulls" as the canonical marker
        assertTrue(nullModels.all { it.name.contains("null", ignoreCase = true) })
    }

    @Test
    fun `computes channel count from NumStrings and NodesPerString`() {
        val controllers = parser.parse(showDir)
        val garage = controllers.find { it.name == "garage-wled" }!!
        val icicles = garage.models.find { it.name == "left-icicles" }!!
        // NumStrings=1 × NodesPerString=100 × 3 bytes = 300
        assertEquals(300, icicles.channelCount)
    }

    @Test
    fun `parses StartChannel in xLights controller-relative format`() {
        val controllers = parser.parse(showDir)
        val garage = controllers.find { it.name == "garage-wled" }!!
        val icicles = garage.models.find { it.name == "left-icicles" }!!
        assertEquals(1, icicles.startChannel)  // !garage-wled:1 → 1

        val gap = garage.models.find { it.name == "null-gap-1" }!!
        assertEquals(301, gap.startChannel)    // !garage-wled:301 → 301
    }

    @Test
    fun `custom model node count comes from the node field of CustomModelCompressed`(@org.junit.jupiter.api.io.TempDir dir: java.nio.file.Path) {
        dir.resolve("xlights_networks.xml").toFile().writeText("""
            <Networks><Controller Name="Octa7" IP="1.2.3.4"><network MaxChannels="90"/></Controller></Networks>
        """.trimIndent())
        // Entries are node,row,col: 3 nodes laid out up to column 89 / row 40.
        dir.resolve("xlights_rgbeffects.xml").toFile().writeText("""
            <xrgb><models>
              <model name="Snowflake" Controller="Octa7" StartChannel="!Octa7:1" DisplayAs="Custom"
                     StringType="RGB Nodes" CustomModelCompressed="1,0,10;2,40,89;3,17,26"/>
            </models></xrgb>
        """.trimIndent())

        val model = parser.parse(dir).single().models.single()

        assertEquals(3 * 3, model.channelCount)
    }

    @Test
    fun `reads Window Frame sides and start from either attribute style`(@org.junit.jupiter.api.io.TempDir dir: java.nio.file.Path) {
        dir.resolve("xlights_networks.xml").toFile().writeText("""
            <Networks><Controller Name="Octa6" IP="1.2.3.4"><network MaxChannels="900"/></Controller></Networks>
        """.trimIndent())
        dir.resolve("xlights_rgbeffects.xml").toFile().writeText("""
            <xrgb><models>
              <model name="W1" DisplayAs="Window Frame" Controller="Octa6" StartChannel="!Octa6:1" TopNodes="17" SideNodes="29" BottomNodes="16" Dir="R" StartSide="B" Rotation="CCW" StringType="RGB Nodes"/>
              <model name="W2" DisplayAs="Window Frame" Controller="Octa6" StartChannel="!Octa6:301" parm1="19" parm2="21" parm3="0" Dir="L" StartSide="T" Rotation="Clockwise" StringType="RGB Nodes"/>
              <model name="W3" DisplayAs="Window Frame" Controller="Octa6" StartChannel="!Octa6:601" parm1="10" parm2="5" parm3="10" StringType="RGB Nodes"/>
            </models></xrgb>
        """.trimIndent())

        val m = parser.parse(dir).single().models.associateBy { it.name }

        assertEquals(com.ketronkowski.xlights.domain.WindowFrameShape(17, 29, 16, "br", "ccw"), m.getValue("W1").frame)
        assertEquals((17 + 16 + 58) * 3, m.getValue("W1").channelCount)
        assertEquals(com.ketronkowski.xlights.domain.WindowFrameShape(19, 21, 0, "tl", "cw"), m.getValue("W2").frame)
        assertEquals(61 * 3, m.getValue("W2").channelCount)
        assertEquals(com.ketronkowski.xlights.domain.WindowFrameShape(10, 5, 10, null, null), m.getValue("W3").frame)
    }

    @Test
    fun `keeps only model groups made entirely of the controller's own models`(@org.junit.jupiter.api.io.TempDir dir: java.nio.file.Path) {
        dir.resolve("xlights_networks.xml").toFile().writeText("""
            <Networks>
              <Controller Name="Octa6" IP="1.2.3.4"><network MaxChannels="90"/></Controller>
              <Controller Name="Octa7" IP="1.2.3.5"><network MaxChannels="30"/></Controller>
            </Networks>
        """.trimIndent())
        dir.resolve("xlights_rgbeffects.xml").toFile().writeText("""
            <xrgb><models>
              <model name="Dogwood-Base" Controller="Octa6" StartChannel="!Octa6:1"  NumStrings="1" NodesPerString="10" StringType="RGB Nodes"/>
              <model name="Dogwood-Back" Controller="Octa6" StartChannel="!Octa6:31" NumStrings="1" NodesPerString="10" StringType="RGB Nodes"/>
              <model name="Arch"         Controller="Octa7" StartChannel="!Octa7:1"  NumStrings="1" NodesPerString="10" StringType="RGB Nodes"/>
            </models><modelGroups>
              <modelGroup name="KET - Dogwood" models="Dogwood-Back,Dogwood-Base"/>
              <modelGroup name="Everything"    models="Dogwood-Back,Dogwood-Base,Arch"/>
              <modelGroup name="Sub"           models="Dogwood-Base/Top,Dogwood-Back"/>
            </modelGroups></xrgb>
        """.trimIndent())

        val byName = parser.parse(dir).associateBy { it.name }

        assertEquals(mapOf("KET - Dogwood" to listOf("Dogwood-Back", "Dogwood-Base")), byName.getValue("Octa6").modelGroups)
        assertEquals(emptyMap<String, List<String>>(), byName.getValue("Octa7").modelGroups)
    }

    @Test
    fun `FPP is recognised from the xLights vendor, not the controller name`(@org.junit.jupiter.api.io.TempDir dir: java.nio.file.Path) {
        dir.resolve("xlights_networks.xml").toFile().writeText("""
            <Networks>
              <Controller Name="Show Brain" Vendor="FPP" Model="Player Only" IP="10.0.0.5"><network MaxChannels="0"/></Controller>
              <Controller Name="fpp" Vendor="WLED" IP="10.0.0.6"><network MaxChannels="90"/></Controller>
            </Networks>
        """.trimIndent())
        dir.resolve("xlights_rgbeffects.xml").toFile().writeText("<xrgb><models/></xrgb>")

        val byName = parser.parse(dir).associateBy { it.name }

        assertTrue(byName.getValue("Show Brain").isFpp)
        assertEquals("FPP", byName.getValue("Show Brain").vendor)
        assertFalse(byName.getValue("fpp").isFpp)
    }
}
