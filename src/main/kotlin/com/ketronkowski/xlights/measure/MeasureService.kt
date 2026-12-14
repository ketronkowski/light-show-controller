package com.ketronkowski.xlights.measure

import com.fasterxml.jackson.databind.ObjectMapper
import com.ketronkowski.xlights.domain.WledDevice
import com.ketronkowski.xlights.wled.WledApiClient
import com.ketronkowski.xlights.xlights.XLightsConfigParser
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Service
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import kotlin.io.path.exists
import kotlin.io.path.readText

/** A run of pixels to light, relative to the start of the port (stop is exclusive). */
data class PaintRange(val start: Int, val stop: Int, val color: String)

/** One WLED segment that holds some of a port's pixels (stop exclusive, device pixels). */
data class SegmentPart(val id: Int, val start: Int, val stop: Int, val on: Boolean = true)

/**
 * Where a port's pixels live on the device: its hardware bus and the WLED segments over it.
 * After Fix a port usually has one segment per xLights model (nulls switched off); the
 * finder paints across all of them. [segmentId]/[segmentStart]/[segmentStop] are the first.
 */
data class MeasureTarget(
    val ip: String,
    val port: Int,          // 1-based output number, as labelled on the board
    val busStart: Int,
    val busLen: Int,
    val segmentId: Int,
    val segmentStart: Int,
    val segmentStop: Int,
    // On/brightness from before measuring began. The page keeps these so it can still
    // restore them if the app restarts mid-measure and forgets its session.
    val originalOn: Boolean? = null,
    val originalBri: Int? = null,
    val parts: List<SegmentPart> = listOf(SegmentPart(segmentId, segmentStart, segmentStop)),
    // Segments that were switched off (nulls): lit while measuring, switched off again after.
    val offSegments: List<Int> = parts.filter { !it.on }.map { it.id },
)

/**
 * Drives the "boundary finder": lights a port's pixels in measuring colors so you can see,
 * from the yard, exactly where each window's frame begins and ends.
 *
 * Everything it does on the device is temporary state, never config:
 *  - `lor: 2` makes WLED ignore live DDP/E1.31 data until rebooted or reset (so FPP or
 *    xLights can't paint over the measuring colors),
 *  - `seg.i` sets individual pixels, which freezes that segment,
 *  - the global brightness is turned down.
 * [stop] puts all three back. A reboot also clears them.
 */
