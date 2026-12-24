<#
.SYNOPSIS
    Cuts a huge phone Wi-Fi log (logcat .txt, any size) into one small file per Test 3 iteration, using the
    Started times in the app's Test 3 CSV, and lists the root-cause evidence found in each piece.

.DESCRIPTION
    One streaming pass over the log (a 5 GB file takes a few minutes; nothing is loaded into memory).
    For every iteration (only FAILED ones unless -All):
        window = Started - BeforeSec  ...  next iteration's Started (last one: Started + MaxIterSec + AfterSec)
    Output folder (next to the log, or -OutDir):
        iterNNN_<RESULT>_<root cause code>.log   the Wi-Fi / network lines of that iteration
        evidence_summary.csv                     per iteration: app root cause, evidence lines found, what the log suggests
    Logcat lines carry no year: the year comes from the CSV. Phone and CSV are the same phone, so the clocks match.

.EXAMPLE
    .\Split_WiFi_Log.ps1 -Log D:\logs\wifi.txt -Csv D:\logs\WiFi_ConnDisc_OnePlus.csv
.EXAMPLE
    .\Split_WiFi_Log.ps1 -Log wifi.txt -Csv run.csv -All -AllLines      # every iteration, every log line
#>
[CmdletBinding()]
param(
    [Parameter(Mandatory = $true)][string]$Log,
    [Parameter(Mandatory = $true)][string]$Csv,
    [string]$OutDir = '',
    [int]$BeforeSec = 10,
    [int]$AfterSec = 30,
    [int]$MaxIterSec = 180,
    [switch]$All,          # also cut passed iterations
    [switch]$AllLines      # keep every log line in the window (default: Wi-Fi / network lines only)
)
$ErrorActionPreference = 'Stop'
$Log = $Log.Trim('"', ' '); $Csv = $Csv.Trim('"', ' ')
if (-not (Test-Path -LiteralPath $Log)) {
    # Explorer hides extensions: wifi_log may really be wifi_log.txt (or .log)
    $base = [IO.Path]::Combine([IO.Path]::GetDirectoryName($Log), [IO.Path]::GetFileNameWithoutExtension($Log))
    $alt = @("$base.txt", "$base.log", "$Log.txt", $base) | Where-Object { Test-Path -LiteralPath $_ -PathType Leaf } | Select-Object -First 1
    if ($alt) { Write-Host "Log not found as typed - using $alt" -ForegroundColor Yellow; $Log = $alt } else { throw "Log file not found: $Log" }
}
$Log = (Resolve-Path -LiteralPath $Log).Path
$Csv = (Resolve-Path -LiteralPath $Csv).Path
if (-not $OutDir) { $OutDir = Join-Path (Split-Path $Log) ('split_' + [IO.Path]::GetFileNameWithoutExtension($Log)) }
New-Item -ItemType Directory -Force -Path $OutDir | Out-Null

