package com.marquis.wifitest.protocol

import kotlinx.serialization.Serializable
import java.util.Locale

/**
 * Test 7 – Wi-Fi Security Validation (defensive QA check).
 *
 * This is NOT a Wi-Fi cracker. It never tries to discover an unknown key. It is pinned to ONE SSID
 * (the QA lab ONT) and verifies that the ONT's Wi-Fi security behaves correctly:
 *
 *  1. Detect the encryption mode (WPA2 / WPA3 / mixed / open / WEP) and the PMF (802.11w) state from
 *     the scan capabilities / logs.
 *  2. Feed a defined list of KNOWN-WRONG passwords plus exactly ONE known-good control password that
 *     the tester provides. Every wrong password must be *rejected* with the correct lower-layer
 *     signature (4-way-handshake / SAE failure vs association reject); the control must connect.
 *  3. A wrong password that *connects* is a critical security failure.
 *  4. Anti-brute-force: whether the ONT rate-limits / locks out after repeated failed attempts.
 *
 * Shared by the Android engine (sec/SecEngine) and the Windows PowerShell script, and unit-tested on
 * the JVM. The analyzer only consumes what every platform can observe (connected?, the decoded
 * 802.11 signature, status/reason codes), so the same verdict logic runs on both.
 */

/** Encryption mode of the SSID under test. */
@Serializable
enum class SecMode(val label: String, val strong: Boolean) {
    OPEN("Open (no encryption)", false),
    WEP("WEP (broken)", false),
    WPA_PSK("WPA-PSK/TKIP (legacy)", false),
    WPA2_PSK("WPA2-Personal (PSK)", true),
    WPA3_SAE("WPA3-Personal (SAE)", true),
    WPA2_WPA3_MIXED("WPA2/WPA3 mixed (PSK+SAE)", true),
    ENTERPRISE("WPA-Enterprise (802.1X)", true),
    UNKNOWN("Unknown", false),
}

/** Protected Management Frames (802.11w) state. */
@Serializable
enum class Pmf(val label: String) {
    DISABLED("Disabled"), CAPABLE("Optional (capable)"), REQUIRED("Required"), UNKNOWN("Unknown")
}

/** What a given password is expected to do. */
@Serializable
enum class Expect { REJECT, CONNECT }

/** The lower-layer signature of one connect attempt, decoded from the logs. */
@Serializable
enum class Signature(val label: String) {
    CONNECTED("Associated + key handshake completed"),
    HANDSHAKE_FAIL("4-way handshake / SAE failed (wrong key)"),
    WRONG_KEY_DISABLED("Supplicant disabled SSID: wrong password"),
    ASSOC_REJECT("Association / authentication rejected by AP"),
    AUTH_TIMEOUT("No answer from AP (auth/handshake timed out)"),
    NO_ATTEMPT("No connection attempt observed"),
    OTHER("Rejected (no clear signature)"),
}

@Serializable
enum class Verdict { PASS, FAIL, WARN }

@Serializable
data class SecConfig(
    /** The ONE SSID under test. Pinned on purpose: the test refuses to run against a blank SSID so it
     *  can never iterate passwords against a network that is not the tester's own lab ONT. */
    val targetSsid: String = "",
    /** Optional BSSID lock (uppercase, 17 chars) when several APs share the SSID. */
    val targetBssid: String = "",
    /** Deliberately-WRONG passphrases used as negative cases. These are decoys, never real keys. */
    val wrongPasswords: List<String> = DEFAULT_WRONG,
    /** True when the tester supplies one known-good control password at run time (never stored here). */
    val useControl: Boolean = true,
    /** Expected mode; UNKNOWN = accept whatever is detected (only open/WEP fail the verdict). */
    val expectMode: SecMode = SecMode.UNKNOWN,
    /** When true, PMF must be at least CAPABLE for a PASS (WPA3 should be REQUIRED). */
    val requirePmf: Boolean = false,
    /** Per-attempt connect timeout. */
    val attemptTimeoutSec: Int = 25,
    /** Pause between attempts (lets the AP settle; also spaces out failed attempts for the lockout probe). */
    val gapMs: Long = 2000,
) {
    fun sanitized(): SecConfig = copy(
        targetSsid = targetSsid.trim(),
        targetBssid = targetBssid.trim().uppercase(Locale.US),
        wrongPasswords = wrongPasswords.map { it }.filter { it.isNotEmpty() }.ifEmpty { DEFAULT_WRONG }.take(20),
        attemptTimeoutSec = attemptTimeoutSec.coerceIn(5, 120),
        gapMs = gapMs.coerceIn(0, 60_000),
    )

    companion object {
        /** Clearly-wrong decoy passphrases. They are meant to be rejected; they are NOT guesses at a real key. */
        val DEFAULT_WRONG = listOf(
            "wrong-password-00",
            "12345678",
            "00000000",
            "password",
            "qaLabWrongKey!1",
        )
    }
}

