package com.ketronkowski.xlights.lighttest

import com.ketronkowski.xlights.preshow.CheckContext
import com.ketronkowski.xlights.preshow.CheckResult
import com.ketronkowski.xlights.preshow.PreShowChecker
import com.ketronkowski.xlights.preshow.PreShowProperties
import com.ketronkowski.xlights.preshow.PreShowStore
import org.springframework.stereotype.Component
import java.time.Duration
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * "Lights" layer. In the camera pass (layers: [Lights]) it lights every model and grades
 * it with the camera. In the other passes it repeats the day's camera result, so the
 * 4:50 PM GO / NO-GO includes it without lighting anything again.
 */
@Component
class LightTestChecker(
    private val service: LightTestService,
    private val store: PreShowStore,
    private val props: PreShowProperties,
) : PreShowChecker {
    override val layer = "Lights"
    override val timeoutMinutes: Long = 15

    override fun check(ctx: CheckContext): List<CheckResult> {
        if (!props.lights.configured) return emptyList()
        if (ctx.requested(layer)) {
            val run = service.test(ctx.runId, ctx.controllers, ctx.fppHost, respectShowHours = !ctx.manual)
            run.skippedBecause?.let { return listOf(CheckResult.warn(layer, "Camera light test", "camera", "light test skipped: $it")) }
            service.lastRunImage()?.let { store.saveAttachment(ctx.runId, LIGHTS_IMAGE, it) }
            return results(run, null, props.lights.softModels)
        }
        val last = service.lastRun()
        val age = last?.let { Duration.between(it.finishedAt, ctx.now) }
        if (last == null || last.skippedBecause != null || age == null || age.isNegative || age.toHours() >= props.lights.resultMaxAgeHours) {
            return listOf(CheckResult.skip(layer, "Camera light test", "camera", "no camera light test in the last ${props.lights.resultMaxAgeHours} h"))
        }
        service.lastRunImage()?.let { store.saveAttachment(ctx.runId, LIGHTS_IMAGE, it) }
        val time = DateTimeFormatter.ofPattern("h:mm a").withZone(ZoneId.of(props.zone)).format(last.startedAt)
        return results(last, "from the $time camera test", props.lights.softModels)
    }

    companion object {
        const val LIGHTS_IMAGE = "lights.jpg"
        private const val LAYER = "Lights"

        /**
         * "Does it light" is the question: a model either lit or it didn't. Dim is only a note.
         * Dark models, ports and boards are warnings, so the show still gets a GO: the board and
         * power layers already block on a board that's down, and a few dark props don't stop the
         * show (Kevin, 2026-11-25). Only most of the show dark is a blocker. One row per problem, rolled up so a dead board, port or wiring break is one line, not
         * forty: a whole controller dark, then a whole port dark, then a port dark from one
         * model on (a data break), then single models. [softModels] (name patterns) may hide
         * behind other props, so one of them not lighting is a note unless its whole port is dark (a warning).
         *
         * Power recheck: a model the camera graded OFF that the show circuit's meter saw draw its
         * usual watts counts as lit (a note: the camera missed it, usually at dusk). One the meter
         * also saw draw nothing is a confirmed warning. Models out of the camera's view only get notes.
         */
        fun results(run: LightRun, note: String?, softModels: List<String> = emptyList()): List<CheckResult> {
            val suffix = note?.let { " ($it)" } ?: ""
            val soft = softModels.map { globRegex(it) }
            fun isSoft(m: ModelResult) = soft.any { it.matches(m.name) }
            val tested = run.results.filter { it.status != LightStatus.NOT_IN_VIEW }
            if (tested.isEmpty()) return listOf(CheckResult.warn(LAYER, "Camera light test", "camera", "no models in the camera's view$suffix"))
            val off = tested.filter { it.status == LightStatus.OFF && !it.lit }
            if (off.size >= tested.size * 0.8 && tested.size >= 5) {
                return listOf(CheckResult.fail(LAYER, "Camera light test", "camera",
                    "${off.size} of ${tested.size} models didn't light: the show has no power or data, or the camera moved since calibration$suffix"))
            }
            val out = mutableListOf<CheckResult>()
            val covered = mutableSetOf<String>()
            for ((ctrl, models) in tested.groupBy { it.controller }) {
                if (models.size >= 2 && models.all { it.status == LightStatus.OFF && !it.lit }) {
                    out += CheckResult.warn(LAYER, "Board lit", ctrl, "none of its ${models.size} models in view lit: board, power or data problem$suffix")
                    covered += models.map { it.name }
                    continue
                }
                for ((port, onPort) in models.filter { it.port != null }.groupBy { it.port }) {
                    if (onPort.size >= 2 && onPort.all { it.status == LightStatus.OFF && !it.lit }) {
                        out += CheckResult.warn(LAYER, "Port lit", "$ctrl port $port",
                            "none of its ${onPort.size} models lit: port, fuse, power injection or first pixel$suffix")
                        covered += onPort.map { it.name }
                        continue
                    }
                    // A data break: everything after one point on the port is dark (hidden soft models aside).
                    val wired = onPort.filter { !isSoft(it) && it.firstChannel != null }.sortedBy { it.firstChannel }
                    val lastLit = wired.indexOfLast { it.status != LightStatus.OFF || it.lit }
                    val tail = if (lastLit >= 0) wired.drop(lastLit + 1) else emptyList()
                    if (tail.size >= 2) {
                        out += CheckResult.warn(LAYER, "Port lit", "$ctrl port $port",
                            "dark from ${tail.first().name} on (${tail.size} models): data break between ${wired[lastLit].name} and ${tail.first().name}$suffix")
                        covered += tail.map { it.name }
                    }
                }
            }
            val hidden = off.filter { it.name !in covered && isSoft(it) }
            for (m in off.filter { it.name !in covered && !isSoft(it) }) {
                val why = when (m.power) {
                    PowerVerdict.NONE -> "didn't light (${m.where}); power confirms it: ${m.powerNote}"
                    PowerVerdict.LOW -> "partly lit (${m.where}): power ${m.powerNote}, part of it is out"
                    else -> "didn't light (${m.where})"
                }
                out += CheckResult.warn(LAYER, "Model lit", m.name, "$why$suffix")
            }
            val missed = tested.filter { it.cameraMissed }
            for (pp in run.portPower.filter { it.verdict == PowerVerdict.NONE }) {
                out += CheckResult.warn(LAYER, "Port lit (power)", pp.where,
                    "drew no power at full white (%+.1f W) with its %d models lit: %s. Fuse, power or data$suffix".format(pp.watts ?: 0.0, pp.models.size, pp.models.joinToString()))
            }
            val away = run.results.filter { it.status == LightStatus.NOT_IN_VIEW && it.power != null }
            val lit = tested.size - off.size
            val dim = tested.count { it.status == LightStatus.DIM }
            val notInView = run.results.size - tested.size
            val notes = buildList {
                if (notInView > 0) add("$notInView not in the camera's view")
                if (hidden.isNotEmpty()) add("not seen, may be hidden: ${hidden.joinToString { it.name }}")
                if (dim > 0) add("$dim dimmer than at calibration (twilight or part of a string; not a failure)")
                run.portPower.takeIf { it.isNotEmpty() }?.let { pp ->
                    val ok = pp.count { it.verdict == PowerVerdict.LIT }
                    val unsure = pp.filter { it.verdict == PowerVerdict.UNSURE }
                    add("$ok of ${pp.size} flood ports drawing power" + if (unsure.isNotEmpty()) " (${unsure.joinToString { it.where }} unsure)" else "")
                }
                if (missed.isNotEmpty()) add("camera missed but power shows lit: ${missed.joinToString { "${it.name} ${it.powerNote}" }}")
                away.filter { it.power == PowerVerdict.LIT }.takeIf { it.isNotEmpty() }?.let { add("out of view, lit by power: ${it.size}") }
                away.filter { it.power == PowerVerdict.NONE || it.power == PowerVerdict.LOW }.takeIf { it.isNotEmpty() }?.let { l ->
                    add("out of view, little or no power: ${l.joinToString { "${it.name} ${it.powerNote}" }}")
                }
            }
            out.add(0, CheckResult.pass(LAYER, "Camera light test", "camera",
                "$lit of ${tested.size} models lit" + notes.joinToString("") { "; $it" } + suffix))
            return out
        }

        /** `PeaceStake-*` style name pattern, ignoring case. */
        internal fun globRegex(glob: String): Regex =
            Regex(glob.split("*").joinToString(".*") { Regex.escape(it) }, RegexOption.IGNORE_CASE)

    }
}
