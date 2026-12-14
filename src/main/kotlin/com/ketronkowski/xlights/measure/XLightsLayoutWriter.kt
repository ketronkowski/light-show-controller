package com.ketronkowski.xlights.measure

import com.fasterxml.jackson.databind.JsonNode
import com.ketronkowski.xlights.domain.WledBus
import com.ketronkowski.xlights.domain.XLightsController
import com.ketronkowski.xlights.domain.XLightsModel

/** What sending the boundary finder's results to xLights changes, and the edited file. */
data class LayoutChanges(
    val changes: List<String>,
    val warnings: List<String>,
    val xml: String,
)

/**
 * Writes the boundary finder's measurements into `xlights_rgbeffects.xml`.
 *
 * Only ports with at least one saved model are touched. On those, every model in the plan
 * gets its measured start pixel; Window Frames also get their side counts and start
 * corner/direction. The null models in each gap are resized, added (cloned from a null
 * already in the file) or removed so they fill exactly the measured spare pixels: a gap
 * gets the earlier model's post-null, then the later model's pre-null.
 *
 * The file is edited as text, attribute by attribute, so everything else in it (and its
 * formatting) stays exactly as xLights wrote it.
 */
object XLightsLayoutWriter {

    private val NULL_NAME = Regex("^null", RegexOption.IGNORE_CASE)

    private data class Slot(val start: Int, val len: Int)              // port-relative pixels
    private data class Planned(val item: JsonNode, val model: XLightsModel, val start: Int, val len: Int, val side: Int? = null)

    fun apply(
        effectsXml: String,
        controllers: List<XLightsController>,
        plan: JsonNode,
        bussesOf: (XLightsController) -> List<WledBus>?,
        channelsPerPixel: (XLightsController) -> Int,
    ): LayoutChanges {
        val doc = XmlModels(effectsXml)
        val changes = mutableListOf<String>()
        val warnings = mutableListOf<String>()
        val byName = controllers.associateBy { it.name.lowercase() }

        for (pc in plan.path("controllers")) {
            val cName = pc.path("name").asText()
            for (pp in pc.path("ports")) {
                val portNo = pp.path("port").asInt()
                val items = pp.path("items").toList()
                if (items.none { it.path("saved").asBoolean(false) }) continue
                val where = "$cName port $portNo"
                val xc = byName[cName.lowercase()]
                if (xc == null) { warnings += "$where: no controller \"$cName\" in the uploaded xLights layout; skipped."; continue }
                val bus = bussesOf(xc)?.getOrNull(portNo - 1)
                if (bus == null) { warnings += "$where: couldn't read the controller's WLED outputs; skipped."; continue }
                val unsaved = items.filter { !it.path("saved").asBoolean(false) }.map { it.path("name").asText() }
                if (unsaved.isNotEmpty()) warnings += "$where: not saved yet, so written with their current positions only: ${unsaved.joinToString()}."
                applyPort(doc, xc, bus, portNo, channelsPerPixel(xc), items, where, changes, warnings)
            }
        }
        if (changes.isEmpty() && warnings.isEmpty()) warnings += "Nothing to send: no port has a saved model yet."
        return LayoutChanges(changes, warnings, doc.text())
    }

