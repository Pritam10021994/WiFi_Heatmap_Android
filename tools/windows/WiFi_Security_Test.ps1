<#
.SYNOPSIS
    Test 7 for a Windows laptop: Wi-Fi Security Validation against ONE lab ONT SSID.

    DEFENSIVE QA CHECK — NOT a Wi-Fi cracker. It never searches for an unknown key. It is pinned to the
    one SSID you name, feeds a defined list of KNOWN-WRONG passwords plus the one known-good control
    password you type at run time, and verifies:
      * the SSID's encryption mode (WPA2 / WPA3 / mixed / open / WEP) from the radio,
      * every wrong password is REJECTED with the correct signature (handshake failure vs association reject),
      * the known-good control password connects,
      * whether the ONT rate-limits / locks out after repeated failed attempts.

    The control password lives only in memory for the run: it is NEVER written to the profile files on
    disk after use, the JSON, the HTML report or the console. Temporary WLAN profiles are deleted again.

.DESCRIPTION
    Mirrors the Android app's "Test 7 · WiFi security validation" and shares the same PASS/FAIL logic
    (protocol/WifiSecurity.kt → WifiSecurityAnalyzer). Run as Administrator (adding/removing WLAN
    profiles and connecting needs it). Easiest: double-click Run_WiFi_Security_Test.bat.

.EXAMPLE
    .\WiFi_Security_Test.ps1 -Ssid "QA_LAB_ONT_5G"
.EXAMPLE
    .\WiFi_Security_Test.ps1 -Ssid "QA_LAB_ONT_5G" -RequirePmf -AttemptTimeoutSec 30
.EXAMPLE
    .\WiFi_Security_Test.ps1 -Demo        # sample report, touches no Wi-Fi
#>
[CmdletBinding()]
param(
    [string]$Ssid = '',                     # REQUIRED (pinned): the one lab ONT SSID to test
    [string]$Bssid = '',                    # optional BSSID lock
    [string[]]$WrongPasswords = @('wrong-password-00', '12345678', '00000000', 'password', 'qaLabWrongKey!1'),
    [string]$ControlPassword = '',          # known-good control; if blank you are prompted (hidden). '-' skips the control
    [switch]$RequirePmf,                    # WPA3 should have PMF; warn/fail if off
    [int]$AttemptTimeoutSec = 25,
    [int]$GapSeconds = 2,
    [string]$Adapter = '',                  # Wi-Fi adapter name, auto-detected when empty
    [string]$OutDir = '',
    [switch]$NoHtml,
    [switch]$Demo
)

$ErrorActionPreference = 'Stop'
[Threading.Thread]::CurrentThread.CurrentCulture = [Globalization.CultureInfo]::InvariantCulture
$ScriptVersion = '1.0.0'
if (-not $OutDir) { $OutDir = Join-Path $PSScriptRoot 'results' }

