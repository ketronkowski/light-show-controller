package com.ketronkowski.xlights.preshow

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.ketronkowski.xlights.lighttest.ProtectCamera
import org.springframework.stereotype.Component
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.security.SecureRandom
import java.time.Duration
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLParameters
import javax.net.ssl.TrustManager

/** What the WiFi check reads from the UniFi console (legacy Network API, `data` arrays). */
interface UnifiNetworkReader {
    fun wlans(): JsonNode
    fun networks(): JsonNode
    fun devices(): JsonNode
}

@Component
class UnifiNetworkClient(private val props: PreShowProperties, private val mapper: ObjectMapper) : UnifiNetworkReader {
    private val cfg get() = props.wifi
    private val base get() = cfg.consoleUrl.ifBlank { props.lights.protectUrl }.trimEnd('/')
    private val key get() = cfg.apiKey.ifBlank { props.lights.protectApiKey }
    val configured: Boolean get() = base.isNotBlank() && key.isNotBlank()

    private val client: HttpClient by lazy {
        val b = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(5))
        if (cfg.insecureTls) {
            val ctx = SSLContext.getInstance("TLS").apply { init(null, arrayOf<TrustManager>(ProtectCamera.TrustAll), SecureRandom()) }
            b.sslContext(ctx).sslParameters(SSLParameters().apply { endpointIdentificationAlgorithm = null })
        }
        b.build()
    }

    private fun get(path: String): JsonNode {
        val req = HttpRequest.newBuilder(URI.create("$base/proxy/network/api/s/${cfg.site}/$path"))
            .header("X-API-KEY", key).header("Accept", "application/json")
            .timeout(Duration.ofSeconds(10)).GET().build()
        val res = client.send(req, HttpResponse.BodyHandlers.ofString())
        check(res.statusCode() == 200) { "UniFi answered HTTP ${res.statusCode()} for $path" }
        return mapper.readTree(res.body()).path("data")
    }

    override fun wlans() = get("rest/wlanconf")
    override fun networks() = get("rest/networkconf")
    override fun devices() = get("stat/device")
}

/**
 * Viewer WiFi (WiFi layer): the guest SSID is switched on in UniFi, its network is on,
 * and an access point is actually broadcasting it during show hours, and not outside
 * them (that would mean the UniFi schedule isn't working). Only warnings.
 */
@Component
class GuestWifiChecker(
    private val unifi: UnifiNetworkReader,
    private val props: PreShowProperties,
) : PreShowChecker {
    override val layer = "WiFi"
    private val cfg get() = props.wifi

    override fun check(ctx: CheckContext): List<CheckResult> {
        if (cfg.ssid.isBlank()) return emptyList()
        if (unifi is UnifiNetworkClient && !unifi.configured)
            return listOf(CheckResult.skip(layer, "Broadcasting", cfg.ssid, "UniFi console URL or API key is not set"))
        return try {
            evaluate(unifi.wlans(), unifi.networks(), unifi.devices(), ctx.localNow.toLocalTime())
        } catch (e: Exception) {
            listOf(CheckResult.warn(layer, "Broadcasting", cfg.ssid, "UniFi not readable (${e.brief()})"))
        }
    }

    internal fun evaluate(wlans: JsonNode, networks: JsonNode, devices: JsonNode, now: LocalTime): List<CheckResult> {
        val ssid = cfg.ssid
        val wlan = wlans.firstOrNull { it.path("name").asText() == ssid }
            ?: return listOf(CheckResult.warn(layer, "Enabled", ssid, "no WiFi network named \"$ssid\" in UniFi"))
        val out = mutableListOf<CheckResult>()
        val net = networks.firstOrNull { it.path("_id").asText() == wlan.path("networkconf_id").asText() }
        val netName = net?.path("name")?.asText() ?: "its network"
        out += when {
            !wlan.path("enabled").asBoolean(false) ->
                CheckResult.warn(layer, "Enabled", ssid, "switched off in UniFi (WiFi settings)")
            net != null && !net.path("enabled").asBoolean(true) ->
                CheckResult.warn(layer, "Enabled", ssid, "the SSID is on but network \"$netName\" is off, so phones get no address")
            else -> CheckResult.pass(layer, "Enabled", ssid, "on in UniFi" + (net?.let { ", network \"$netName\" on" } ?: ""))
        }
        val aps = broadcasters(devices, ssid)
        val inHours = !now.isBefore(cfg.onFrom) && now.isBefore(cfg.onUntil)
        val hours = "${clock(cfg.onFrom)} to ${clock(cfg.onUntil)}"
        out += when {
            inHours && aps.isNotEmpty() -> CheckResult.pass(layer, "Broadcasting", ssid, "on air from ${aps.joinToString("; ")}")
            inHours -> CheckResult.warn(layer, "Broadcasting", ssid,
                "no access point is broadcasting it during show hours ($hours). Check the access point and the SSID's schedule in UniFi.")
            aps.isEmpty() -> CheckResult.pass(layer, "Broadcasting", ssid, "off until ${clock(cfg.onFrom)}, as scheduled")
            else -> CheckResult.warn(layer, "Broadcasting", ssid,
                "on air outside show hours (${aps.joinToString("; ")}): the UniFi schedule ($hours) isn't being applied")
        }
        return out
    }

    /** "AP - Frontyard (2.4 + 5 GHz)" for each connected AP with a running radio for [ssid]. */
    private fun broadcasters(devices: JsonNode, ssid: String): List<String> = devices
        .filter { it.path("type").asText() == "uap" && it.path("state").asInt() == 1 }
        .mapNotNull { ap ->
            val bands = ap.path("vap_table")
                .filter { it.path("essid").asText() == ssid && it.path("up").asBoolean(true) }
                .map { band(it.path("radio").asText()) }.distinct().sortedBy { it.toDoubleOrNull() ?: 99.0 }
            if (bands.isEmpty()) null
            else "${ap.path("name").asText(ap.path("mac").asText("AP"))} (${bands.joinToString(" + ")} GHz)"
        }

    private fun band(radio: String) = when (radio) {
        "ng" -> "2.4"
        "na" -> "5"
        "6e" -> "6"
        else -> radio
    }

    private fun clock(t: LocalTime) = t.format(DateTimeFormatter.ofPattern("h:mm a", Locale.US))
}
