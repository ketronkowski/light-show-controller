package com.ketronkowski.xlights.preshow

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mockito.kotlin.mock
import java.time.LocalTime

class GuestWifiCheckerTest {

    private val checker = GuestWifiChecker(mock(), PreShowProperties(wifi = PreShowProperties.GuestWifi(ssid = "TF Lights Free WiFi")))

    private fun wlans(enabled: Boolean = true) =
        json("""[{"name":"Tronkowski","enabled":true},{"name":"TF Lights Free WiFi","enabled":$enabled,"networkconf_id":"n5"}]""")

    private fun networks(enabled: Boolean = true) = json("""[{"_id":"n5","name":"Free Wifi","enabled":$enabled}]""")

    private fun devices(onAir: Boolean) = json(
        """[{"type":"uap","state":1,"name":"AP - Frontyard","vap_table":[
             {"essid":"Tronkowski","radio":"na","up":true}
             ${if (onAir) """,{"essid":"TF Lights Free WiFi","radio":"na","up":true},{"essid":"TF Lights Free WiFi","radio":"ng","up":true},
                {"essid":"TF Lights Free WiFi","radio":"ng","up":true}""" else ""}]},
            {"type":"usw","state":1,"name":"Switch"}]"""
    )

    @Test
    fun `on air during show hours passes and names the AP and bands`() {
        val r = checker.evaluate(wlans(), networks(), devices(true), LocalTime.of(16, 45))
        assertEquals(listOf(Outcome.PASS, Outcome.PASS), r.map { it.outcome })
        assertEquals("on air from AP - Frontyard (2.4 + 5 GHz)", r[1].message)
        assertEquals("on in UniFi, network \"Free Wifi\" on", r[0].message)
    }

    @Test
    fun `not on air during show hours warns`() {
        val r = checker.evaluate(wlans(), networks(), devices(false), LocalTime.of(16, 45))
        assertEquals(Outcome.WARN, r[1].outcome)
        assertTrue(r[1].message.contains("4:30 PM to 10:30 PM"))
    }

    @Test
    fun `off before show hours passes, on air before show hours warns that the schedule is not applied`() {
        assertEquals("off until 4:30 PM, as scheduled",
            checker.evaluate(wlans(), networks(), devices(false), LocalTime.of(14, 0))[1].message)
        val early = checker.evaluate(wlans(), networks(), devices(true), LocalTime.of(14, 0))[1]
        assertEquals(Outcome.WARN, early.outcome)
        assertTrue(early.message.contains("isn't being applied"))
    }

    @Test
    fun `SSID or its network switched off warns, missing SSID warns`() {
        assertEquals(Outcome.WARN, checker.evaluate(wlans(false), networks(), devices(false), LocalTime.of(17, 0))[0].outcome)
        assertTrue(checker.evaluate(wlans(), networks(false), devices(true), LocalTime.of(17, 0))[0].message.contains("no address"))
        val none = checker.evaluate(json("[]"), networks(), devices(true), LocalTime.of(17, 0))
        assertEquals(1, none.size)
        assertEquals(Outcome.WARN, none[0].outcome)
    }

    @Test
    fun `not configured gives no results`() {
        val off = GuestWifiChecker(mock(), PreShowProperties())
        assertEquals(emptyList<CheckResult>(), off.check(ctx()))
    }
}