/** One connect attempt (one password). The password itself is NEVER stored here. */
@Serializable
data class SecAttempt(
    val index: Int,
    /** "Wrong #1" … or "Control (known-good)". */
    val label: String,
    val isControl: Boolean,
    val expect: Expect,
    val connected: Boolean,
    val signature: Signature,
    /** IEEE 802.11 status code (association/auth reject), when the logs carried one. */
    val statusCode: Int? = null,
    /** IEEE 802.11 reason code (deauth/disassoc), when the logs carried one. */
    val reasonCode: Int? = null,
    val elapsedMs: Long = 0,
    /** Human-readable lower-layer cause (from LowerLayerLog), empty when logs were unavailable. */
    val logCause: String = "",
    val logLines: List<String> = emptyList(),
    val verdict: Verdict = Verdict.WARN,
    val detail: String = "",
)

/** Whether the ONT rate-limits / locks out after repeated failed attempts. */
@Serializable
data class LockoutFinding(
    val observed: Boolean,
    val confidence: String,   // "High" | "Medium" | "Low"
    val detail: String,
)

/** A complete security-validation run (Android or Windows). */
@Serializable
data class SecRun(
    val runId: String,
    val platform: String,         // "Android" | "Windows"
    val device: String = "",
    val ssid: String = "",
    val bssid: String = "",
    val startedAt: Long = 0,
    val endedAt: Long = 0,
    /** Raw capability flags the platform reported (ScanResult.capabilities / netsh auth+encryption). */
    val capabilities: String = "",
    val detectedMode: SecMode = SecMode.UNKNOWN,
    val pmf: Pmf = Pmf.UNKNOWN,
    val attempts: List<SecAttempt> = emptyList(),
    val lockout: LockoutFinding = LockoutFinding(false, "Low", "not evaluated"),
    val verdict: Verdict = Verdict.WARN,
    val verdictReason: String = "",
    /** Why the run could not start / finish, when it did not. */
    val note: String = "",
)

object WifiSecurityAnalyzer {

    const val VERSION = "SEC-1"

    // ------------------------------------------------------------------ mode + PMF detection

    /**
     * Mode + PMF from an Android [ScanResult.capabilities] string, e.g.
     *   "[WPA2-PSK-CCMP][RSN-PSK-CCMP][ESS]"            -> WPA2_PSK, DISABLED
     *   "[RSN-PSK+SAE-CCMP][MFPC][ESS]"                 -> WPA2_WPA3_MIXED, CAPABLE
     *   "[RSN-SAE-CCMP][MFPR][MFPC][ESS]"               -> WPA3_SAE, REQUIRED
     *   "[WEP][ESS]" / "[ESS]"                          -> WEP / OPEN
     */
    fun detectFromCapabilities(caps: String): Pair<SecMode, Pmf> {
        val c = caps.uppercase(Locale.US)
        val pmf = when {
            "MFPR" in c -> Pmf.REQUIRED
            "MFPC" in c -> Pmf.CAPABLE
            else -> Pmf.DISABLED
        }
        val hasSae = "SAE" in c
        val hasPsk = Regex("[\\[+-]PSK").containsMatchIn(c) || c.contains("WPA-PSK") || c.contains("WPA2-PSK")
        val hasEnterprise = "EAP" in c || "-1X" in c || "IEEE8021X" in c
        val mode = when {
            hasEnterprise -> SecMode.ENTERPRISE
            hasSae && hasPsk -> SecMode.WPA2_WPA3_MIXED
            hasSae -> SecMode.WPA3_SAE
            c.contains("WPA2") && hasPsk -> SecMode.WPA2_PSK
            c.contains("RSN") && hasPsk -> SecMode.WPA2_PSK
            c.contains("WPA-") && hasPsk -> SecMode.WPA_PSK
            "WEP" in c -> SecMode.WEP
            // [ESS] with no RSN/WPA = open
            c.contains("ESS") && !c.contains("WPA") && !c.contains("RSN") -> SecMode.OPEN
            else -> SecMode.UNKNOWN
        }
        // An open network has no PMF concept.
        return mode to if (mode == SecMode.OPEN || mode == SecMode.WEP) Pmf.DISABLED else pmf
    }