@Service
class MeasureService(
    private val apiClient: WledApiClient,
    private val objectMapper: ObjectMapper,
    @Value("\${xlights.data-dir}") dataDir: String,
    private val parser: XLightsConfigParser = XLightsConfigParser(),
) {
    private val log = LoggerFactory.getLogger(MeasureService::class.java)
    private val planFile: Path = Path.of(dataDir, "measure", "plan.json")
    private val xlightsDir: Path = Path.of(dataDir, "xlights")

    private data class Session(val target: MeasureTarget, val originalOn: Boolean, val originalBri: Int)

    private val sessions = ConcurrentHashMap<String, Session>()

    fun start(ip: String, port: Int, brightness: Int): MeasureTarget {
        val device = apiClient.fetchDevice(ip)
        val target = resolveTarget(device, port)
        // Keep the brightness from before the first start, so restarting on another port
        // doesn't make the measuring brightness the "original".
        val previous = sessions[ip]
        val original = previous?.let { it.originalOn to it.originalBri }
            ?: apiClient.fetchState(ip).let { it.on to it.bri }
        if (previous != null && previous.target.port != target.port) {
            unfreeze(ip, previous.target.parts.map { it.id }, previous.target.offSegments)
        }
        sessions[ip] = Session(target, original.first, original.second)
        apiClient.postState(ip, mapOf("on" to true, "bri" to clampBri(brightness), "lor" to 2))
        log.info("Measuring session started on {} port {} (segment {})", ip, port, target.segmentId)
        return target.copy(originalOn = original.first, originalBri = original.second)
    }

    fun paint(ip: String, ranges: List<PaintRange>, brightness: Int?) {
        val session = sessions[ip] ?: throw IllegalArgumentException("No measuring session on $ip; start one first")
        val body = buildMap<String, Any?> {
            put("on", true)
            if (brightness != null) put("bri", clampBri(brightness))
            put("seg", segmentLeds(session.target, ranges))
        }
        apiClient.postState(ip, body)
    }

    /**
     * Restores the device. [restoreOn]/[restoreBri], when the page sends them, win over the
     * session's: after an app restart the session is rebuilt mid-measure and would otherwise
     * "restore" the measuring brightness. With no session at all, a [port] still lets it
     * unfreeze that port's segment; live data is always turned back on.
     */
    fun stop(ip: String, port: Int? = null, restoreOn: Boolean? = null, restoreBri: Int? = null, offSegments: List<Int>? = null) {
        val session = sessions.remove(ip)
        val target = session?.target ?: port?.let { resolveTarget(apiClient.fetchDevice(ip), it) }
        if (target != null) unfreeze(ip, target.parts.map { it.id }, offSegments ?: session?.target?.offSegments ?: emptyList())
        val on = restoreOn ?: session?.originalOn
        val bri = restoreBri ?: session?.originalBri
        apiClient.postState(ip, buildMap {
            if (on != null) put("on", on)
            if (bri != null) put("bri", clampBri(bri))
            put("lor", 0)
        })
        log.info("Measuring on {} stopped (session {}, port {})", ip, if (session != null) "found" else "lost", port)
    }

    fun activeSessions(): List<MeasureTarget> = sessions.values.map { it.target }

    // ── Plan + results persistence ──────────────────────────────────────────

    fun loadPlan(): String =
        if (planFile.exists()) planFile.readText() else startingPlan()

    fun savePlan(json: String) {
        require(json.length <= MAX_PLAN_BYTES) { "Plan is larger than $MAX_PLAN_BYTES bytes" }
        val node = try {
            objectMapper.readTree(json)
        } catch (e: Exception) {
            throw IllegalArgumentException("Plan is not valid JSON: ${e.message}")
        }
        require(node != null && node.isObject && node.has("controllers")) { "Plan must be a JSON object with a 'controllers' list" }
        Files.createDirectories(planFile.parent)
        Files.writeString(planFile, objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(node))
    }

    fun resetPlan(): String {
        Files.deleteIfExists(planFile)
        return startingPlan()
    }

    /**
     * The plan a fresh pass starts from: built from the uploaded xLights layout and the
     * controllers' live WLED outputs, or the bundled 2026 guesses if there's no upload
     * (or it has no Window Frame models on a reachable controller).
     */
    private fun startingPlan(): String {
        if (!xlightsDir.resolve("xlights_networks.xml").exists() || !xlightsDir.resolve("xlights_rgbeffects.xml").exists()) {
            return defaultPlan()
        }
        return try {
            val controllers = parser.parse(xlightsDir)
            val label = runCatching {
                objectMapper.readTree(xlightsDir.resolve("upload-meta.json").toFile()).path("folderLabel").asText(null)
            }.getOrNull()
            val plan = MeasurePlanBuilder.build(
                controllers, label,
                bussesOf = { c ->
                    runCatching { apiClient.fetchDevice(c.ipAddress!!).busses }
                        .onFailure { log.warn("Boundary finder plan: {} unreachable: {}", c.name, it.message) }
                        .getOrNull()
                },
                channelsPerPixel = ::channelsPerPixel,
            )
            @Suppress("UNCHECKED_CAST")
            if ((plan["controllers"] as List<Any>).isEmpty()) {
                log.warn("Boundary finder plan: no Window Frame models on a reachable controller; using the bundled guesses")
                defaultPlan()
            } else {
                objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(plan)
            }
        } catch (e: Exception) {
            log.warn("Boundary finder plan: could not build from the xLights upload, using the bundled guesses: {}", e.message)
            defaultPlan()
        }
    }

    /**
     * Applies the saved measurements to the uploaded xlights_rgbeffects.xml. With [save] the
     * app's own copy is replaced too (the previous one kept as a .before-boundary-finder.xml),
     * so Validate/Fix use the new layout right away. [baseSha256] is the uploaded file's hash,
     * so the page can check the show folder still holds that same file before overwriting it.
     */
    fun sendToXLights(save: Boolean): Pair<LayoutChanges, String> {
        val effects = xlightsDir.resolve("xlights_rgbeffects.xml")
        require(effects.exists() && xlightsDir.resolve("xlights_networks.xml").exists()) {
            "No xLights layout uploaded: upload the show folder on the home page first."
        }
        require(planFile.exists()) { "Nothing measured yet: save at least one model first." }
        val xml = effects.readText()
        val base = sha256(xml)
        val result = XLightsLayoutWriter.apply(
            xml, parser.parse(xlightsDir), objectMapper.readTree(planFile.toFile()),
            bussesOf = { c -> runCatching { apiClient.fetchDevice(c.ipAddress!!).busses }.getOrNull() },
            channelsPerPixel = ::channelsPerPixel,
        )
        if (save && result.changes.isNotEmpty()) {
            Files.copy(effects, xlightsDir.resolve("xlights_rgbeffects.before-boundary-finder.xml"), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            Files.writeString(effects, result.xml)
            log.info("Boundary finder results written to the uploaded xLights layout ({} changes)", result.changes.size)
        }
        return result to base
    }

    private fun channelsPerPixel(c: com.ketronkowski.xlights.domain.XLightsController) =
        if (c.models.isNotEmpty() && c.models.all { it.bytesPerNode == 4 }) 4 else 3

    private fun sha256(s: String) = java.security.MessageDigest.getInstance("SHA-256")
        .digest(s.toByteArray()).joinToString("") { "%02x".format(it) }

    private fun defaultPlan(): String =
        javaClass.getResourceAsStream("/measure/default-plan.json")!!.bufferedReader().readText()

    private fun unfreeze(ip: String, ids: List<Int>, offIds: List<Int>) {
        apiClient.postState(ip, mapOf("seg" to ids.map { id ->
            if (id in offIds) mapOf("id" to id, "frz" to false, "on" to false) else mapOf("id" to id, "frz" to false)
        }))
    }

    companion object {
        const val MAX_PLAN_BYTES = 256 * 1024
        private val HEX = Regex("^[0-9A-Fa-f]{6}$")

        private fun clampBri(b: Int) = b.coerceIn(1, 255)

        /** Finds the hardware bus for a 1-based port, and the single segment that covers all of it. */
        fun resolveTarget(device: WledDevice, port: Int): MeasureTarget {
            val bus = device.busses.getOrNull(port - 1)
                ?: throw IllegalArgumentException("${device.name} has ${device.busses.size} outputs; there is no port $port")
            val busStop = bus.start + bus.len
            val parts = device.segments
                .filter { it.stop > it.start && it.start < busStop && it.stop > bus.start }
                .sortedBy { it.start }
                .map { SegmentPart(it.id, it.start, it.stop, it.on) }
            if (parts.isEmpty()) throw IllegalArgumentException(
                "No WLED segment on ${device.name} covers port $port (LEDs ${bus.start}-${busStop - 1}). " +
                    "Run Fix on the home page, then try again.")
            val first = parts.first()
            return MeasureTarget(device.ipAddress, port, bus.start, bus.len, first.id, first.start, first.stop, parts = parts)
        }

        /**
         * `seg` entries for a paint: each segment over the port gets the part of the picture
         * that falls inside it, as segment-relative `[start, stop, "RRGGBB"]` triples after
         * a black base, and is switched on (nulls are off after Fix).
         */
        fun segmentLeds(target: MeasureTarget, ranges: List<PaintRange>): List<Map<String, Any>> {
            ranges.forEach { require(HEX.matches(it.color)) { "Color '${it.color}' must be 6 hex digits" } }
            return target.parts.mapNotNull { part ->
                // This segment's share of the port, port-relative.
                val from = maxOf(part.start, target.busStart) - target.busStart
                val to = minOf(part.stop, target.busStart + target.busLen) - target.busStart
                if (to <= from) return@mapNotNull null
                val offset = target.busStart - part.start          // port pixel p is segment pixel p + offset
                val leds = mutableListOf<Any>(from + offset, to + offset, "000000")
                for (r in ranges) {
                    val a = maxOf(r.start, from)
                    val b = minOf(r.stop, to)
                    if (b <= a) continue
                    leds += a + offset
                    leds += b + offset
                    leds += r.color.uppercase()
                }
                mapOf("id" to part.id, "on" to true, "i" to leds)
            }
        }

        /**
         * Builds WLED's `seg.i` array: first the whole port black, then each range, as
         * `[start, stop, "RRGGBB"]` triples relative to the segment start.
         */
        fun individualLeds(target: MeasureTarget, ranges: List<PaintRange>): List<Any> {
            val offset = target.busStart - target.segmentStart
            val out = mutableListOf<Any>(offset, offset + target.busLen, "000000")
            for (r in ranges) {
                require(HEX.matches(r.color)) { "Color '${r.color}' must be 6 hex digits" }
                val start = r.start.coerceAtLeast(0)
                val stop = r.stop.coerceAtMost(target.busLen)
                if (stop <= start) continue
                out += offset + start
                out += offset + stop
                out += r.color.uppercase()
            }
            return out
        }
    }
}
