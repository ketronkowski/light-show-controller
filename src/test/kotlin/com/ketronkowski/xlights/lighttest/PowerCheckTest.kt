package com.ketronkowski.xlights.lighttest

import com.ketronkowski.xlights.preshow.Outcome
import com.ketronkowski.xlights.preshow.PreShowProperties
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Instant

class PowerCheckTest {
    private val cfg = PreShowProperties.PowerCheck(shellyUrl = "http://shelly", sampleMs = 500, darkMs = 2000, holdMs = 3000, settleMs = 1000, darkSettleMs = 2000)

    /** A circuit at [base] W with nothing else changing; each lit model adds its own watts. */
    private class FakeCircuit(val base: Double, val draw: Map<String, Double>, val noise: List<Double> = listOf(0.0)) {
        var lit: String? = null
        var reads = 0
        val meter = PowerMeter { base + (lit?.let { draw[it] } ?: 0.0) + noise[reads++ % noise.size] }
    }

    private fun target(name: String, port: Int = 1, first: Int = 1) = ModelTarget(name, "Front Far Left", first, first + 2, port, "192.168.6.42")

    @Test
    fun `a flood at 50 percent stands out from a quiet baseline, a dead one doesn't`() {
        // Today's real baseline: 379-380 W, under 1 W of noise.
        val c = FakeCircuit(379.3, mapOf("Flood - Center" to 9.0, "Flood - Upper Left" to 0.0), listOf(0.0, 0.4, -0.3, 0.2, -0.5))
        val probe = PowerProbe(c.meter, cfg, sleep = {})
        val r = probe.measure(listOf(target("Flood - Center"), target("Flood - Upper Left")),
            light = { c.lit = it.name }, dark = { _ -> c.lit = null })
        val good = r.getValue("Flood - Center")
        val dead = r.getValue("Flood - Upper Left")
        assertTrue(good.jump in 8.0..10.0, "jump ${good.jump}")
        assertTrue(dead.jump < 1.0, "jump ${dead.jump}")
        assertEquals(PowerVerdict.LIT, PowerProbe.grade(good, null, cfg))
        assertEquals(PowerVerdict.NONE, PowerProbe.grade(dead, null, cfg))
        assertEquals(PowerVerdict.LIT, PowerProbe.grade(good, 10.0, cfg))
        assertEquals(PowerVerdict.NONE, PowerProbe.grade(dead, 10.0, cfg))
    }

    @Test
    fun `sampling takes the median, so one odd reading can't move it`() {
        val readings = listOf(380.0, 380.2, 511.0, 379.8)
        var i = 0
        val probe = PowerProbe({ readings[i++ % readings.size] }, cfg, sleep = {})
        assertEquals(380.1, probe.sample(2000), 0.01)
    }

    @Test
    fun `the probe waits for the supplies to settle and reuses each dark reading`() {
        val slept = mutableListOf<Long>()
        val c = FakeCircuit(380.0, mapOf("A" to 5.0, "B" to 5.0))
        PowerProbe(c.meter, cfg, sleep = { slept += it }).measure(listOf(target("A"), target("B")), { c.lit = it.name }, { _ -> c.lit = null })
        // Each 2 s sample is 4 reads 0.5 s apart (1.5 s of sleeping). First dark, then per model:
        // settle 1 s + lit sample + dark sample.
        assertEquals(6_000L + 1_500L + 2 * (1_000L + 1_500L + 2_000L + 1_500L), slept.sum())
        assertEquals(6_000L, slept[0], "supplies warm up on black data before the first baseline")
        assertEquals(1_000L, slept[4], "settle time after lighting the first model")
        assertEquals(2_000L, slept[8], "the meter catches up after going dark before the baseline")
    }

    @Test
    fun `dark between models keeps FPP sending black to the model, never stops test mode`() {
        val calls = mutableListOf<String>()
        val c = FakeCircuit(380.0, mapOf("A" to 5.0))
        PowerProbe(c.meter, cfg, sleep = {}).measure(listOf(target("A")), { calls += "light ${it.name}" }, { calls += "black ${it.name}" })
        assertEquals(listOf("black A", "light A", "black A"), calls)
    }