# ------------------------------------------------------------------ fast single-pass splitter (C#)
if (-not ('WifiLogSplitter' -as [type])) {
    Add-Type -TypeDefinition @'
using System;
using System.IO;
using System.Text;
using System.Text.RegularExpressions;
public static class WifiLogSplitter {
    // windows are sorted by start; a line can fall in several (overlapping windows)
    public static long[] Run(string log, int year, DateTime[] from, DateTime[] to, string[] outFiles, string keep) {
        var keepRx = string.IsNullOrEmpty(keep) ? null : new Regex(keep, RegexOptions.Compiled);
        int n = from.Length;
        var writers = new StreamWriter[n];
        var counts = new long[n + 1];
        DateTime minT = DateTime.MaxValue, maxT = DateTime.MinValue;
        for (int i = 0; i < n; i++) { if (from[i] < minT) minT = from[i]; if (to[i] > maxT) maxT = to[i]; }
        bool lastIn = false; DateTime last = DateTime.MinValue; long total = 0;
        using (var r = new StreamReader(log, Encoding.UTF8, true, 1 << 20)) {
            string line;
            while ((line = r.ReadLine()) != null) {
                total++;
                DateTime t;
                bool stamped = TryStamp(line, year, out t);
                if (stamped) { last = t; } else if (!lastIn) continue;     // continuation lines follow their head line
                if (last < minT || last > maxT) { lastIn = false; continue; }
                lastIn = true;
                if (keepRx != null && !keepRx.IsMatch(line)) continue;
                for (int i = 0; i < n; i++) {
                    if (last < from[i] || last > to[i]) continue;
                    if (writers[i] == null) writers[i] = new StreamWriter(outFiles[i], false, new UTF8Encoding(false));
                    writers[i].WriteLine(line); counts[i]++;
                }
            }
        }
        for (int i = 0; i < n; i++) if (writers[i] != null) writers[i].Dispose();
        counts[n] = total;
        return counts;
    }
    // "MM-dd HH:mm:ss.fff ..." (logcat threadtime / time format)
    static bool TryStamp(string s, int year, out DateTime t) {
        t = DateTime.MinValue;
        if (s.Length < 18 || s[2] != '-' || s[5] != ' ' || s[8] != ':' || s[11] != ':' || s[14] != '.') return false;
        int mo, d, h, mi, se, ms;
        if (!Two(s, 0, out mo) || !Two(s, 3, out d) || !Two(s, 6, out h) || !Two(s, 9, out mi) || !Two(s, 12, out se)) return false;
        if (!char.IsDigit(s[15]) || !char.IsDigit(s[16]) || !char.IsDigit(s[17])) return false;
        ms = (s[15] - '0') * 100 + (s[16] - '0') * 10 + (s[17] - '0');
        if (mo < 1 || mo > 12 || d < 1 || d > 31 || h > 23 || mi > 59 || se > 59) return false;
        try { t = new DateTime(year, mo, d, h, mi, se, ms); } catch { return false; }
        return true;
    }
    static bool Two(string s, int i, out int v) {
        v = 0; if (!char.IsDigit(s[i]) || !char.IsDigit(s[i + 1])) return false;
        v = (s[i] - '0') * 10 + (s[i + 1] - '0'); return true;
    }
}
'@
}

# ------------------------------------------------------------------ iterations from the Test 3 CSV
function Read-Rows([string]$path) {
    $lines = [IO.File]::ReadAllLines($path)
    $hi = -1
    for ($i = 0; $i -lt $lines.Count; $i++) { if ($lines[$i] -match '^\uFEFF?"?Device"?,"?Device ID"?,') { $hi = $i; break } }
    if ($hi -lt 0) { throw "No Test 3 iteration header (Device,Device ID,...) in $path" }
    ($lines[$hi..($lines.Count - 1)] -join "`n") | ConvertFrom-Csv
}
$FORMATS = @('yyyy-MM-dd HH:mm:ss', 'yyyy-MM-dd HH:mm', 'M/d/yyyy H:mm:ss', 'M/d/yyyy H:mm', 'd/M/yyyy H:mm:ss', 'd/M/yyyy H:mm', 'dd-MM-yyyy HH:mm:ss', 'dd-MM-yyyy HH:mm', 'M/d/yyyy h:mm:ss tt', 'M/d/yyyy h:mm tt', 'd/M/yyyy h:mm:ss tt', 'd/M/yyyy h:mm tt', 'dd-MM-yyyy hh:mm:ss tt', 'dd-MM-yyyy hh:mm tt', 'yyyy/MM/dd HH:mm:ss')
function Parse-Started([string]$s) {
    $d = [datetime]::MinValue
    if ([datetime]::TryParseExact($s.Trim(), [string[]]$FORMATS, [Globalization.CultureInfo]::InvariantCulture, 0, [ref]$d)) { return $d }
    $null
}

$rows = @(Read-Rows $Csv | Where-Object { $_.Iteration -match '^\d+$' })
if ($rows.Count -eq 0) { throw "No iteration rows in $Csv" }
$its = foreach ($r in $rows) {
    $st = Parse-Started $r.Started
    if (-not $st) { Write-Warning "Iteration $($r.Iteration): cannot read Started '$($r.Started)' - skipped"; continue }
    [pscustomobject]@{ Device = $r.Device; Run = $r.'Run ID'; Iteration = [int]$r.Iteration; Started = $st; Result = $r.Result
        Stage = $r.'Fail stage'; Code = $r.'Root cause code'; Cause = $r.'Root cause'; Reason = $r.Reason }
}
$its = @($its | Sort-Object Device, Run, Started)
for ($i = 0; $i -lt $its.Count; $i++) {
    $sameNext = $i + 1 -lt $its.Count -and $its[$i + 1].Run -eq $its[$i].Run
    $samePrev = $i -gt 0 -and $its[$i - 1].Run -eq $its[$i].Run
    $from = $its[$i].Started.AddSeconds(-$BeforeSec)
    if ($samePrev -and $from -lt $its[$i - 1].Started) { $from = $its[$i - 1].Started }
    $cap = $its[$i].Started.AddSeconds($MaxIterSec)
    # stop where the next iteration starts (no overlap); the last one gets MaxIterSec + AfterSec
    $to = if ($sameNext) { $its[$i + 1].Started } else { $cap.AddSeconds($AfterSec) }
    if ($to -gt $cap.AddSeconds($AfterSec)) { $to = $cap.AddSeconds($AfterSec) }
    $its[$i] | Add-Member -NotePropertyName From -NotePropertyValue $from
    $its[$i] | Add-Member -NotePropertyName To -NotePropertyValue $to
}
$pick = @($its | Where-Object { $All -or $_.Result -ne 'PASS' })
if ($pick.Count -eq 0) { Write-Host 'No failed iterations in the CSV (use -All to cut every iteration).' -ForegroundColor Yellow; return }