function Say([string]$t, [string]$c = 'Gray') { Write-Host $t -ForegroundColor $c }
function NowMs { [DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds() }
function XmlEsc([string]$s) { return ($s -replace '&', '&amp;' -replace '<', '&lt;' -replace '>', '&gt;' -replace '"', '&quot;') }

# ===================================================================================== mode detection
# Mirrors WifiSecurityAnalyzer.detectFromNetsh(auth, enc).
function Detect-Mode([string]$auth, [string]$enc) {
    $a = $auth.ToUpperInvariant()
    $hasWpa3 = $a.Contains('WPA3'); $hasWpa2 = $a.Contains('WPA2')
    $mode = 'UNKNOWN'; $pmf = 'UNKNOWN'
    if ($a.Contains('ENTERPRISE') -or $a.Contains('802.1X')) { $mode = 'ENTERPRISE' }
    elseif ($hasWpa3 -and $hasWpa2) { $mode = 'WPA2_WPA3_MIXED'; $pmf = 'CAPABLE' }
    elseif ($hasWpa3) { $mode = 'WPA3_SAE'; $pmf = 'REQUIRED' }
    elseif ($hasWpa2) { $mode = 'WPA2_PSK' }
    elseif ($a.Contains('WPA-') -or $a -eq 'WPA-PERSONAL') { $mode = 'WPA_PSK' }
    elseif ($a.Contains('WEP')) { $mode = 'WEP'; $pmf = 'DISABLED' }
    elseif ($a.Contains('OPEN') -or (-not $a -and ($enc.ToUpperInvariant() -in @('NONE', '')))) { $mode = 'OPEN'; $pmf = 'DISABLED' }
    return @{ mode = $mode; pmf = $pmf }
}

function Mode-Label([string]$m) {
    switch ($m) {
        'OPEN' { 'Open (no encryption)' } 'WEP' { 'WEP (broken)' } 'WPA_PSK' { 'WPA-PSK/TKIP (legacy)' }
        'WPA2_PSK' { 'WPA2-Personal (PSK)' } 'WPA3_SAE' { 'WPA3-Personal (SAE)' }
        'WPA2_WPA3_MIXED' { 'WPA2/WPA3 mixed (PSK+SAE)' } 'ENTERPRISE' { 'WPA-Enterprise (802.1X)' } default { 'Unknown' }
    }
}
function Mode-Strong([string]$m) { return @('WPA2_PSK', 'WPA3_SAE', 'WPA2_WPA3_MIXED', 'ENTERPRISE') -contains $m }

# Scan the one SSID and read its Authentication / Encryption.
function Scan-Ssid([string]$ssid) {
    $out = @{ visible = $false; auth = ''; enc = '' }
    try { $txt = (netsh wlan show networks mode=bssid 2>$null) -join "`n" } catch { return $out }
    # Split into per-SSID blocks and find ours exactly.
    $blocks = [regex]::Split($txt, '(?m)^SSID \d+\s*:\s*')
    foreach ($b in $blocks) {
        $name = ($b -split "`n")[0].Trim()
        if ($name -eq $ssid) {
            $out.visible = $true
            if ($b -match '(?im)^\s*Authentication\s*:\s*(.+)$') { $out.auth = $matches[1].Trim() }
            if ($b -match '(?im)^\s*Encryption\s*:\s*(.+)$') { $out.enc = $matches[1].Trim() }
            break
        }
    }
    return $out
}

# ===================================================================================== profiles
function Profile-Xml([string]$ssid, [string]$profileName, [string]$pass, [string]$auth) {
    $hex = -join ([System.Text.Encoding]::UTF8.GetBytes($ssid) | ForEach-Object { '{0:X2}' -f $_ })
    @"
<?xml version="1.0"?>
<WLANProfile xmlns="http://www.microsoft.com/networking/WLAN/profile/v1">
  <name>$(XmlEsc $profileName)</name>
  <SSIDConfig><SSID><hex>$hex</hex><name>$(XmlEsc $ssid)</name></SSID></SSIDConfig>
  <connectionType>ESS</connectionType>
  <connectionMode>manual</connectionMode>
  <MSM><security>
    <authEncryption><authentication>$auth</authentication><encryption>AES</encryption><useOneX>false</useOneX></authEncryption>
    <sharedKey><keyType>passPhrase</keyType><protected>false</protected><keyMaterial>$(XmlEsc $pass)</keyMaterial></sharedKey>
  </security></MSM>
</WLANProfile>
"@
}

# ===================================================================================== one attempt
function Interface-State([string]$adapter) {
    $o = @{ state = ''; ssid = '' }
    $lines = @(netsh wlan show interfaces 2>$null)
    $cur = $false
    foreach ($l in $lines) {
        if ($l -match '(?i)^\s*Name\s*:\s*(.+)$') { $cur = (-not $adapter) -or ($matches[1].Trim() -ieq $adapter) }
        if (-not $cur) { continue }
        if ($l -match '(?i)^\s*State\s*:\s*(.+)$') { $o.state = $matches[1].Trim() }
        if ($l -match '(?i)^\s*SSID\s*:\s*(.+)$' -and $l -notmatch '(?i)BSSID') { $o.ssid = $matches[1].Trim() }
    }
    return $o
}

# Decode WLAN-AutoConfig events in [from..to] into a signature. Mirrors the Signature enum.
function Decode-Signature([bool]$connected, [datetime]$from, [datetime]$to) {
    if ($connected) { return @{ sig = 'CONNECTED'; status = $null; reason = $null; lines = @() } }
    $lines = @(); $sig = $null; $status = $null; $reason = $null
    try {
        $evts = Get-WinEvent -FilterHashtable @{ LogName = 'Microsoft-Windows-WLAN-AutoConfig/Operational'; StartTime = $from; EndTime = $to } -ErrorAction Stop
    } catch { $evts = @() }
    foreach ($e in @($evts | Sort-Object TimeCreated)) {
        $m = ($e.Message -replace '\s+', ' ').Trim()
        if (-not $m) { continue }
        $lines += ("[{0}] {1}" -f $e.Id, ($m.Substring(0, [math]::Min(200, $m.Length))))
        $lm = $m.ToLowerInvariant()
        if ($lm -match 'reason.*?(\d{4,})') { $reason = [int]$matches[1] }
        if ($lm -match 'security.*fail' -or $lm -match 'handshake' -or $lm -match 'pre-shared key' -or $lm -match 'wrong') { $sig = 'HANDSHAKE_FAIL' }
        elseif ($lm -match 'association.*(fail|reject|denied)' -or $lm -match 'authentication.*(fail|reject)') { if (-not $sig) { $sig = 'ASSOC_REJECT' } }
        elseif ($lm -match 'timeout|did not respond|timed out') { if (-not $sig) { $sig = 'AUTH_TIMEOUT' } }
    }
    if (-not $sig) { $sig = if ($lines.Count -eq 0) { 'NO_ATTEMPT' } else { 'OTHER' } }
    return @{ sig = $sig; status = $status; reason = $reason; lines = @($lines | Select-Object -Last 8) }
}

function Sig-Label([string]$s) {
    switch ($s) {
        'CONNECTED' { 'Associated + key handshake completed' }
        'HANDSHAKE_FAIL' { '4-way handshake / SAE failed (wrong key)' }
        'WRONG_KEY_DISABLED' { 'Supplicant disabled SSID: wrong password' }
        'ASSOC_REJECT' { 'Association / authentication rejected by AP' }
        'AUTH_TIMEOUT' { 'No answer from AP (auth/handshake timed out)' }
        'NO_ATTEMPT' { 'No connection attempt observed' } default { 'Rejected (no clear signature)' }
    }
}

# Per-attempt verdict. Mirrors WifiSecurityAnalyzer.classify.
function Classify-Attempt([bool]$isControl, [bool]$connected, [string]$sig, [string]$mode) {
    if ($isControl) {
        if ($connected) { return @{ v = 'PASS'; d = 'Known-good password connected and completed the key handshake — control passed.' } }
        return @{ v = 'FAIL'; d = 'Known-good control password did NOT connect. Re-check the control password (or, for a WPA3-SAE-only SSID on Windows 10, SAE profiles may be unsupported — use a WPA2-capable SSID for the control).' }
    }
    if ($connected) { return @{ v = 'FAIL'; d = 'CRITICAL: a deliberately-wrong password was ACCEPTED and the device connected. Escalate immediately.' } }
    $sae = ($mode -eq 'WPA3_SAE' -or $mode -eq 'WPA2_WPA3_MIXED')
    switch ($sig) {
        { $_ -in @('HANDSHAKE_FAIL', 'WRONG_KEY_DISABLED') } { return @{ v = 'PASS'; d = 'Wrong password correctly rejected in the key handshake.' } }
        'ASSOC_REJECT' {
            if ($sae) { return @{ v = 'PASS'; d = 'Wrong password correctly rejected at association/authentication — expected for WPA3-SAE / mixed.' } }
            return @{ v = 'WARN'; d = "Rejected via association reject rather than a handshake failure on a $(Mode-Label $mode) SSID — unusual for pure WPA2-PSK; check for a MAC ACL / client-limit." }
        }
        'AUTH_TIMEOUT' { return @{ v = 'WARN'; d = 'Did not connect, but the AP stopped answering (timeout) rather than a clear handshake rejection — could be rate-limiting or RF.' } }
        'NO_ATTEMPT' { return @{ v = 'WARN'; d = 'No connection attempt was observed — inconclusive.' } }
        default { return @{ v = 'WARN'; d = 'Wrong password did not connect, but no clear 802.11 rejection signature was captured — inconclusive.' } }
    }
}

# ===================================================================================== run one password
function Run-Attempt([int]$index, [string]$label, [bool]$isControl, [string]$pass, [string]$ssid, [string]$mode, [int]$timeoutSec, [string]$adapter) {
    $auth = if ($mode -eq 'WPA3_SAE') { 'WPA3SAE' } elseif ($mode -eq 'WPA2_WPA3_MIXED') { 'WPA2PSK' } else { 'WPA2PSK' }
    $profileName = 'QA-SEC-TEST'
    $tmp = Join-Path $env:TEMP ("qa-sec-{0}.xml" -f ([guid]::NewGuid().ToString('N')))
    $start = Get-Date
    $connected = $false
    try {
        Profile-Xml $ssid $profileName $pass $auth | Set-Content -Path $tmp -Encoding UTF8
        netsh wlan add profile filename="$tmp" user=current | Out-Null
        netsh wlan connect name="$profileName" ssid="$ssid" | Out-Null
        $deadline = (Get-Date).AddSeconds($timeoutSec)
        while ((Get-Date) -lt $deadline) {
            $st = Interface-State $adapter
            if ($st.state -match '(?i)connected' -and $st.ssid -eq $ssid) { $connected = $true; break }
            Start-Sleep -Milliseconds 400
        }
    } finally {
        # Always tear the temporary profile (and its stored passphrase) down again.
        try { netsh wlan disconnect | Out-Null } catch {}
        try { netsh wlan delete profile name="$profileName" | Out-Null } catch {}
        if (Test-Path $tmp) { Remove-Item $tmp -Force -ErrorAction SilentlyContinue }
    }
    $elapsed = [long]((Get-Date) - $start).TotalMilliseconds
    $dec = Decode-Signature $connected $start (Get-Date)
    $sig = $dec.sig
    $cls = Classify-Attempt $isControl $connected $sig $mode
    return [ordered]@{
        index = $index; label = $label; isControl = $isControl; expect = $(if ($isControl) { 'CONNECT' } else { 'REJECT' })
        connected = $connected; signature = $sig; signatureLabel = (Sig-Label $sig)
        statusCode = $dec.status; reasonCode = $dec.reason; elapsedMs = $elapsed
        verdict = $cls.v; detail = $cls.d; logLines = $dec.lines
    }
}

# ===================================================================================== lockout + verdict
function Eval-Lockout($attempts) {
    $wrong = @($attempts | Where-Object { -not $_.isControl })
    if ($wrong.Count -lt 2) { return @{ observed = $false; confidence = 'Low'; detail = 'Too few wrong-password attempts to judge rate-limiting (need >= 2).' } }
    $firstClear = -1
    for ($i = 0; $i -lt $wrong.Count; $i++) { if ($wrong[$i].signature -in @('HANDSHAKE_FAIL', 'ASSOC_REJECT', 'WRONG_KEY_DISABLED')) { $firstClear = $i; break } }
    $laterSilent = 0
    for ($i = [math]::Max($firstClear + 1, 1); $i -lt $wrong.Count; $i++) { if ($wrong[$i].signature -in @('AUTH_TIMEOUT', 'NO_ATTEMPT')) { $laterSilent++ } }
    if ($firstClear -ge 0 -and $firstClear -lt ($wrong.Count - 1) -and $laterSilent -ge 2) {
        return @{ observed = $true; confidence = 'Medium'; detail = "The ONT rejected the first wrong attempt(s) cleanly, then stopped answering on $laterSilent later attempt(s) — consistent with a lockout after repeated failures." }
    }
    return @{ observed = $false; confidence = 'Medium'; detail = "No lockout or rate-limiting seen: the ONT rejected all $($wrong.Count) wrong attempt(s) the same way. Expected for most home ONTs (PSK auth is stateless), but it offers no brute-force throttling of its own." }
}

function Eval-Verdict($run, [bool]$requirePmf) {
    $reasons = @(); $fail = $false; $warn = $false
    $wrong = @($run.attempts | Where-Object { -not $_.isControl })
    $control = @($run.attempts | Where-Object { $_.isControl })
    $accepted = @($wrong | Where-Object { $_.connected })
    if ($accepted.Count -gt 0) { $fail = $true; $reasons += "CRITICAL — $($accepted.Count) wrong password(s) were accepted by the ONT." }
    switch ($run.detectedMode) {
        'OPEN' { $fail = $true; $reasons += 'The SSID is OPEN (no encryption).' }
        'WEP' { $fail = $true; $reasons += 'The SSID uses WEP, which is broken.' }
        'WPA_PSK' { $warn = $true; $reasons += 'Legacy WPA-PSK/TKIP — upgrade to WPA2/WPA3.' }
        'UNKNOWN' { $warn = $true; $reasons += 'Could not confirm the encryption mode from the scan.' }
    }
    if ($requirePmf -and $run.pmf -eq 'DISABLED' -and (Mode-Strong $run.detectedMode)) { $warn = $true; $reasons += 'PMF (802.11w) is disabled, but was required by the test.' }
    if ($control.Count -gt 0) { if (-not (@($control | Where-Object { $_.connected }).Count -gt 0)) { $fail = $true; $reasons += 'The known-good control password did not connect.' } }
    else { $warn = $true; $reasons += 'No control password was run, so a working-key path was not proven.' }
    $wrongWarn = @($wrong | Where-Object { $_.verdict -eq 'WARN' }).Count
    $wrongPass = @($wrong | Where-Object { $_.verdict -eq 'PASS' }).Count
    if ($wrongWarn -gt 0) { $warn = $true; $reasons += "$wrongWarn wrong attempt(s) were rejected without a clear 802.11 signature (inconclusive)." }
    if ($wrong.Count -gt 0 -and $wrongPass -gt 0) { $reasons += "$wrongPass of $($wrong.Count) wrong password(s) were correctly rejected." }
    if ($fail) { return @{ v = 'FAIL'; r = ($reasons -join ' ') } }
    if ($warn) { return @{ v = 'WARN'; r = ($reasons -join ' ') } }
    $lk = if ($run.lockout.observed) { 'Rate-limiting observed.' } else { 'No AP-side rate-limiting (expected for PSK).' }
    return @{ v = 'PASS'; r = "ONT Wi-Fi security PASSED: $(Mode-Label $run.detectedMode), PMF $($run.pmf); all $($wrong.Count) wrong password(s) rejected correctly and the control connected. $lk" }
}

# ===================================================================================== main
Say "ONT Wi-Fi Security Validation (Test 7) v$ScriptVersion" 'Cyan'

if ($Demo) {
    $Ssid = 'QA_LAB_ONT_5G'
    $attempts = @(
        [ordered]@{ index = 1; label = 'Wrong #1'; isControl = $false; expect = 'REJECT'; connected = $false; signature = 'HANDSHAKE_FAIL'; signatureLabel = (Sig-Label 'HANDSHAKE_FAIL'); statusCode = $null; reasonCode = $null; elapsedMs = 4200; verdict = 'PASS'; detail = 'Wrong password correctly rejected in the key handshake.'; logLines = @('[11006] Wireless security failed') }
        [ordered]@{ index = 2; label = 'Control (known-good)'; isControl = $true; expect = 'CONNECT'; connected = $true; signature = 'CONNECTED'; signatureLabel = (Sig-Label 'CONNECTED'); statusCode = $null; reasonCode = $null; elapsedMs = 5100; verdict = 'PASS'; detail = 'Known-good password connected.'; logLines = @() }
    )
    $run = [ordered]@{ runId = 'SEC-DEMO'; platform = 'Windows'; device = $env:COMPUTERNAME; ssid = $Ssid; bssid = ''; capabilities = 'WPA2-Personal / CCMP'; detectedMode = 'WPA2_PSK'; pmf = 'DISABLED'; attempts = $attempts }
    $run.lockout = Eval-Lockout $attempts
    $vr = Eval-Verdict $run $RequirePmf.IsPresent; $run.verdict = $vr.v; $run.verdictReason = $vr.r
}
else {
    if (-not $Ssid) { $Ssid = Read-Host 'Lab ONT SSID to test (exact Wi-Fi name)' }
    if (-not $Ssid) { throw 'No SSID given. This test only runs against the one SSID you name — never a blind scan of every network.' }

    if (-not $Adapter) {
        $wifi = Get-NetAdapter -Physical -ErrorAction SilentlyContinue | Where-Object { $_.InterfaceDescription -match '(?i)wi-?fi|wireless|802\.11' } | Select-Object -First 1
        if ($wifi) { $Adapter = $wifi.Name }
    }

    Say "Scanning for `"$Ssid`" ..." 'Gray'
    $scan = $null
    for ($i = 0; $i -lt 6; $i++) { $scan = Scan-Ssid $Ssid; if ($scan.visible) { break }; Start-Sleep -Seconds 2 }
    if (-not $scan.visible) { throw "SSID `"$Ssid`" was not found in any scan. Make sure the lab ONT is on, in range, and the SSID is spelled exactly." }
    $md = Detect-Mode $scan.auth $scan.enc
    Say ("Detected: {0} (auth '{1}', enc '{2}') · PMF {3}" -f (Mode-Label $md.mode), $scan.auth, $scan.enc, $md.pmf) 'Green'

    # Control password — prompted hidden, kept only in memory, '-' to skip.
    $control = $null
    if ($ControlPassword -eq '-') { $control = $null }
    elseif ($ControlPassword) { $control = $ControlPassword }
    else {
        $sec = Read-Host 'Known-good control password (hidden; press Enter / type - to skip)' -AsSecureString
        if ($sec -and $sec.Length -gt 0) {
            $bstr = [Runtime.InteropServices.Marshal]::SecureStringToBSTR($sec)
            try { $control = [Runtime.InteropServices.Marshal]::PtrToStringBSTR($bstr) } finally { [Runtime.InteropServices.Marshal]::ZeroFreeBSTR($bstr) }
            if ($control -eq '-') { $control = $null }
        }
    }

    $attempts = @()
    $plan = @()
    $n = 1
    foreach ($w in $WrongPasswords) { if ($w) { $plan += @{ label = "Wrong #$n"; pass = $w; ctl = $false }; $n++ } }
    if ($control) { $plan += @{ label = 'Control (known-good)'; pass = $control; ctl = $true } }

    try {
        $idx = 1
        foreach ($p in $plan) {
            Say ("Attempt {0}/{1}: {2} ..." -f $idx, $plan.Count, $p.label) 'Yellow'
            $a = Run-Attempt $idx $p.label $p.ctl $p.pass $Ssid $md.mode $AttemptTimeoutSec $Adapter
            $attempts += $a
            Say ("  -> {0} · {1} [{2}]" -f $(if ($a.connected) { 'CONNECTED' } else { 'rejected' }), $a.signatureLabel, $a.verdict) $(if ($a.verdict -eq 'FAIL') { 'Red' } elseif ($a.verdict -eq 'WARN') { 'Yellow' } else { 'Green' })
            if ($idx -lt $plan.Count) { Start-Sleep -Seconds $GapSeconds }
            $idx++
        }
    } finally {
        # Scrub the control password from memory.
        $control = $null; [GC]::Collect()
    }

    $run = [ordered]@{
        runId = ('SEC-' + (Get-Date -Format 'yyyyMMdd-HHmmss')); platform = 'Windows'; device = $env:COMPUTERNAME
        ssid = $Ssid; bssid = $Bssid; capabilities = ("$($scan.auth) / $($scan.enc)"); detectedMode = $md.mode; pmf = $md.pmf; attempts = $attempts
    }
    $run.lockout = Eval-Lockout $attempts
    $vr = Eval-Verdict $run $RequirePmf.IsPresent; $run.verdict = $vr.v; $run.verdictReason = $vr.r
}

# --------------------------------------------------------------------------------- output
$dir = Join-Path $OutDir ("{0}_{1}" -f $run.device, $run.runId)
New-Item -ItemType Directory -Force -Path $dir | Out-Null
# The run JSON / report contain NO passwords (only labels + signatures).
($run | ConvertTo-Json -Depth 6) | Set-Content -Path (Join-Path $dir 'run.json') -Encoding UTF8

Write-Host ''
$vc = switch ($run.verdict) { 'PASS' { 'Green' } 'FAIL' { 'Red' } default { 'Yellow' } }
Say ("VERDICT: {0}" -f $run.verdict) $vc
Say $run.verdictReason 'Gray'
Say ("Anti-brute-force: {0} ({1}) — {2}" -f $(if ($run.lockout.observed) { 'rate-limited' } else { 'none' }), $run.lockout.confidence, $run.lockout.detail) 'Gray'

if (-not $NoHtml) {
    Add-Type -AssemblyName System.Web -ErrorAction SilentlyContinue
    $rows = ($run.attempts | ForEach-Object {
        $vcls = $_.verdict.ToLower()
        "<tr class='$vcls'><td>$($_.label)</td><td>$(if ($_.connected) { 'CONNECTED' } else { 'rejected' })</td><td>$($_.signatureLabel)</td><td>$($_.verdict)</td><td>$([System.Web.HttpUtility]::HtmlEncode($_.detail))</td></tr>"
    }) -join "`n"
    $html = @"
<!doctype html><html><head><meta charset='utf-8'><title>ONT Wi-Fi Security — $($run.ssid)</title>
<style>body{font-family:Segoe UI,Arial,sans-serif;background:#0b1220;color:#e5e7eb;margin:24px}
h1{font-size:20px}.v{font-weight:bold;padding:4px 12px;border-radius:12px;display:inline-block}
.PASS,.pass td:nth-child(4){color:#10b981}.FAIL,.fail td:nth-child(4){color:#ef4444}.WARN,.warn td:nth-child(4){color:#f59e0b}
table{border-collapse:collapse;width:100%;margin-top:14px}td,th{border:1px solid #26324d;padding:8px;font-size:13px;text-align:left}
th{color:#94a3b8}.muted{color:#94a3b8;font-size:13px}</style></head><body>
<h1>ONT Wi-Fi Security Validation — $($run.ssid)</h1>
<p class='muted'>$($run.device) · $($run.runId) · Encryption: $(Mode-Label $run.detectedMode) · PMF $($run.pmf)</p>
<p>Verdict: <span class='v $($run.verdict)'>$($run.verdict)</span></p>
<p>$([System.Web.HttpUtility]::HtmlEncode($run.verdictReason))</p>
<p class='muted'>Anti-brute-force: $(if ($run.lockout.observed) { 'rate-limiting observed' } else { 'no rate-limiting' }) ($($run.lockout.confidence)) — $([System.Web.HttpUtility]::HtmlEncode($run.lockout.detail))</p>
<table><tr><th>Password</th><th>Result</th><th>Signature</th><th>Verdict</th><th>Detail</th></tr>
$rows
</table>
<p class='muted'>Defensive QA test — pinned to one SSID. No passwords are stored in this report.</p>
</body></html>
"@
    $html | Set-Content -Path (Join-Path $dir 'report.html') -Encoding UTF8
}

Say ''
Say "Saved to: $dir" 'Cyan'