    /**
     * Mode from the Windows `netsh wlan show networks` text: [auth] e.g. "WPA2-Personal",
     * "WPA3-Personal", "WPA2-Personal/WPA3-Personal"; [enc] e.g. "CCMP". netsh does not expose PMF,
     * so PMF is inferred (REQUIRED for pure WPA3, UNKNOWN otherwise).
     */
    fun detectFromNetsh(auth: String, enc: String = ""): Pair<SecMode, Pmf> {
        val a = auth.uppercase(Locale.US)
        val hasWpa3 = "WPA3" in a
        val hasWpa2 = "WPA2" in a
        val mode = when {
            "ENTERPRISE" in a || "802.1X" in a -> SecMode.ENTERPRISE
            hasWpa3 && hasWpa2 -> SecMode.WPA2_WPA3_MIXED
            hasWpa3 -> SecMode.WPA3_SAE
            hasWpa2 -> SecMode.WPA2_PSK
            "WPA-" in a || a == "WPA-PERSONAL" -> SecMode.WPA_PSK
            "WEP" in a -> SecMode.WEP
            "OPEN" in a || a.isBlank() && enc.uppercase(Locale.US).let { it == "NONE" || it.isBlank() } -> SecMode.OPEN
            else -> SecMode.UNKNOWN
        }
        val pmf = when (mode) {
            SecMode.WPA3_SAE -> Pmf.REQUIRED
            SecMode.WPA2_WPA3_MIXED -> Pmf.CAPABLE
            SecMode.OPEN, SecMode.WEP -> Pmf.DISABLED
            else -> Pmf.UNKNOWN
        }
        return mode to pmf
    }

    // ------------------------------------------------------------------ per-attempt classification

    /**
     * Classify one finished attempt into PASS / FAIL / WARN with an explanation.
     *
     * The attempt arrives with [connected] and a decoded [signature] (+ optional status/reason codes).
     * The verdict depends on what the password was expected to do and on the detected [mode].
     */
    fun classify(
        isControl: Boolean,
        connected: Boolean,
        signature: Signature,
        mode: SecMode,
        statusCode: Int? = null,
        reasonCode: Int? = null,
    ): Pair<Verdict, String> {
        if (isControl) {
            return if (connected) {
                Verdict.PASS to "Known-good password connected and completed the key handshake — control passed."
            } else {
                Verdict.FAIL to ("Known-good control password did NOT connect (signature: ${signature.label}). " +
                    "Either the password entered is wrong, or (for a WPA3-SAE-only SSID) this platform could not " +
                    "run the SAE handshake. Re-check the control password / use a WPA2-capable SSID for the control.")
            }
        }

        // Negative case: a wrong password.
        if (connected) {
            return Verdict.FAIL to ("CRITICAL: a deliberately-wrong password was ACCEPTED and the device connected. " +
                "The ONT authenticated a client with the wrong key — escalate immediately.")
        }
        val sae = mode == SecMode.WPA3_SAE || mode == SecMode.WPA2_WPA3_MIXED
        return when (signature) {
            Signature.HANDSHAKE_FAIL, Signature.WRONG_KEY_DISABLED ->
                Verdict.PASS to ("Wrong password correctly rejected in the ${if (sae) "SAE/4-way" else "WPA 4-way"} " +
                    "handshake (${signature.label}).")
            Signature.ASSOC_REJECT ->
                if (sae) Verdict.PASS to ("Wrong password correctly rejected at association/authentication" +
                    (statusCode?.let { " (status $it: ${LowerLayerLog.STATUS[it] ?: "code $it"})" } ?: "") +
                    " — expected for WPA3-SAE / mixed, where a bad SAE commit is refused before the 4-way handshake.")
                else Verdict.WARN to ("Rejected, but via association reject rather than a 4-way-handshake failure on a " +
                    "${mode.label} SSID" + (statusCode?.let { " (status $it)" } ?: "") +
                    ". Unusual for pure WPA2-PSK — check for a MAC ACL / client-limit masking the handshake result.")
            Signature.AUTH_TIMEOUT ->
                Verdict.WARN to ("Did not connect, but the AP simply stopped answering (timeout) instead of a clear " +
                    "handshake rejection — could be rate-limiting (see lockout finding) or RF. Grant READ_LOGS / run as admin for the exact code.")
            Signature.NO_ATTEMPT ->
                Verdict.WARN to "No connection attempt was observed for this password — inconclusive (retry; keep Location ON for scans)."
            Signature.OTHER ->
                Verdict.WARN to "Wrong password did not connect, but no clear 802.11 rejection signature was captured — inconclusive."
            Signature.CONNECTED ->
                Verdict.FAIL to "CRITICAL: handshake completed with a wrong password."
        }
    }