$KEEP = 'wpa_supplicant|CTRL-EVENT|WifiClientModeImpl|WifiNetworkSelector|WifiService|WifiConnectivityManager|ClientModeImpl|SupplicantStaIfaceHal|IpClient|DhcpClient|NetworkMonitor|ConnectivityService|NetworkAgent|WNM|BTM|AIRPLANE|airplane_mode|RestrictBackground|setWifiEnabled|server rejected query|ONT WiFi|wifiheatmap'
$files = foreach ($p in $pick) {
    $code = ($p.Code -replace '[^A-Za-z0-9-]+', '_').Trim('_'); if (-not $code) { $code = 'none' }
    Join-Path $OutDir ('{0}_iter{1:000}_{2}_{3}.log' -f ($p.Device -replace '[^A-Za-z0-9]+', '-'), $p.Iteration, $p.Result, $code)
}
$files = @($files)
$year = $pick[0].Started.Year
Write-Host ("Scanning {0:N1} GB for {1} iteration window(s)..." -f ((Get-Item $Log).Length / 1GB), $pick.Count) -ForegroundColor Cyan
$sw = [Diagnostics.Stopwatch]::StartNew()
$counts = [WifiLogSplitter]::Run($Log, $year, [datetime[]]@($pick.From), [datetime[]]@($pick.To), [string[]]$files, $(if ($AllLines) { '' } else { $KEEP }))
Write-Host ("Done in {0:N0} s - {1:N0} log lines read." -f $sw.Elapsed.TotalSeconds, $counts[$pick.Count]) -ForegroundColor Green

