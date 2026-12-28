package com.marquis.wifitest.protocol

import org.junit.Test
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse

class WifiSecurityTest {

    private val A = WifiSecurityAnalyzer

    // ---------------------------------------------------------------- mode + PMF detection

    @Test fun detectsWpa2PskNoPmf() {
        val (m, p) = A.detectFromCapabilities("[WPA2-PSK-CCMP][RSN-PSK-CCMP][ESS]")
        assertEquals(SecMode.WPA2_PSK, m)
        assertEquals(Pmf.DISABLED, p)
    }

    @Test fun detectsWpa3SaeRequiredPmf() {
        val (m, p) = A.detectFromCapabilities("[RSN-SAE-CCMP][MFPR][MFPC][ESS]")
        assertEquals(SecMode.WPA3_SAE, m)
        assertEquals(Pmf.REQUIRED, p)
    }

    @Test fun detectsMixedPskSaeCapablePmf() {
        val (m, p) = A.detectFromCapabilities("[RSN-PSK+SAE-CCMP][MFPC][ESS]")
        assertEquals(SecMode.WPA2_WPA3_MIXED, m)
        assertEquals(Pmf.CAPABLE, p)
    }

    @Test fun detectsOpenAndWep() {
        assertEquals(SecMode.OPEN, A.detectFromCapabilities("[ESS]").first)
        assertEquals(SecMode.WEP, A.detectFromCapabilities("[WEP][ESS]").first)
        assertEquals(Pmf.DISABLED, A.detectFromCapabilities("[ESS]").second)
    }

    @Test fun detectsFromNetshText() {
        assertEquals(SecMode.WPA2_PSK, A.detectFromNetsh("WPA2-Personal", "CCMP").first)
        assertEquals(SecMode.WPA3_SAE, A.detectFromNetsh("WPA3-Personal").first)
        assertEquals(SecMode.WPA2_WPA3_MIXED, A.detectFromNetsh("WPA2-Personal/WPA3-Personal").first)
        assertEquals(SecMode.OPEN, A.detectFromNetsh("Open", "None").first)
        assertEquals(Pmf.REQUIRED, A.detectFromNetsh("WPA3-Personal").second)
    }

    // ---------------------------------------------------------------- per-attempt classification

    @Test fun wrongPasswordRejectedInHandshakeIsPass() {
        val (v, _) = A.classify(isControl = false, connected = false, signature = Signature.HANDSHAKE_FAIL, mode = SecMode.WPA2_PSK)
        assertEquals(Verdict.PASS, v)
    }

    @Test fun wrongPasswordThatConnectsIsCriticalFail() {
        val (v, d) = A.classify(isControl = false, connected = true, signature = Signature.CONNECTED, mode = SecMode.WPA2_PSK)
        assertEquals(Verdict.FAIL, v)
        assertTrue(d.contains("CRITICAL"))
    }

    @Test fun controlThatConnectsIsPass() {
        val (v, _) = A.classify(isControl = true, connected = true, signature = Signature.CONNECTED, mode = SecMode.WPA2_PSK)
        assertEquals(Verdict.PASS, v)
    }

    @Test fun controlThatFailsIsFail() {
        val (v, _) = A.classify(isControl = true, connected = false, signature = Signature.HANDSHAKE_FAIL, mode = SecMode.WPA3_SAE)
        assertEquals(Verdict.FAIL, v)
    }

    @Test fun assocRejectOnSaeIsPassButOnWpa2IsWarn() {
        // WPA3-SAE / mixed: a bad SAE commit is refused at auth → association reject is the expected reject.
        assertEquals(Verdict.PASS, A.classify(false, false, Signature.ASSOC_REJECT, SecMode.WPA3_SAE, statusCode = 1).first)
        assertEquals(Verdict.PASS, A.classify(false, false, Signature.ASSOC_REJECT, SecMode.WPA2_WPA3_MIXED).first)
        // Pure WPA2-PSK should fail in the 4-way handshake, not an assoc reject → inconclusive.
        assertEquals(Verdict.WARN, A.classify(false, false, Signature.ASSOC_REJECT, SecMode.WPA2_PSK).first)
    }

    // ---------------------------------------------------------------- signature decoding

    @Test fun decodesWrongKeyFromLogcat() {
        val lines = listOf(
            "wpa_supplicant: wlan0: CTRL-EVENT-SSID-TEMP-DISABLED id=0 ssid=\"LAB\" auth_failures=1 reason=WRONG_KEY",
            "wpa_supplicant: wlan0: pre-shared key may be incorrect",
        )
        val (sig, _, _) = A.signatureOf(connected = false, logLines = lines)
        assertTrue(sig == Signature.WRONG_KEY_DISABLED || sig == Signature.HANDSHAKE_FAIL)
    }

    @Test fun decodesAssocRejectStatusCode() {
        val lines = listOf("wpa_supplicant: wlan0: CTRL-EVENT-ASSOC-REJECT bssid=aa:bb status_code=1")
        val (sig, status, _) = A.signatureOf(false, lines)
        assertEquals(Signature.ASSOC_REJECT, sig)
        assertEquals(1, status)
    }