    private fun applyPort(
        doc: XmlModels, xc: XLightsController, bus: WledBus, portNo: Int, bpp: Int, items: List<JsonNode>,
        where: String, changes: MutableList<String>, warnings: MutableList<String>,
    ) {
        fun oldSlot(m: XLightsModel) = Slot((m.startChannel - 1) / bpp - bus.start, m.channelCount / bpp)
        // Models on this port: by old position, but never one xLights puts on another port
        // (a port that grew today would otherwise swallow the next port's first model).
        val onPort = xc.models.filter {
            val s = oldSlot(it)
            s.start >= 0 && s.start < bus.len && (doc.controllerPort(it.name) ?: portNo) == portNo
        }
        val nulls = onPort.filter { it.isNull || NULL_NAME.containsMatchIn(it.name) }

        // 1. Each measured model: its new position and node count.
        val planned = mutableListOf<Planned>()
        for (it in items.sortedBy { it.path("first").asInt() }) {
            val name = it.path("name").asText()
            val m = xc.models.firstOrNull { x -> x.name.equals(name, ignoreCase = true) }
            if (m == null || !doc.has(m.name)) { warnings += "$where: \"$name\" isn't in the uploaded xLights layout; skipped."; continue }
            if (it.path("kind").asText() == "frame" && m.frame != null) {
                val s = sideCounts(it)
                val side = maxOf(s["left"] ?: 0, s["right"] ?: 0)
                planned += Planned(it, m, it.path("first").asInt(), (s["top"] ?: 0) + (s["bottom"] ?: 0) + 2 * side, side)
            } else {
                val len = oldSlot(m).len
                val measured = it.path("sides").sumOf { s -> s.asInt() }
                if (measured != len) warnings += "$where: $name measured $measured pixels but xLights has $len; its shape isn't changed here."
                planned += Planned(it, m, it.path("first").asInt(), len)
            }
        }
        // Unequal left/right: xLights' Window Frame has one side count. Use the longer side when
        // there's room before the next model (the shorter side's last pixel then lights a spare);
        // otherwise the shorter one (the longer side's last pixel becomes a spare, in a null).
        for (i in planned.indices) {
            val p = planned[i]
            if (p.side == null) continue
            val s = sideCounts(p.item)
            val l = s["left"] ?: 0
            val r = s["right"] ?: 0
            if (l == r) continue
            val limit = planned.getOrNull(i + 1)?.start ?: bus.len
            val short = minOf(l, r)
            val fitsLong = p.start + p.len <= limit
            if (!fitsLong) planned[i] = p.copy(len = p.len - 2 * (p.side - short), side = short)
            warnings += "$where: ${p.model.name} left $l / right $r differ; xLights' Window Frame has one side count, so it gets ${planned[i].side}" +
                if (fitsLong) " (one spare pixel past the shorter side lights with it)." else " (no room for the longer side; its last pixel becomes a spare)."
        }
        for (i in 1 until planned.size) {
            val prev = planned[i - 1]
            if (planned[i].start < prev.start + prev.len) {
                warnings += "$where: ${prev.model.name} (${prev.len} pixels from ${prev.start}) runs into ${planned[i].model.name} at ${planned[i].start}; port skipped. Check the measurements."
                return
            }
        }
        planned.lastOrNull()?.let {
            if (it.start + it.len > bus.len) {
                val saved = if (it.item.path("saved").asBoolean(false)) "" else " It isn't saved yet: measure it (or check the earlier models), save, and send again."
                warnings += "$where: ${it.model.name} (${it.len} pixels from ${it.start}) ends at ${it.start + it.len}, past the port's ${bus.len} pixels; port skipped.$saved"
                return
            }
        }
        if (planned.isEmpty()) return

        // 2. Write the models.
        for (p in planned) {
            val edits = linkedMapOf("StartChannel" to "!${xc.name}:${(bus.start + p.start) * bpp + 1}")
            val f = p.model.frame
            if (p.item.path("kind").asText() == "frame" && f != null) {
                val s = sideCounts(p.item)
                edits += doc.frameCountEdits(p.model.name, s["top"] ?: 0, p.side ?: 0, s["bottom"] ?: 0)
                val corner = p.item.path("corner").asText(MeasurePlanBuilder.DEFAULT_CORNER)
                val dir = p.item.path("dir").asText(MeasurePlanBuilder.DEFAULT_DIR)
                edits["StartSide"] = if (corner.startsWith("t")) "T" else "B"
                edits["Dir"] = if (corner.endsWith("r")) "R" else "L"
                // Keep xLights' own spelling ("CW"/"CCW" or "Clockwise"/"Counter Clockwise").
                val longForm = (doc.attr(p.model.name, "Rotation") ?: "").length > 3
                edits["Rotation"] = when {
                    dir == "cw" -> if (longForm) "Clockwise" else "CW"
                    else -> if (longForm) "Counter Clockwise" else "CCW"
                }
            }
            val changed = doc.setAttrs(p.model.name, edits)
            if (changed.isNotEmpty()) changes += "${p.model.name}: ${changed.joinToString()}"
        }

        // 3. Nulls, gap by gap: before the first model, between models, after the last.
        val oldStart = planned.associate { it.model.name to oldSlot(it.model).start }
        val oldEnd = planned.associate { it.model.name to oldSlot(it.model).let { s -> s.start + s.len } }
        val newStart = linkedMapOf<String, Int>()            // every model on the port afterwards
        planned.forEach { newStart[it.model.name] = it.start }
        val removed = mutableSetOf<String>()
        for (i in 0..planned.size) {
            val prev = planned.getOrNull(i - 1)
            val next = planned.getOrNull(i)
            val regionStart = prev?.let { oldEnd.getValue(it.model.name) } ?: 0
            val regionEnd = next?.let { oldStart.getValue(it.model.name) } ?: bus.len
            val existing = nulls.filter { val s = oldSlot(it).start; s >= regionStart && s < regionEnd }.sortedBy { oldSlot(it).start }
            val targets = mutableListOf<Pair<Slot, String>>()
            when {
                prev == null -> if (next!!.start > 0) targets += Slot(0, next.start) to "${next.model.name} pre"
                next == null -> if (existing.isNotEmpty()) {
                    // After the last model: keep the spare run ending where it did.
                    val end = existing.maxOf { oldSlot(it).let { s -> s.start + s.len } }
                    val from = prev.start + prev.len
                    if (end > from) targets += Slot(from, end - from) to "${prev.model.name} post"
                }
                else -> {
                    val from = prev.start + prev.len
                    val gap = next.start - from
                    val pre = next.item.path("lead").asInt(0).coerceIn(0, gap)
                    if (gap - pre > 0) targets += Slot(from, gap - pre) to "${prev.model.name} post"
                    if (pre > 0) targets += Slot(next.start - pre, pre) to "${next.model.name} pre"
                }
            }
            // Reuse the gap's nulls, matching "pre"/"post" in their names when they have them.
            val unused = existing.toMutableList()
            targets.forEach { (slot, label) ->
                val kind = label.substringAfterLast(' ')
                val reuse = unused.firstOrNull { it.name.contains(kind, ignoreCase = true) }
                    ?: unused.firstOrNull { u -> listOf("pre", "post").none { k -> u.name.contains(k, ignoreCase = true) } }
                    ?: unused.firstOrNull()
                reuse?.let { unused.remove(it); newStart[it.name] = slot.start }
                val ch = "!${xc.name}:${(bus.start + slot.start) * bpp + 1}"
                if (reuse != null) {
                    val edits = linkedMapOf("StartChannel" to ch) + doc.lineCountEdits(reuse.name, slot.len)
                    if (edits.size == 1 && slot.len != oldSlot(reuse).len) warnings += "$where: couldn't find the node count on null ${reuse.name}; set it to ${slot.len} in xLights."
                    val changed = doc.setAttrs(reuse.name, edits)
                    if (changed.isNotEmpty()) changes += "${reuse.name}: ${changed.joinToString()}"
                } else {
                    val template = nulls.firstOrNull { doc.has(it.name) }?.name ?: doc.anyNullName()
                    if (template == null) {
                        warnings += "$where: needs a ${slot.len}-pixel null at port pixel ${slot.start} ($label), but there's no null model to copy; add it in xLights."
                    } else {
                        val name = doc.uniqueName("Null - $label")
                        doc.cloneModel(template, name, xc.name, portNo, ch, slot.len)
                        newStart[name] = slot.start
                        changes += "$name: new null, ${slot.len} pixels from port pixel ${slot.start}"
                    }
                }
            }
            unused.forEach {
                doc.remove(it.name)
                removed += it.name
                changes += "${it.name}: removed (no spare pixels there any more)"
            }
        }

        // 4. Model chains: if these models chain (ModelChain=">Previous"), re-link them in
        //    their new wiring order, so a removed or added null doesn't break the chain.
        onPort.filter { it.name !in newStart && it.name !in removed && doc.has(it.name) }
            .forEach { newStart[it.name] = oldSlot(it).start }
        val order = newStart.entries.sortedBy { it.value }.map { it.key }
        if (order.any { !doc.attr(it, "ModelChain").isNullOrEmpty() }) {
            order.forEachIndexed { i, name ->
                val had = doc.attr(name, "ModelChain")
                // The first model starts the port: xLights writes "" (or "Beginning") there.
                val want = if (i == 0) (if (had.equals("Beginning", true)) had!! else "") else ">${order[i - 1]}"
                if (had == null && want.isEmpty()) return@forEachIndexed
                val changed = doc.setAttrs(name, mapOf("ModelChain" to want))
                if (changed.isNotEmpty()) changes += "$name: ${changed.joinToString()}"
            }
        }
    }

