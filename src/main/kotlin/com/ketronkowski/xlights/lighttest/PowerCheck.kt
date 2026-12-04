package com.ketronkowski.xlights.lighttest

import com.ketronkowski.xlights.preshow.JsonHttp
import com.ketronkowski.xlights.preshow.PreShowProperties
import org.springframework.stereotype.Component

/** The show circuit's real power draw, in watts. */
fun interface PowerMeter {
    fun watts(): Double
}

/**
 * Reads a Shelly Gen2+ (Plus 1PM) on its local RPC API. It refreshes `apower` about once
 * a second, where Home Assistant only hears about a change every several seconds.
 */
@Component
class ShellyPowerMeter(
    private val http: JsonHttp,
    private val props: PreShowProperties,
) : PowerMeter {
    override fun watts(): Double {
        val cfg = props.lights.power
        val reply = http.get("${cfg.shellyUrl.trimEnd('/')}/rpc/Switch.GetStatus?id=${cfg.switchId}").body
        val w = reply.path("apower")
        check(w.isNumber) { "the Shelly's reply has no apower" }
        return w.asDouble()
    }
}

/** One model lit alone: the circuit's watts dark before, lit, and dark after. */
data class PowerReading(val before: Double, val lit: Double, val after: Double) {
    /** The rise over the higher of the two dark readings, so a drifting baseline never counts as "lit". */
    val jump: Double get() = lit - maxOf(before, after)
    val drift: Double get() = kotlin.math.abs(after - before)
}

/**
 * Lights models one at a time and measures the circuit's rise. Each model's "after" dark
 * reading is the next one's "before", so a model costs [PreShowProperties.PowerCheck.holdMs]
 * plus [PreShowProperties.PowerCheck.darkSettleMs] and [PreShowProperties.PowerCheck.darkMs].
 */