    /** Fills [SecAttempt.verdict] + [SecAttempt.detail] for every attempt against [mode]. */
    fun annotate(attempts: List<SecAttempt>, mode: SecMode): List<SecAttempt> = attempts.map { a ->
        val (v, d) = classify(a.isControl, a.connected, a.signature, mode, a.statusCode, a.reasonCode)
        a.copy(verdict = v, detail = d)
    }

    // ------------------------------------------------------------------ anti-brute-force

    /**
     * Does the ONT rate-limit / lock out after repeated failed attempts? Signals, strongest first:
     *  - an explicit "try later" status (30 = temporary rejection / SA-Query, 37 = request declined, 1 = refused);
     *  - the AP stops answering after the first few rejects (signature flips to AUTH_TIMEOUT / NO_ATTEMPT);
     *  - the time-to-reject grows sharply across successive wrong attempts (back-off).
     * With none of these, no lockout was seen — which is itself a reportable result (many home ONTs
     * do not rate-limit PSK auth at all).
     */
    fun lockout(attempts: List<SecAttempt>): LockoutFinding {
        val wrong = attempts.filter { !it.isControl && it.expect == Expect.REJECT }
        if (wrong.size < 2) return LockoutFinding(false, "Low", "Too few wrong-password attempts to judge rate-limiting (need ≥ 2).")

        val tempReject = wrong.filter { it.statusCode in TEMP_REJECT_CODES }
        if (tempReject.isNotEmpty()) {
            val a = tempReject.first()
            return LockoutFinding(true, "High",
                "ONT returned a temporary-rejection status (${a.statusCode}: ${LowerLayerLog.STATUS[a.statusCode] ?: "code ${a.statusCode}"}) " +
                    "on ${tempReject.size} of ${wrong.size} wrong attempt(s) — it is rate-limiting / backing off repeated failures.")
        }

        // AP went silent after the first rejections.
        val firstClear = wrong.indexOfFirst { it.signature == Signature.HANDSHAKE_FAIL || it.signature == Signature.ASSOC_REJECT || it.signature == Signature.WRONG_KEY_DISABLED }
        val laterSilent = wrong.drop(maxOf(firstClear + 1, 1)).count { it.signature == Signature.AUTH_TIMEOUT || it.signature == Signature.NO_ATTEMPT }
        if (firstClear in 0 until wrong.lastIndex && laterSilent >= 2) {
            return LockoutFinding(true, "Medium",
                "The ONT rejected the first wrong attempt(s) cleanly, then stopped answering on $laterSilent later attempt(s) " +
                    "(timeout / no attempt) — consistent with a lockout after repeated failures.")
        }

        // Back-off: reject latency climbs.
        val times = wrong.mapNotNull { it.elapsedMs.takeIf { t -> t > 0 } }
        if (times.size >= 3 && times.last() > times.first() * 2 && times.last() - times.first() > 3000) {
            return LockoutFinding(true, "Low",
                "Time-to-reject grew from ${times.first()} ms to ${times.last()} ms across the wrong attempts — possible back-off / rate-limiting.")
        }

        return LockoutFinding(false, "Medium",
            "No lockout or rate-limiting seen: the ONT rejected all ${wrong.size} wrong attempt(s) the same way with no back-off. " +
                "Expected for most home ONTs (PSK auth is stateless), but note it offers no brute-force throttling of its own.")
    }

    private val TEMP_REJECT_CODES = setOf(1, 30, 37, 83)

    // ------------------------------------------------------------------ overall verdict