    private fun sideCounts(item: JsonNode): Map<String, Int> {
        val names = item.path("sideNames").map { it.asText() }
        val counts = item.path("sides").map { it.asInt() }
        return names.zip(counts).toMap()
    }

}

/** Minimal, format-preserving edits to the `<model>` elements of xlights_rgbeffects.xml. */
internal class XmlModels(xml: String) {
    private val sb = StringBuilder(xml)
    private val attrRe = Regex("""([A-Za-z_][\w.\-]*)\s*=\s*"([^"]*)"""")

    private data class Tag(val start: Int, val end: Int, val elementEnd: Int)   // end = index after '>'

    fun text(): String = sb.toString()

    private fun tags(): Sequence<Tag> = sequence {
        var i = 0
        while (true) {
            val at = sb.indexOf("<model", i)
            if (at < 0) break
            val c = sb.getOrNull(at + 6)
            if (c == null || !c.isWhitespace()) { i = at + 6; continue }
            var j = at + 6
            var quoted = false
            while (j < sb.length && (quoted || sb[j] != '>')) { if (sb[j] == '"') quoted = !quoted; j++ }
            val end = j + 1
            val selfClosing = sb[j - 1] == '/'
            val elementEnd = if (selfClosing) end else sb.indexOf("</model>", end).let { if (it < 0) end else it + 8 }
            yield(Tag(at, end, elementEnd))
            i = end
        }
    }

    private fun attrs(t: Tag): Map<String, String> =
        attrRe.findAll(sb.substring(t.start, t.end)).associate { it.groupValues[1] to unescape(it.groupValues[2]) }

    private fun find(name: String): Tag? = tags().firstOrNull { attrs(it)["name"] == name }

    fun has(name: String) = find(name) != null

    fun attr(name: String, key: String): String? = find(name)?.let { attrs(it)[key] }

    /** The model's xLights controller port (`<ControllerConnection Port="N">`), if it has one. */
    fun controllerPort(name: String): Int? {
        val t = find(name) ?: return null
        val el = sb.substring(t.start, t.elementEnd)
        return Regex("""<ControllerConnection\b[^>]*\sPort\s*=\s*"(\d+)"""").find(el)?.groupValues?.get(1)?.toIntOrNull()
    }

    fun anyNullName(): String? = tags().map { attrs(it) }
        .firstOrNull { it["LayoutGroup"].equals("Nulls", true) || (it["name"] ?: "").startsWith("Null", true) }?.get("name")

    fun uniqueName(base: String): String {
        val names = tags().mapNotNull { attrs(it)["name"]?.lowercase() }.toSet()
        if (base.lowercase() !in names) return base
        return generateSequence(2) { it + 1 }.map { "$base $it" }.first { it.lowercase() !in names }
    }

    /** Sets attributes on a model's start tag; returns "Key old → new" for each real change. */
    fun setAttrs(name: String, values: Map<String, String>): List<String> {
        val out = mutableListOf<String>()
        for ((k, v) in values) {
            val t = find(name) ?: return out
            val tag = sb.substring(t.start, t.end)
            val m = Regex("""(\s)${Regex.escape(k)}\s*=\s*"([^"]*)"""").find(tag)
            if (m != null) {
                if (unescape(m.groupValues[2]) == v) continue
                val r = m.groups[2]!!.range
                sb.replace(t.start + r.first, t.start + r.last + 1, escape(v))
                out += "$k ${unescape(m.groupValues[2])} → $v"
            } else {
                val insertAt = if (tag.endsWith("/>")) t.end - 2 else t.end - 1
                sb.insert(insertAt, " $k=\"${escape(v)}\"")
                out += "$k → $v"
            }
        }
        return out
    }

    /** Window Frame counts, in whichever attribute style the model already uses. */
    fun frameCountEdits(name: String, top: Int, side: Int, bottom: Int): Map<String, String> {
        val a = find(name)?.let { attrs(it) } ?: return emptyMap()
        val modern = "TopNodes" in a || "SideNodes" in a || "BottomNodes" in a || "parm1" !in a
        return if (modern) mapOf("TopNodes" to "$top", "SideNodes" to "$side", "BottomNodes" to "$bottom")
        else mapOf("parm1" to "$top", "parm2" to "$side", "parm3" to "$bottom")
    }

    /** A single-string model's node count (nulls), in whichever attribute style it uses. */
    fun lineCountEdits(name: String, nodes: Int): Map<String, String> {
        val a = find(name)?.let { attrs(it) } ?: return emptyMap()
        return when {
            "NodesPerString" in a -> buildMap { put("NodesPerString", "$nodes"); if ("NumStrings" in a) put("NumStrings", "1") }
            "parm2" in a && a["DisplayAs"].equals("Single Line", true) -> mapOf("parm1" to "1", "parm2" to "$nodes")
            else -> emptyMap()
        }
    }

    fun remove(name: String) {
        val t = find(name) ?: return
        // Take the element's own line with it when it sits alone on one.
        var s = t.start
        while (s > 0 && (sb[s - 1] == ' ' || sb[s - 1] == '\t')) s--
        var e = t.elementEnd
        if (s == 0 || sb[s - 1] == '\n') { if (e < sb.length && sb[e] == '\r') e++; if (e < sb.length && sb[e] == '\n') e++ } else s = t.start
        sb.delete(s, e)
    }

    /** Copies [template]'s whole element under a new name, controller, start and node count. */
    fun cloneModel(template: String, newName: String, controller: String, port: Int, startChannel: String, nodes: Int) {
        val t = find(template) ?: return
        var s = t.start
        while (s > 0 && (sb[s - 1] == ' ' || sb[s - 1] == '\t')) s--
        val indent = sb.substring(s, t.start)
        val copy = sb.substring(t.start, t.elementEnd)
        sb.insert(t.elementEnd, "\n$indent$copy")
        val inserted = t.elementEnd + 1 + indent.length
        // Rename the copy first (find() returns the first match, which is still the original).
        val tagEnd = inserted + (t.end - t.start)
        val tag = sb.substring(inserted, tagEnd)
        val nm = Regex("""(\s)name\s*=\s*"([^"]*)"""").find(tag)!!.groups[2]!!.range
        sb.replace(inserted + nm.first, inserted + nm.last + 1, escape(newName))
        setAttrs(newName, linkedMapOf("Controller" to controller, "StartChannel" to startChannel) + lineCountEdits(newName, nodes))
        // A chained copy would follow the original's chain; it has an explicit start instead.
        if (attr(newName, "ModelChain") != null) setAttrs(newName, mapOf("ModelChain" to ""))
        val nt = find(newName) ?: return
        val el = sb.substring(nt.start, nt.elementEnd)
        val pm = Regex("""(<ControllerConnection\b[^>]*\sPort\s*=\s*")(\d+)""").find(el)
        if (pm != null) { val r = pm.groups[2]!!.range; sb.replace(nt.start + r.first, nt.start + r.last + 1, "$port") }
    }

    private fun escape(s: String) = s.replace("&", "&amp;").replace("\"", "&quot;").replace("<", "&lt;").replace(">", "&gt;")
    private fun unescape(s: String) = s.replace("&quot;", "\"").replace("&lt;", "<").replace("&gt;", ">").replace("&apos;", "'").replace("&amp;", "&")
}