    @Test
    fun `a meter that lags behind the lights doesn't drag the jump down`() {
        // The Shelly shows each change about 1.5 s late (seen 2026-12-03).
        var now = 0L
        val changes = mutableListOf(0L to 380.0)
        val meter = PowerMeter { changes.last { it.first <= now - 1500 }.second }
        changes.add(0, -10_000L to 380.0)
        val probe = PowerProbe(meter, cfg, sleep = { now += it })
        val r = probe.measure(listOf(target("A")), { changes += now to 390.0 }, { _ -> changes += now to 380.0 }).getValue("A")
        assertEquals(10.0, r.jump, 0.01)
        assertEquals(0.0, r.drift, 0.01)
    }

    @Test
    fun `grading against the learned jump`() {
        fun r(jump: Double, drift: Double = 0.0) = PowerReading(380.0, 380.0 + drift + jump, 380.0 + drift)
        assertEquals(PowerVerdict.LIT, PowerProbe.grade(r(6.0), 10.0, cfg))
        assertEquals(PowerVerdict.LOW, PowerProbe.grade(r(3.0), 10.0, cfg))
        assertEquals(PowerVerdict.NONE, PowerProbe.grade(r(1.0), 10.0, cfg))
        // Too small a model to judge by power.
        assertEquals(PowerVerdict.UNSURE, PowerProbe.grade(r(1.0), 1.5, cfg))
        // A small model that still jumped clearly did light.
        assertEquals(PowerVerdict.LIT, PowerProbe.grade(r(4.0), 1.5, cfg))
        // After a power calibration, a model it couldn't measure is never called dead by power.
        assertEquals(PowerVerdict.UNSURE, PowerProbe.grade(r(1.0), null, cfg, calibrated = true))
        assertEquals(PowerVerdict.LIT, PowerProbe.grade(r(5.0), null, cfg, calibrated = true))
        assertEquals(PowerVerdict.NONE, PowerProbe.grade(r(1.0), null, cfg, calibrated = false))
        // The baseline moved (something else on the circuit changed): don't guess.
        assertEquals(PowerVerdict.UNSURE, PowerProbe.grade(r(10.0, drift = 5.0), 10.0, cfg))
    }

    @Test
    fun `rechecks OFF and out-of-view models, only the first per port when many are off`() {
        fun res(name: String, status: LightStatus, port: Int = 1, first: Int = 1, ctrl: String = "Octa5") =
            ModelResult(name, ctrl, port, status, firstChannel = first)
        val few = listOf(res("A", LightStatus.ON), res("B", LightStatus.OFF), res("C", LightStatus.NOT_IN_VIEW))
        assertEquals(listOf("B", "C"), PowerProbe.pick(few, cfg))
        assertEquals(listOf("B"), PowerProbe.pick(few, cfg.copy(includeNotInView = false)))
        val many = (1..20).map { res("P$it", LightStatus.OFF, port = if (it <= 10) 1 else 2, first = it * 3) }
        assertEquals(listOf("P1", "P11"), PowerProbe.pick(many, cfg))
    }