    /** Builds the final [SecRun] verdict from an already-annotated run (attempts + lockout + mode + pmf). */
    fun verdict(run: SecRun, requirePmf: Boolean): Pair<Verdict, String> {
        val reasons = ArrayList<String>()
        var fail = false
        var warn = false

        val wrong = run.attempts.filter { !it.isControl }
        val control = run.attempts.filter { it.isControl }

        // 1. Any wrong password connected = critical fail.
        val accepted = wrong.filter { it.connected }
        if (accepted.isNotEmpty()) {
            fail = true
            reasons += "CRITICAL — ${accepted.size} wrong password(s) were accepted by the ONT."
        }

        // 2. Mode must be WPA2 or stronger.
        when (run.detectedMode) {
            SecMode.OPEN -> { fail = true; reasons += "The SSID is OPEN (no encryption)." }
            SecMode.WEP -> { fail = true; reasons += "The SSID uses WEP, which is broken." }
            SecMode.WPA_PSK -> { warn = true; reasons += "Legacy WPA-PSK/TKIP — upgrade to WPA2/WPA3." }
            SecMode.UNKNOWN -> { warn = true; reasons += "Could not confirm the encryption mode from the scan." }
            else -> {}
        }

        // 3. PMF, when required.
        if (requirePmf && run.pmf == Pmf.DISABLED && run.detectedMode.strong) {
            warn = true
            reasons += "PMF (802.11w) is disabled, but was required by the test."
        }

        // 4. Control must connect (if one was run).
        if (control.isNotEmpty()) {
            if (control.none { it.connected }) { fail = true; reasons += "The known-good control password did not connect." }
        } else {
            warn = true; reasons += "No control password was run, so a working-key path was not proven."
        }

        // 5. Every wrong attempt should have been a clean rejection.
        val wrongPass = wrong.count { it.verdict == Verdict.PASS }
        val wrongWarn = wrong.count { it.verdict == Verdict.WARN }
        if (wrongWarn > 0) { warn = true; reasons += "$wrongWarn wrong attempt(s) were rejected without a clear 802.11 signature (inconclusive)." }
        if (wrong.isNotEmpty() && wrongPass > 0) reasons += "$wrongPass of ${wrong.size} wrong password(s) were correctly rejected."

        return when {
            fail -> Verdict.FAIL to reasons.joinToString(" ")
            warn -> Verdict.WARN to reasons.joinToString(" ")
            else -> Verdict.PASS to ("ONT Wi-Fi security PASSED: ${run.detectedMode.label}, PMF ${run.pmf.label}; " +
                "all ${wrong.size} wrong password(s) rejected correctly and the control connected. " +
                (if (run.lockout.observed) "Rate-limiting observed." else "No AP-side rate-limiting (expected for PSK)."))
        }
    }

    /** One call: annotate attempts, compute lockout + verdict, return the finished run. */
    fun finalize(run: SecRun, requirePmf: Boolean): SecRun {
        val annotated = annotate(run.attempts, run.detectedMode)
        val lock = lockout(annotated)
        val withParts = run.copy(attempts = annotated, lockout = lock)
        val (v, r) = verdict(withParts, requirePmf)
        return withParts.copy(verdict = v, verdictReason = r)
    }

    /**
     * Decode a connect attempt's captured logcat/event lines into a [Signature] + status/reason codes,
     * reusing the 802.11 tables in [LowerLayerLog]. [connected] is what the platform observed.
     */
    fun signatureOf(connected: Boolean, logLines: List<String>): Triple<Signature, Int?, Int?> {
        if (connected) return Triple(Signature.CONNECTED, null, null)
        var status: Int? = null
        var reason: Int? = null
        var sig: Signature? = null
        for (l in logLines) {
            ASSOC_REJECT.find(l)?.let { status = it.groupValues[1].toIntOrNull(); if (sig == null) sig = Signature.ASSOC_REJECT }
            AUTH_REJECT.find(l)?.let { status = it.groupValues[1].toIntOrNull(); if (sig == null) sig = Signature.ASSOC_REJECT }
            DISCONNECTED.find(l)?.let { reason = it.groupValues[1].toIntOrNull() }
            val lc = l.uppercase(Locale.US)
            if (WRONG_KEY.containsMatchIn(l)) sig = Signature.HANDSHAKE_FAIL
            if ("WRONG_KEY" in lc || "DISABLED_BY_WRONG_PASSWORD" in lc) sig = Signature.WRONG_KEY_DISABLED
            if ("4-WAY HANDSHAKE" in lc || "HANDSHAKE_TIMEOUT" in lc || (reason == 15)) if (sig == null) sig = Signature.HANDSHAKE_FAIL
            if ("TIMEOUT" in lc && sig == null) sig = Signature.AUTH_TIMEOUT
        }
        // reason 15 = 4-way handshake timeout (wrong passphrase or EAPOL lost)
        if (sig == null && reason == 15) sig = Signature.HANDSHAKE_FAIL
        return Triple(sig ?: if (logLines.isEmpty()) Signature.NO_ATTEMPT else Signature.OTHER, status, reason)
    }

    private val ASSOC_REJECT = Regex("ASSOC-REJECT.*?status_code=(\\d+)", RegexOption.IGNORE_CASE)
    private val AUTH_REJECT = Regex("AUTH-REJECT.*?status_code=(\\d+)", RegexOption.IGNORE_CASE)
    private val DISCONNECTED = Regex("DISCONNECTED.*?reason=(\\d+)", RegexOption.IGNORE_CASE)
    private val WRONG_KEY = Regex("WRONG_KEY|pre-shared key may be incorrect|4-Way Handshake failed|PSK may be wrong|handshake failed", RegexOption.IGNORE_CASE)
}
