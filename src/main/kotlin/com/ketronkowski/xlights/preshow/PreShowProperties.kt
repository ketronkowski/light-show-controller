package com.ketronkowski.xlights.preshow

import org.springframework.boot.context.properties.ConfigurationProperties
import java.time.LocalDate
import java.time.LocalTime

/**
 * Settings for the daily pre-show check. Everything site-specific (hosts, entity ids,
 * URLs, addresses) comes from the deployment, never from this repo.
 */
@ConfigurationProperties("preshow")
data class PreShowProperties(
    /** Scheduled runs only happen when true. Manual runs from the UI or API always work. */
    val enabled: Boolean = false,
    val zone: String = "America/New_York",
    /** First and last show night (inclusive). Scheduled runs are skipped outside it. */
    val seasonStart: LocalDate? = null,
    val seasonEnd: LocalDate? = null,
    /**
     * First real show night, when it differs from [seasonStart] (dry runs before it).
     * Before this date a missing show playlist in FPP's schedule is a warning, not a blocker.
     */
    val firstShowNight: LocalDate? = null,
    /** When the show starts each night; used to check FPP's schedule. */
    val showStart: LocalTime = LocalTime.of(17, 0),
    val passes: List<PassSchedule> = listOf(
        PassSchedule("early", "0 0 14 * * *"),
        PassSchedule("recheck", "0 15 16 * * *"),
        PassSchedule("final", "0 50 16 * * *", pushAlways = true, emailAlways = true),
        PassSchedule("last-look", "0 58 16 * * *"),
    ),
    val wled: WledChecks = WledChecks(),
    val fpp: FppChecks = FppChecks(),
    val ha: HomeAssistant = HomeAssistant(),
    val web: List<WebCheck> = emptyList(),
    val email: Email = Email(),
    val lights: LightTest = LightTest(),
    val jukebox: JukeboxTest = JukeboxTest(),
    val lipSync: LipSync = LipSync(),
    val wifi: GuestWifi = GuestWifi(),
    /** Run files older than this many days are deleted. */
    val keepDays: Long = 60,
    /**
     * A scheduled pass that finds another run still going waits up to this long for it to
     * finish, then runs once; 0 = skip at once. Kept short so a late pass can't drift into
     * the next one (the 4:30 camera pass can run to about 4:38, the jukebox pass is at 4:38).
     */
    val busyWaitSeconds: Long = 120,
) {
    data class PassSchedule(
        val name: String,
        /** Spring cron (second minute hour day month weekday) in [zone]. */
        val cron: String,
        /** Push after every run of this pass; otherwise only when something failed or warned. */
        val pushAlways: Boolean = false,
        /** Email after every run of this pass; otherwise only when something failed. */
        val emailAlways: Boolean = false,
        /**
         * Only these layers run in this pass (e.g. ["Lights"] for the camera light test).
         * Empty = every layer, with the light test reporting its latest result instead of lighting.
         */
        val layers: List<String> = emptyList(),
    )

    data class WledChecks(
        val expectedFirmware: String = "16.0.1",
        /** Boot preset every show board should sit on before the show ("Black"). 0 = don't check. */
        val expectedPreset: Int = 1,
        val minFreeHeapBytes: Int = 30_000,
        val minWifiRssi: Int = -75,
        /** Tries per board before it counts as not answering. */
        val attempts: Int = 3,
        val retryDelaySeconds: Long = 5,
        /** xLights controllers to leave out (not in the show). */
        val ignore: List<String> = emptyList(),
    )

    data class FppChecks(
        /** FPP address. Blank = take it from the xLights layout. */
        val host: String = "",
        /** Playlists that must be scheduled to be running at show start. */
        val showPlaylists: List<String> = listOf("Remote"),
        /** Playlists whose files must all be present. */
        val validatePlaylists: List<String> = listOf("Remote", "Background"),
        /** Expected audio volume, or null to skip. */
        val expectedVolume: Int? = null,
        val maxCpuTempC: Double = 75.0,
        val minMediaFreePercent: Double = 15.0,
        val maxClockDriftSeconds: Long = 5,
    )

    data class HomeAssistant(
        /** e.g. http://ha.example:8123. Blank = power checks and pushes are skipped. */
        val url: String = "",
        val token: String = "",
        /** notify service for the push, e.g. mobile_app_pixel_10_pro_xl */
        val notifyService: String = "",
        val voltageEntity: String = "",
        val currentEntity: String = "",
        /** Power sensor in watts, used for the standby check when there is no current sensor (A = W / 120 V). */
        val powerEntity: String = "",
        /** The show circuit's own relay (e.g. the Shelly switch). Off = no power to the show. */
        val circuitSwitchEntity: String = "",
        val minVoltage: Double = 110.0,
        /** Highest believable standby current with the show black, in amps. 0 = skip. */
        val maxStandbyAmps: Double = 0.0,
        /** Label → switch entity id for the smart plugs feeding show boards. */
        val plugs: Map<String, String> = emptyMap(),
        /** Plug label → the xLights controllers it powers, when they differ from the label (e.g. Octa5-8). */
        val plugBoards: Map<String, List<String>> = emptyMap(),
        /** Plug label → its power sensor in watts, for plugs that measure power. */
        val plugPower: Map<String, String> = emptyMap(),
        /**
         * Label → switch entity id for things the Show Control page may turn on and off
         * (e.g. "Road speakers"). Only these entities can be switched from the app.
         */
        val switches: Map<String, String> = emptyMap(),
        /** input_boolean that turns scheduled runs off (kill switch). Blank = no toggle. */
        val enabledEntity: String = "",
        /** Sensor the app writes its latest result to, for dashboards and the "did not run" backstop. */
        val statusEntity: String = "sensor.preshow_status",
        /** Link put on the push so a tap opens the report. */
        val reportUrl: String = "",
        /** binary_sensor that is on while the iPhone camera feed is live (MediaMTX path ready). Blank = skip. */
        val phoneFeedEntity: String = "",
        /** sensor naming the input the stream is using now ("phone", or a fallback camera). */
        val feedSourceEntity: String = "",
        /** Value of [feedSourceEntity] that means the iPhone. */
        val phoneSourceName: String = "phone",
        /** binary_sensor that is on while the stream has working audio (live-01 status audio_ok). Blank = skip. */
        val streamAudioEntity: String = "",
        /** sensor with the stream's recent audio peak in dBFS (live-01 status audio_peak_db), shown in the report. */
        val streamAudioPeakEntity: String = "",
        /** sensor with the live stream's viewer count (live-01 status viewers), shown on Show Control. Blank = skip. */
        val streamViewersEntity: String = "",
        /** sensor with live-01's upload in Mbit/s (live-01 status upload_mbps), shown on Show Control. Blank = skip. */
        val streamUploadEntity: String = "",
    )

    /**
     * Camera light test: FPP's test mode lights one xLights model at a time and the
     * UniFi Protect camera checks that it lit. Blank camera settings = the test is off.
     */
    data class LightTest(
        /** UniFi console base URL, e.g. https://192.168.1.1. */
        val protectUrl: String = "",
        /** UniFi Protect integration API key (X-API-KEY). */
        val protectApiKey: String = "",
        /** Protect camera id of the camera that watches the show. */
        val cameraId: String = "",
        /** Accept the console's self-signed certificate. */
        val insecureTls: Boolean = true,
        /** Test color for every model, #RRGGBB. Dim enough to be easy on the power supplies. */
        val color: String = "#808080",
        /** Wait after lighting a model before taking the picture. */
        val settleMs: Long = 900,
        /** Take a dark (all-off) picture after this many models. */
        val darkEvery: Int = 8,
        /** Pictures are shrunk to this width for analysis (3840 / 4 = 960). */
        val analysisWidth: Int = 960,
        /** Brightness gain (0-255) that counts as "this pixel lit up". */
        val maskThreshold: Double = 18.0,
        /** A model smaller than this many clean analysis pixels counts as not in the camera's view. */
        val minMaskPixels: Int = 30,
        /** Bright specks smaller than this many connected pixels are ignored. */
        val minComponentPixels: Int = 3,
        /** Below this share of the night's typical brightness gain, a model is OFF. */
        val offRatio: Double = 0.15,
        /** Below this share (or under 60% of its usual lit area), a model is DIM / partly out. */
        val dimRatio: Double = 0.5,
        /** Model names to leave out of the test. */
        val ignoreModels: List<String> = emptyList(),
        /**
         * Models that may hide behind other props (names, `*` wildcards, e.g. `PeaceStake-*`).
         * One not seen is a note, not a failure; only their whole port going dark fails.
         */
        val softModels: List<String> = emptyList(),
        /** The light test never lights anything from this time until [quietEnd] on show nights. */
        val quietStart: java.time.LocalTime? = null,
        val quietEnd: java.time.LocalTime = java.time.LocalTime.of(22, 30),
        /** The daily result is reused by later passes for this many hours. */
        val resultMaxAgeHours: Long = 3,
        /** After switching boards on (their power supplies come up with them), wait this long before lighting. */
        val powerOnWaitMs: Long = 5000,
        /**
         * FPP's schedule keeps the boards on from [boardsOnFrom] to [boardsOnUntil]. Inside that window
         * a board the test switched on is left on afterwards, so the test never undoes the schedule.
         */
        val boardsOnFrom: java.time.LocalTime = java.time.LocalTime.of(16, 0),
        val boardsOnUntil: java.time.LocalTime = java.time.LocalTime.of(22, 15),
        /** Second opinion from the show circuit's power meter, for models the camera grades OFF. */
        val power: PowerCheck = PowerCheck(),
    ) {
        val configured: Boolean get() = protectUrl.isNotBlank() && protectApiKey.isNotBlank() && cameraId.isNotBlank()
    }

    /**
     * Power recheck: after the camera sweep, each model the camera graded OFF (and each model
     * not in its view) is lit alone again, at the same test color, while the show circuit's
     * Shelly is read directly. A clear jump in watts means it lit and the camera missed it.
     * Blank [shellyUrl] = off; the test is camera-only, as before.
     */
    data class PowerCheck(
        /** Shelly Gen2+ base URL, e.g. http://192.168.1.41 (reads /rpc/Switch.GetStatus?id=0, field apower). */
        val shellyUrl: String = "",
        /** Which Shelly switch channel carries the show. */
        val switchId: Int = 0,
        /** Read the meter this often while sampling. The Shelly refreshes about once a second. */
        val sampleMs: Long = 500,
        /** Dark time sampled before the first model and between models (the baseline). */
        val darkMs: Long = 2000,
        /** Black data sent this long before the first baseline, so every board's pixel supplies are up and steady. */
        val warmupMs: Long = 6000,
        /**
         * How long each model stays lit. The Shelly's reading lags 1-2 s behind a change (seen on
         * 2026-12-03), so the first [settleMs] of it is skipped and only the rest is sampled.
         */
        val holdMs: Long = 4000,
        val settleMs: Long = 2000,
        /** After going dark, skip this long (the reading still shows the lit model) before the baseline. */
        val darkSettleMs: Long = 2000,
        /** Without a learned value, a jump of at least this many watts means "lit". Smaller learned jumps are too small to judge. */
        val minWatts: Double = 3.0,
        /** At or above this share of the model's usual jump, it lit. */
        val litRatio: Double = 0.5,
        /** Below this share it drew nothing; in between it's partly lit. */
        val noneRatio: Double = 0.15,
        /** If the dark baseline moves more than this between before and after, the result is "unsure". */
        val maxDriftWatts: Double = 3.0,
        /** Also recheck models the camera can't see at all (their only real check). */
        val includeNotInView: Boolean = true,
        /** With more models OFF than this, something bigger is down: recheck only the first model on each dark port. */
        val maxModels: Int = 15,
        /**
         * Models (names, `*` wildcards, e.g. `Flood*`) that draw too little at the test color for the
         * meter to see. Their power recheck and power calibration light them at [brightColor] instead,
         * for [holdMs] only. The camera sweep always uses the normal test color.
         */
        val brightModels: List<String> = emptyList(),
        val brightColor: String = "#FFFFFF",
        /**
         * Port check: models (name patterns, e.g. `Flood*`) too small to measure one by one. Every
         * board port holding them is lit as one group at [brightColor] after the camera pass; a port
         * that adds less than [portMinWatts] is reported dark (fuse, power or data). Measured
         * 2026-12-03: 3 floods +7.6 W, 4 floods +9.1 W at full white, baseline noise about 1.5 W.
         */
        val portModels: List<String> = emptyList(),
        val portMinWatts: Double = 4.0,
    ) {
        val configured: Boolean get() = shellyUrl.isNotBlank()
    }

    /**
     * Jukebox interrupt test: with the Remote Falcon plugin's "Interrupt Schedule" on, a
     * request must cut into Background at once, a second request must wait for the first,
     * and Background must resume where it paused. Runs in a pass that asks for "Jukebox".
     */
    data class JukeboxTest(
        /** Remote Falcon plugins API, e.g. https://plugins.rf.tronkowski.org. */
        val pluginsUrl: String = "",
        /** The show token the FPP plugin uses (header `remotetoken`). */
        val showToken: String = "",
        /** A short sequence in FPP's Remote playlist, hidden from viewers in Remote Falcon. */
        val testSequence: String = "Althea Test",
        val backgroundPlaylist: String = "Background",
        val remotePlaylist: String = "Remote",
        /** A request must take over within this many seconds (the plugin polls about every 2 s). */
        val cutInSeconds: Int = 10,
        /** Mute FPP during the test, so nothing plays on FM or the road speakers before the show. */
        val mute: Boolean = true,
        /** Longest a test request may play before the test gives up. */
        val maxSongSeconds: Int = 60,
        /** The daily result is reused by later passes for this many hours. */
        val resultMaxAgeHours: Long = 3,
        /** Scheduled runs start no later than this many minutes before show start (cleanup stops FPP). */
        val latestStartMinutes: Long = 10,
    ) {
        val configured: Boolean get() = pluginsUrl.isNotBlank() && showToken.isNotBlank()
    }

    /** Stream lip sync, measured outside the app (click track on FPP, recording of the stream) and posted here. */
    data class LipSync(
        /** Audio minus video beyond this many ms (either way) is a warning. */
        val warnMs: Double = 100.0,
        /** Fewer clicks paired than this and the measurement is a warning (not trustworthy). */
        val minPairs: Int = 4,
        /** The posted result counts in passes for this many hours. */
        val resultMaxAgeHours: Long = 3,
    )

    data class WebCheck(
        val name: String,
        val url: String,
        /** true = a failure is a show blocker; false = warning. */
        val blocker: Boolean = false,
        /** Text the page must contain, if any. */
        val contains: String = "",
        val minCertDays: Long = 14,
    )

    data class Email(
        val to: String = "",
        val from: String = "",
        val host: String = "smtp.gmail.com",
        val port: Int = 587,
        val username: String = "",
        val password: String = "",
    ) {
        val configured: Boolean get() = to.isNotBlank() && from.isNotBlank() && password.isNotBlank()
    }

    /**
     * Viewer WiFi: the open guest network out front should broadcast during show hours and
     * be off the rest of the day. Read from the UniFi console with the same key as the
     * camera (an integration key works for the Network app too). Problems are warnings:
     * the show runs without it. Blank [ssid] = the check is off.
     */
    data class GuestWifi(
        /** SSID to look for, e.g. "TF Lights Free WiFi". */
        val ssid: String = "",
        /** UniFi console base URL. Blank = [LightTest.protectUrl]. */
        val consoleUrl: String = "",
        /** UniFi API key (X-API-KEY). Blank = [LightTest.protectApiKey]. */
        val apiKey: String = "",
        /** UniFi site name in the console API. */
        val site: String = "default",
        /** The SSID's broadcast schedule in UniFi: on from [onFrom] until [onUntil], every day. */
        val onFrom: LocalTime = LocalTime.of(16, 30),
        val onUntil: LocalTime = LocalTime.of(22, 30),
        /** Accept the console's self-signed certificate. */
        val insecureTls: Boolean = true,
    )
}