# ------------------------------------------------------------------ evidence per iteration
$RULES = @(
    @{ rx = 'WRONG_KEY|WRONG_PASSWORD|4-Way Handshake failed|pre-shared key may be incorrect|reason=15\b'; code = 'RC-L2-HANDSHAKE'; what = 'wrong key / 4-way handshake failed' }
    @{ rx = 'ASSOC-REJECT.*status_code=17\b'; code = 'RC-L2-CLIENTLIMIT'; what = 'association rejected: too many stations (17)' }
    @{ rx = 'ASSOC-REJECT|AUTH-REJECT'; code = 'RC-L2-ASSOC-REJECT'; what = 'association / authentication rejected' }
    @{ rx = 'Authentication timed out|authentication.*timed? ?out'; code = 'RC-L2-AUTH-TIMEOUT'; what = 'authentication timed out' }
    @{ rx = 'NETWORK-NOT-FOUND'; code = 'RC-RF-NOT-VISIBLE / RC-L2-CONNECT-TIMEOUT'; what = 'SSID not found in scans' }
    @{ rx = 'WNM|BSS Transition|BTM|DISCONNECTED.*reason=12\b'; code = 'RC-L2-STEER'; what = 'steering (BTM / reason 12)' }
    @{ rx = 'CTRL-EVENT-DISCONNECTED(?!.*locally_generated=1)'; code = 'RC-L2-DEAUTH'; what = 'ONT disconnected the phone' }
    @{ rx = 'CTRL-EVENT-DISCONNECTED.*locally_generated=1'; code = '(phone side)'; what = 'phone disconnected itself' }
    @{ rx = 'DHCPNAK|Received NAK|\bNAK\b'; code = 'RC-L3-DHCP4-NAK'; what = 'DHCP NAK' }
    @{ rx = 'DHCPDISCOVER'; code = ''; what = 'DHCPDISCOVER sent' }
    @{ rx = 'DHCPOFFER'; code = ''; what = 'DHCPOFFER received' }
    @{ rx = 'DHCPACK'; code = ''; what = 'DHCPACK received' }
    @{ rx = 'onProvisioningFailure|PROVISIONING_FAIL'; code = 'RC-L3-DHCP4-TIMEOUT / RC-L3-V6-NONE'; what = 'IP provisioning failed' }
    @{ rx = 'server rejected query|rcode\s*=\s*5\b'; code = 'RC-WAN-DOWN'; what = 'ONT DNS refused queries (rcode 5): WAN down' }
    @{ rx = 'NOT_VALIDATED|PROBE_(DNS|HTTP).*(FAIL|fail)'; code = 'RC-WAN-DOWN'; what = 'Android validation failed' }
    @{ rx = 'BEACON-LOSS|SIGNAL-CHANGE'; code = 'OBS-PING-LOSS'; what = 'beacon loss / signal change' }
    @{ rx = 'airplane_mode_on.*1|AIRPLANE_MODE.*true'; code = 'RC-SETUP-AIRPLANE'; what = 'airplane mode on' }
    @{ rx = 'RestrictBackground|BLOCKED'; code = 'RC-DEV-BLOCKED'; what = 'network blocked by Android policy' }
    @{ rx = 'autojoin|allowAutojoin'; code = 'RC-DEV-AUTOJOIN'; what = 'auto-join setting involved' }
    @{ rx = 'setWifiEnabled.*(denied|not allowed|Permission)'; code = 'RC-DEV-TOGGLE'; what = 'app Wi-Fi control refused' }
)
$summary = for ($k = 0; $k -lt $pick.Count; $k++) {
    $p = $pick[$k]; $f = $files[$k]
    $found = @(); $suggest = @()
    if (Test-Path $f) {
        $text = [IO.File]::ReadAllLines($f)
        foreach ($rule in $RULES) {
            $hits = @($text | Where-Object { $_ -match $rule.rx })
            if ($hits.Count) {
                $found += "$($rule.what) x$($hits.Count)"
                if ($rule.code -and $suggest -notcontains $rule.code) { $suggest += $rule.code }
            }
        }
        $dhcp = ($text -match 'DHCPDISCOVER').Count; $offer = ($text -match 'DHCPOFFER|DHCPACK').Count
        if ($dhcp -gt 1 -and $offer -eq 0 -and $suggest -notcontains 'RC-L3-DHCP4-TIMEOUT') { $suggest += 'RC-L3-DHCP4-TIMEOUT' }
    }
    $agree = if (-not $p.Code -or $p.Result -eq 'PASS') { '' } elseif (@($suggest | Where-Object { $_ -match [regex]::Escape($p.Code) }).Count) { 'Yes' } elseif ($suggest.Count) { 'Check' } else { 'No evidence' }
    [pscustomobject][ordered]@{
        Device = $p.Device; Iteration = $p.Iteration; Started = $p.Started.ToString('yyyy-MM-dd HH:mm:ss'); Result = $p.Result; 'Fail stage' = $p.Stage
        'App root cause' = $p.Code; 'Log lines' = $counts[$k]; 'Evidence found' = ($found -join '; '); 'Log suggests' = ($suggest -join ', ')
        'Log agrees with app' = $agree; 'Iteration log' = (Split-Path $f -Leaf)
    }
}
$sumFile = Join-Path $OutDir 'evidence_summary.csv'
$summary | Export-Csv -LiteralPath $sumFile -NoTypeInformation -Encoding UTF8
foreach ($x in $summary) {
    $c = switch ($x.'Log agrees with app') { 'Yes' { 'Green' } 'Check' { 'Yellow' } 'No evidence' { 'DarkYellow' } default { 'Gray' } }
    Write-Host ("Iter {0,3}  {1,-5} app={2,-22} lines={3,-7} log says: {4}  [{5}]" -f $x.Iteration, $x.Result, $x.'App root cause', $x.'Log lines', $(if ($x.'Log suggests') { $x.'Log suggests' } else { '-' }), $x.'Log agrees with app') -ForegroundColor $c
}
Write-Host "Per-iteration logs + evidence_summary.csv in: $OutDir" -ForegroundColor Green
Write-Host "Tip: 'Check' means the log points elsewhere - open that iteration's .log and compare with the Proof column of the negative test plan." -ForegroundColor DarkGray