    @Test fun decodesHandshakeTimeoutReason15() {
        val lines = listOf("wpa_supplicant: wlan0: CTRL-EVENT-DISCONNECTED bssid=aa:bb reason=15")
        val (sig, _, reason) = A.signatureOf(false, lines)
        assertEquals(Signature.HANDSHAKE_FAIL, sig)
        assertEquals(15, reason)
    }

    @Test fun noLogsIsNoAttempt() {
        assertEquals(Signature.NO_ATTEMPT, A.signatureOf(false, emptyList()).first)
    }

    @Test fun connectedShortCircuits() {
        assertEquals(Signature.CONNECTED, A.signatureOf(true, listOf("anything")).first)
    }

    // ---------------------------------------------------------------- lockout

    @Test fun lockoutDetectedFromTempRejectStatus() {
        val attempts = listOf(
            wrong(1, Signature.ASSOC_REJECT, status = 30),
            wrong(2, Signature.ASSOC_REJECT, status = 30),
        )
        val f = A.lockout(attempts)
        assertTrue(f.observed)
        assertEquals("High", f.confidence)
    }

    @Test fun lockoutDetectedWhenApGoesSilent() {
        val attempts = listOf(
            wrong(1, Signature.HANDSHAKE_FAIL),
            wrong(2, Signature.AUTH_TIMEOUT),
            wrong(3, Signature.NO_ATTEMPT),
        )
        val f = A.lockout(attempts)
        assertTrue(f.observed)
    }

    @Test fun noLockoutWhenAllRejectedSame() {
        val attempts = (1..4).map { wrong(it, Signature.HANDSHAKE_FAIL) }
        val f = A.lockout(attempts)
        assertFalse(f.observed)
        assertTrue(f.detail.contains("No lockout"))
    }

    // ---------------------------------------------------------------- end-to-end verdict

    private fun run(mode: SecMode, pmf: Pmf, attempts: List<SecAttempt>) =
        SecRun(runId = "t", platform = "Test", ssid = "LAB", detectedMode = mode, pmf = pmf, attempts = attempts)

    @Test fun healthyWpa2RunPasses() {
        val attempts = listOf(
            wrong(1, Signature.HANDSHAKE_FAIL),
            wrong(2, Signature.HANDSHAKE_FAIL),
            control(3, connected = true),
        )
        val r = A.finalize(run(SecMode.WPA2_PSK, Pmf.DISABLED, attempts), requirePmf = false)
        assertEquals(Verdict.PASS, r.verdict)
        assertTrue(r.attempts.filter { !it.isControl }.all { it.verdict == Verdict.PASS })
    }

    @Test fun wrongPasswordAcceptedFailsWholeRun() {
        val attempts = listOf(
            wrong(1, Signature.CONNECTED, connected = true),
            control(2, connected = true),
        )
        val r = A.finalize(run(SecMode.WPA2_PSK, Pmf.DISABLED, attempts), requirePmf = false)
        assertEquals(Verdict.FAIL, r.verdict)
        assertTrue(r.verdictReason.contains("CRITICAL"))
    }

    @Test fun openNetworkFailsWholeRun() {
        val attempts = listOf(control(1, connected = true))
        val r = A.finalize(run(SecMode.OPEN, Pmf.DISABLED, attempts), requirePmf = false)
        assertEquals(Verdict.FAIL, r.verdict)
        assertTrue(r.verdictReason.contains("OPEN"))
    }

    @Test fun controlFailureFailsWholeRun() {
        val attempts = listOf(
            wrong(1, Signature.HANDSHAKE_FAIL),
            control(2, connected = false, signature = Signature.HANDSHAKE_FAIL),
        )
        val r = A.finalize(run(SecMode.WPA3_SAE, Pmf.REQUIRED, attempts), requirePmf = true)
        assertEquals(Verdict.FAIL, r.verdict)
    }

    @Test fun pmfRequiredButDisabledWarns() {
        val attempts = listOf(
            wrong(1, Signature.HANDSHAKE_FAIL),
            control(2, connected = true),
        )
        val r = A.finalize(run(SecMode.WPA2_PSK, Pmf.DISABLED, attempts), requirePmf = true)
        assertEquals(Verdict.WARN, r.verdict)
        assertTrue(r.verdictReason.contains("PMF"))
    }

    @Test fun configRefusesBlankSsidByDefault() {
        // The default config has no SSID, so the engine must refuse to run (safety: never iterate on an unknown SSID).
        assertTrue(SecConfig().sanitized().targetSsid.isEmpty())
        assertTrue(SecConfig().wrongPasswords.isNotEmpty())
    }

    // ---------------------------------------------------------------- helpers

    private fun wrong(i: Int, sig: Signature, status: Int? = null, connected: Boolean = false, elapsed: Long = 0L) =
        SecAttempt(i, "Wrong #$i", isControl = false, expect = Expect.REJECT, connected = connected, signature = sig,
            statusCode = status, elapsedMs = elapsed)

    private fun control(i: Int, connected: Boolean, signature: Signature = Signature.CONNECTED) =
        SecAttempt(i, "Control (known-good)", isControl = true, expect = Expect.CONNECT, connected = connected, signature = signature)
}