    @Test
    fun `camera OFF but power lit is a note, power none is a confirmed warning`() {
        val results = listOf(
            ModelResult("Flood - Upper Left", "Front Far Left", 1, LightStatus.OFF, firstChannel = 1, power = PowerVerdict.LIT, watts = 9.1, wattsRef = 9.5),
            ModelResult("Flood - Upper Center", "Front Far Left", 1, LightStatus.OFF, firstChannel = 4, power = PowerVerdict.NONE, watts = 0.2, wattsRef = 9.5),
            ModelResult("Flood - Upper Right", "Front Far Left", 1, LightStatus.ON, firstChannel = 7),
            ModelResult("Snowflake-LFL", "Octa7", 1, LightStatus.OFF, firstChannel = 1, power = PowerVerdict.LIT, watts = 30.0),
            ModelResult("Snowflake-LFR", "Octa7", 1, LightStatus.ON, firstChannel = 400),
            ModelResult("Mailbox - Pole", "Mailbox", 1, LightStatus.NOT_IN_VIEW, power = PowerVerdict.LIT, watts = 25.0),
        )
        val run = LightRun("r", Instant.EPOCH, Instant.EPOCH, results)
        val out = LightTestChecker.results(run, null)
        val warns = out.filter { it.outcome == Outcome.WARN }
        assertEquals(listOf("Flood - Upper Center"), warns.map { it.target })
        assertTrue(warns.single().message.contains("power confirms it"), warns.single().message)
        val pass = out.first()
        assertTrue(pass.message.startsWith("4 of 5 models lit"), pass.message)
        assertTrue(pass.message.contains("camera missed but power shows lit: Flood - Upper Left"), pass.message)
        assertTrue(pass.message.contains("out of view, lit by power: 1"), pass.message)
    }

    @Test
    fun `a port the camera saw dark but power saw lit is not reported as a dead port`() {
        val results = listOf(
            ModelResult("Flood - Upper Left", "Front Far Left", 1, LightStatus.OFF, firstChannel = 1, power = PowerVerdict.LIT, watts = 9.0),
            ModelResult("Flood - Upper Center", "Front Far Left", 1, LightStatus.OFF, firstChannel = 4, power = PowerVerdict.LIT, watts = 9.0),
            ModelResult("Flood - Center", "Front Far Left", 2, LightStatus.ON, firstChannel = 10),
        )
        val out = LightTestChecker.results(LightRun("r", Instant.EPOCH, Instant.EPOCH, results), null)
        assertFalse(out.any { it.outcome == Outcome.WARN }, out.joinToString { it.message })
    }

    @Test
    fun `flood ports group by board port, only when their channels are unbroken`() {
        fun t(name: String, ctrl: String, port: Int, first: Int, len: Int = 3) = ModelTarget(name, ctrl, first, first + len - 1, port, "ip")
        val targets = listOf(
            t("Flood - Upper Left", "Front Far Left", 1, 31945), t("Flood - Upper Center", "Front Far Left", 1, 31948), t("Flood - Upper Right", "Front Far Left", 1, 31951),
            t("Flood - Far Left", "Front Far Left", 2, 31954), t("Flood - Center", "Front Far Left", 2, 31963),
            t("Eaves - Garage", "Octa5", 1, 1, 594),
        )
        val groups = PowerProbe.portGroups(targets, listOf("Flood*"))
        // Port 2 has a gap (31957-31962 belongs to other floods not in this list), so it's left out.
        assertEquals(1, groups.size)
        assertEquals(31945, groups[0].first)
        assertEquals(31953, groups[0].last)
        assertEquals(3, groups[0].models.size)
    }

    @Test
    fun `a flood port with no power draw is a warning, a lit one is a note`() {
        val pc = cfg.copy(portMinWatts = 4.0)
        assertEquals(PowerVerdict.LIT, PowerProbe.gradePort(PowerReading(288.3, 296.0, 288.4), pc))
        assertEquals(PowerVerdict.NONE, PowerProbe.gradePort(PowerReading(288.3, 289.0, 288.4), pc))
        val results = listOf(ModelResult("Eaves", "Octa5", 1, LightStatus.ON, firstChannel = 1))
        val ports = listOf(
            PortPower("Front Far Left", 1, listOf("Flood - Upper Left", "Flood - Upper Center"), PowerVerdict.LIT, 7.6),
            PortPower("Octa5", 4, listOf("Flood - Near Right"), PowerVerdict.NONE, 0.3),
        )
        val out = LightTestChecker.results(LightRun("r", Instant.EPOCH, Instant.EPOCH, results, portPower = ports), null)
        val warn = out.single { it.outcome == Outcome.WARN }
        assertEquals("Octa5 port 4", warn.target)
        assertTrue(out.first().message.contains("1 of 2 flood ports drawing power"), out.first().message)
    }
}