class PowerProbe(
    private val meter: PowerMeter,
    private val cfg: PreShowProperties.PowerCheck,
    private val sleep: (Long) -> Unit = { Thread.sleep(it) },
) {
    /**
     * [light] lights one model alone; [dark] sends black to it, so FPP keeps sending data. Stopping
     * FPP's test mode instead lets every board drop its pixel supplies after a few seconds, which
     * swings the circuit by about 300 W (measured 2026-12-02) and drowns any one model.
     * Calls [onEach] per model (abort checks, progress) before lighting it.
     */
    fun measure(
        targets: List<ModelTarget>,
        light: (ModelTarget) -> Unit,
        dark: (ModelTarget) -> Unit,
        onEach: (Int, ModelTarget) -> Unit = { _, _ -> },
    ): Map<String, PowerReading> {
        if (targets.isEmpty()) return emptyMap()
        val out = linkedMapOf<String, PowerReading>()
        // Data wakes every board's supplies: let them come up before the first baseline.
        dark(targets.first())
        sleep(cfg.warmupMs)
        var before = sample(cfg.darkMs)
        for ((i, t) in targets.withIndex()) {
            onEach(i, t)
            light(t)
            sleep(cfg.settleMs)
            val lit = sample((cfg.holdMs - cfg.settleMs).coerceAtLeast(cfg.sampleMs))
            dark(t)
            // The meter lags: without this, the "after" baseline still holds the lit model's tail,
            // which pushed jumps down (often below zero) and made the next model's baseline drift.
            sleep(cfg.darkSettleMs)
            val after = sample(cfg.darkMs)
            out[t.name] = PowerReading(before, lit, after)
            before = after
        }
        return out
    }

    /** Median of the readings over [ms]: one odd reading (a refresh mid-change) can't move it. */
    internal fun sample(ms: Long): Double {
        val n = (ms / cfg.sampleMs.coerceAtLeast(1)).toInt().coerceAtLeast(1)
        val readings = DoubleArray(n)
        for (i in 0 until n) {
            readings[i] = meter.watts()
            if (i < n - 1) sleep(cfg.sampleMs)
        }
        readings.sort()
        return if (n % 2 == 1) readings[n / 2] else (readings[n / 2 - 1] + readings[n / 2]) / 2
    }

    companion object {
        /**
         * Grades one reading against the model's usual jump. [ref] null with [calibrated] false = the
         * power calibration hasn't run yet: a [PreShowProperties.PowerCheck.minWatts] jump means lit.
         * Once it has run, a model it couldn't measure (no value) is never judged by power.
         */
        fun grade(r: PowerReading, ref: Double?, cfg: PreShowProperties.PowerCheck, calibrated: Boolean = false): PowerVerdict {
            if (r.drift > cfg.maxDriftWatts) return PowerVerdict.UNSURE
            if (ref == null) return when {
                r.jump >= cfg.minWatts -> PowerVerdict.LIT
                // Under minWatts proves nothing for a model whose usual draw is unknown or small.
                calibrated -> PowerVerdict.UNSURE
                else -> PowerVerdict.NONE
            }
            // A model that normally draws too little to see can't be judged by power, except
            // that a clear jump still shows it lit.
            if (ref < cfg.minWatts) return if (r.jump >= cfg.minWatts) PowerVerdict.LIT else PowerVerdict.UNSURE
            val share = r.jump / ref
            return when {
                share >= cfg.litRatio -> PowerVerdict.LIT
                share >= cfg.noneRatio -> PowerVerdict.LOW
                else -> PowerVerdict.NONE
            }
        }

        /** A board port's matching models, as one contiguous FPP channel range. */
        data class PortGroup(val controller: String, val port: Int, val models: List<String>, val first: Int, val last: Int, val boardIp: String?) {
            fun target() = ModelTarget("$controller port $port", controller, first, last, port, boardIp)
        }

        /**
         * Groups the models matching [patterns] by board port. A port is only used when its matching
         * models fill one unbroken channel range (so lighting the range lights nothing else).
         */
        fun portGroups(targets: List<ModelTarget>, patterns: List<String>): List<PortGroup> {
            if (patterns.isEmpty()) return emptyList()
            val res = patterns.map { LightTestChecker.globRegex(it) }
            return targets.filter { t -> t.port != null && res.any { it.matches(t.name) } }
                .groupBy { it.controller to it.port!! }
                .mapNotNull { (key, ms) ->
                    val sorted = ms.sortedBy { it.firstChannel }
                    val contiguous = sorted.zipWithNext().all { (a, b) -> b.firstChannel == a.lastChannel + 1 }
                    if (!contiguous) null
                    else PortGroup(key.first, key.second, sorted.map { it.name }, sorted.first().firstChannel, sorted.last().lastChannel, sorted.first().boardIp)
                }
                .sortedWith(compareBy({ it.controller }, { it.port }))
        }

        fun gradePort(r: PowerReading, cfg: PreShowProperties.PowerCheck): PowerVerdict = when {
            r.drift > cfg.maxDriftWatts -> PowerVerdict.UNSURE
            r.jump >= cfg.portMinWatts -> PowerVerdict.LIT
            else -> PowerVerdict.NONE
        }

        /**
         * Which models to recheck: those the camera graded OFF, then (optionally) those it can't
         * see. When more are OFF than [PreShowProperties.PowerCheck.maxModels], a board or port is
         * down, so only the first model on each dark port is checked.
         */
        fun pick(results: List<ModelResult>, cfg: PreShowProperties.PowerCheck): List<String> {
            val off = results.filter { it.status == LightStatus.OFF }
            val offPick = if (off.size <= cfg.maxModels) off
            else off.groupBy { it.controller to it.port }.values.map { g -> g.minBy { it.firstChannel ?: Int.MAX_VALUE } }
            val away = if (cfg.includeNotInView) results.filter { it.status == LightStatus.NOT_IN_VIEW } else emptyList()
            return (offPick + away).map { it.name }.distinct()
        }
    }
}
