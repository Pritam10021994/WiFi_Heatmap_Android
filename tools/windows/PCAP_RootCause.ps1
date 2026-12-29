<#
.SYNOPSIS
    Packet-level root cause for Test 3 (Wi-Fi connect-disconnect) and Test 4 (ONT boot-up cycle) on the Windows laptop.

.DESCRIPTION
    Reads the test's own result (.json, or the .csv) and the Wireshark captures in <run folder>\pcap,
    lines every iteration up with its packets and walks the layers in order:
        Wi-Fi 4-way handshake (EAPOL) -> DHCPv4 -> IPv6 (RS/RA, DHCPv6, DAD) -> DNS -> Internet (ICMP / TCP / NCSI)
    The first layer that breaks is the packet verdict. It is compared with the test's own fail stage and
    with the Windows event-log cause the test already decoded.

    Output in <run folder>\pcap_analysis\
        rootcause_summary.csv     one row per iteration and medium
        rootcause_report.html     the same + a packet timeline per iteration
        iterNNN_<medium>_<verdict>.pcapng   just that iteration's packets, ready for Wireshark

    Test 4: every boot is analysed (the boot timeline explains slow Internet even on PASS boots).
    Test 3: failed iterations only, unless -All.  Iteration pcaps: failed only, unless -All.

.EXAMPLE
    .\PCAP_RootCause.ps1 -RunDir "results\DESKTOP-PV3NG59_BOOT-20261229-153000"
.EXAMPLE
    .\PCAP_RootCause.ps1 -Csv run.csv -PcapDir D:\captures -All
#>
[CmdletBinding()]
param(
    [string]$RunDir = '',
    [string]$Json = '',
    [string]$Csv = '',
    [string]$PcapDir = '',
    [string]$OutDir = '',
    [switch]$All,
    [switch]$NoCut,
    [switch]$NoOpen,
    [int]$BeforeSec = 3
)
$ErrorActionPreference = 'Stop'
$AnalyzerVersion = '1.0.2'
$INV = [Globalization.CultureInfo]::InvariantCulture
. (Join-Path $PSScriptRoot 'Pcap_Tools.ps1')

function Say([string]$s, [string]$c = 'Gray') { Write-Host $s -ForegroundColor $c }
function F1($v) { if ($null -eq $v) { '' } else { ([double]$v).ToString('0.0', $INV) } }
function HtmlEnc([string]$s) { if ($null -eq $s) { return '' }; $s.Replace('&', '&amp;').Replace('<', '&lt;').Replace('>', '&gt;').Replace('"', '&quot;') }
function CsvCell($v) { $t = [string]$v; if ($t.IndexOfAny([char[]]@(',', '"', "`n", "`r")) -ge 0) { '"' + $t.Replace('"', '""') + '"' } else { $t } }
function NormMac([string]$m) { if (-not $m) { return '' }; ($m.Trim().ToLower() -replace '-', ':') }
function IsLocal4([string]$ip) { $ip -match '^(10\.|192\.168\.|172\.(1[6-9]|2\d|3[01])\.|169\.254\.|127\.|0\.|255\.|22[4-9]\.|23\d\.)' }
function IsLocal6([string]$ip) { $ip -match '^(?i)(fe[89ab][0-9a-f]:|f[cd][0-9a-f]{2}:|ff[0-9a-f]{2}:|::1$|::$)' }
function IsLocalIp([string]$ip) { if ($ip -match ':') { IsLocal6 $ip } else { IsLocal4 $ip } }
function ToMs([string]$s, [string]$dateHint = '') {
    if (-not $s) { return 0 }
    $fmts = [string[]]@('yyyy-MM-dd HH:mm:ss.fff', 'yyyy-MM-dd HH:mm:ss.f', 'yyyy-MM-dd HH:mm:ss', 'yyyy-MM-dd HH:mm', 'M/d/yyyy H:mm:ss', 'M/d/yyyy H:mm', 'd/M/yyyy H:mm:ss', 'dd-MM-yyyy HH:mm:ss', 'M/d/yyyy h:mm:ss tt', 'dd-MM-yyyy HH:mm')
    $d = [datetime]::MinValue
    if ([datetime]::TryParseExact($s.Trim(), $fmts, $INV, 0, [ref]$d)) { return [long]([DateTimeOffset]$d).ToUnixTimeMilliseconds() }
    if ($dateHint -and [datetime]::TryParseExact(($dateHint + ' ' + $s.Trim()), $fmts, $INV, 0, [ref]$d)) { return [long]([DateTimeOffset]$d).ToUnixTimeMilliseconds() }
    0
}
function Native([string]$exe, [string[]]$argv) {
    # Windows PowerShell 5.1 turns a native tool's stderr into an error record; with 'Stop' that aborts the script.
    $old = $ErrorActionPreference; $ErrorActionPreference = 'Continue'
    try { $o = & $exe @argv 2>$null; @($o | Where-Object { $_ -is [string] }) } catch { @() } finally { $ErrorActionPreference = $old }
}
function P($o, [string]$n) { if ($null -eq $o) { return $null }; $p = $o.PSObject.Properties[$n]; if ($p) { $p.Value } else { $null } }
function L([object]$v) { if ($null -eq $v -or "$v" -eq '') { 0 } else { [long][double]$v } }

# ------------------------------------------------------------------------------------------------ inputs
if ($RunDir) {
    $RunDir = (Resolve-Path -LiteralPath $RunDir.Trim('"', ' ')).Path.TrimEnd('\', '/')
    # the pcap\ or pcap_analysis\ subfolder (or any folder below the run) was given: walk up to the folder that holds the test result
    $probe = $RunDir
    for ($up = 0; $up -lt 3 -and $probe; $up++) {
        if (@(Get-ChildItem -LiteralPath $probe -File -ErrorAction SilentlyContinue | Where-Object { $_.Extension -in @('.json', '.csv') -and $_.Name -notmatch '^(progress|rootcause)' }).Count) { break }
        $probe = Split-Path $probe
    }
    if ($probe -and $probe -ne $RunDir) { Write-Host "Using the run folder $probe" -ForegroundColor DarkGray; $RunDir = $probe }
    if (-not $Json) { $j = Get-ChildItem -LiteralPath $RunDir -Filter '*.json' -File -ErrorAction SilentlyContinue | Where-Object { $_.Name -notmatch '^(progress|wlan)' } | Sort-Object Length -Descending | Select-Object -First 1; if ($j) { $Json = $j.FullName } }
    if (-not $Json -and -not $Csv) { $cc = Get-ChildItem -LiteralPath $RunDir -Filter '*.csv' -File | Where-Object { $_.Name -notmatch '^(progress|rootcause)' } | Select-Object -First 1; if ($cc) { $Csv = $cc.FullName } }
    if (-not $PcapDir) { $PcapDir = $RunDir }
}
if (-not $Json -and -not $Csv) { throw "No Test 3 / Test 4 result (.json / .csv) found in '$RunDir'. Give the run folder (DEVICE_CD-... or DEVICE_BOOT-...), the one that contains the pcap folder." }
if (-not $PcapDir) { $PcapDir = Split-Path $(if ($Json) { $Json } else { $Csv }) }
$baseDir = if ($RunDir) { $RunDir } else { Split-Path $(if ($Json) { $Json } else { $Csv }) }
if (-not $OutDir) { $OutDir = Join-Path $baseDir 'pcap_analysis' }
New-Item -ItemType Directory -Force -Path $OutDir | Out-Null

$ws = Find-Wireshark
if (-not $ws -or -not (Test-Path -LiteralPath $ws.Tshark)) { throw 'tshark not found. Install Wireshark (https://www.wireshark.org) and run again.' }

# ------------------------------------------------------------------------------------------------ iteration windows
# each window: Iter, Medium, Result, Stage, Reason, LogCause, From, To, Anchor, AnchorName, Mac, Ip4, Gw4, Ping4, Ping6
$WINS = New-Object Collections.ArrayList
$test = ''; $runId = ''; $device = ''
$STAGE3 = @{ NONE = ''; WIFI_OFF = 'Wi-Fi OFF'; WIFI_ON = 'Wi-Fi ON'; CONNECT = 'Auto-connect'; IPV4 = 'IPv4'; IPV6 = 'IPv6'; PING4 = 'Ping IPv4'; PING6 = 'Ping IPv6'; ABORTED = 'Aborted' }
$STAGE4 = @{ NONE = ''; DOWN = 'ONT power loss'; LINK = 'Link / Wi-Fi reconnect'; IPV4 = 'IPv4 (DHCP)'; IPV6 = 'IPv6'; INET4 = 'Internet IPv4'; INET6 = 'Internet IPv6'; PING4 = 'Ping IPv4'; PING6 = 'Ping IPv6'; ABORTED = 'Aborted' }
# app stage -> packet layer it belongs to
$STAGE_LAYER = @{ CONNECT = 'Wi-Fi'; LINK = 'Wi-Fi'; WIFI_ON = 'Wi-Fi'; IPV4 = 'DHCPv4'; IPV6 = 'IPv6'; INET4 = 'Internet'; INET6 = 'Internet'; PING4 = 'Internet'; PING6 = 'Internet' }

if ($Json) {
    $run = Get-Content -LiteralPath $Json -Raw -Encoding UTF8 | ConvertFrom-Json
    $runId = [string]$run.runId; $device = [string]$run.deviceName
    $its = @($run.iterations)
    if ($runId -like 'BOOT-*') {
        $test = 'Test 4'
        for ($k = 0; $k -lt $its.Count; $k++) {
            $it = $its[$k]
            $next = if ($k + 1 -lt $its.Count) { L $its[$k + 1].lossAt } else { 0 }
            $loss = L $it.lossAt; $t0 = L $it.t0; $end = L $it.endedAt
            if ($next -gt 0 -and ($end -eq 0 -or $end -gt $next)) { $end = $next }
            if ($end -le 0) { $end = $(if ($t0) { $t0 } else { $loss }) + 300000 }
            foreach ($mp in $it.media.PSObject.Properties) {
                $r = $mp.Value
                [void]$WINS.Add([pscustomobject]@{ Iter = [int]$it.index; Medium = [string]$mp.Name; Passed = [bool]$r.passed; Stage = [string]$r.failStage
                        StageText = $STAGE4[[string]$r.failStage]; Reason = [string]$r.reason; LogCause = [string]$r.logCause
                        From = $(if ($loss) { $loss } else { $t0 }) - $BeforeSec * 1000; To = $end + 1000
                        Anchor = $(if ($t0) { $t0 } else { $loss }); AnchorName = $(if ($t0) { 'ONT detected ON (T0)' } else { 'power loss' })
                        LossAt = $loss; Mac = (NormMac $r.mac); Ip4 = [string]$r.v4; Gw4 = [string]$r.gw4
                        Ping4 = [string](P $r.ping4 'target'); Ping6 = [string](P $r.ping6 'target')
                        AppInet4 = $(if ((L $r.inet4At) -and $t0) { ((L $r.inet4At) - $t0) / 1000.0 } else { $null }) })
            }
        }
    } else {
        $test = 'Test 3'
        for ($k = 0; $k -lt $its.Count; $k++) {
            $it = $its[$k]
            $st = L $it.startedAt; $on = L $it.wifiOnAt; $end = L $it.endedAt
            if ($end -le 0) { $end = $(if ($k + 1 -lt $its.Count) { L $its[$k + 1].startedAt } else { $st + 180000 }) }
            $lk = $it.link
            [void]$WINS.Add([pscustomobject]@{ Iter = [int]$it.index; Medium = 'WIFI'; Passed = [bool]$it.passed; Stage = [string]$it.failStage
                    StageText = $STAGE3[[string]$it.failStage]; Reason = [string]$it.reason; LogCause = [string]$it.logCause
                    From = $(if ($on) { $on } else { $st }) - $BeforeSec * 1000; To = $end + 1000
                    Anchor = $(if ($on) { $on } else { $st }); AnchorName = $(if ($on) { 'Wi-Fi ON command' } else { 'iteration start' })
                    LossAt = 0; Mac = (NormMac (P $lk 'clientMac')); Ip4 = [string](P $lk 'ipv4'); Gw4 = [string](P $lk 'gateway')
                    Ping4 = [string](P $it.ping4 'target'); Ping6 = [string](P $it.ping6 'target'); AppInet4 = $null })
        }
        $mac0 = (@($WINS | Where-Object { $_.Mac }) | Select-Object -First 1).Mac
        if ($mac0) { foreach ($w in $WINS) { if (-not $w.Mac) { $w.Mac = $mac0 } } }
    }
} else {
    # CSV fallback (second resolution)
    $lines = [IO.File]::ReadAllLines($Csv)
    $hi = -1; for ($i = 0; $i -lt $lines.Count; $i++) { if ($lines[$i] -match '^\uFEFF?"?(Run ID|Device)"?,' -and $lines[$i] -match '(^|,)"?Iteration"?(,|$)') { $hi = $i; break } }
    if ($hi -lt 0) { throw "No iteration table in $Csv" }
    $rows = @(($lines[$hi..($lines.Count - 1)] -join "`n") | ConvertFrom-Csv | Where-Object { $_.Iteration -match '^\d+$' })
    if ($rows.Count -and $rows[0].PSObject.Properties['Power loss at']) {
        $test = 'Test 4'
        $loss = @{}; foreach ($r in $rows) { $loss[[int]$r.Iteration] = ToMs $r.'Power loss at' }
        foreach ($r in $rows) {
            $i = [int]$r.Iteration; $l0 = $loss[$i]
            $t0 = ToMs $r.'ONT ON (T0)' $(if ($r.'Power loss at') { $r.'Power loss at'.Substring(0, 10) } else { '' })
            if ($t0 -and $l0 -and $t0 -lt $l0) { $t0 += 86400000 }
            $nx = if ($loss.ContainsKey($i + 1)) { $loss[$i + 1] } else { 0 }
            $med = if ($r.Medium -match 'Wi') { 'WIFI' } else { 'ETH' }
            [void]$WINS.Add([pscustomobject]@{ Iter = $i; Medium = $med; Passed = ($r.Result -eq 'PASS'); Stage = ''; StageText = $r.'Fail stage'; Reason = $r.Reason; LogCause = $r.'Lower-layer cause'
                    From = $l0 - $BeforeSec * 1000; To = $(if ($nx) { $nx } else { $l0 + 400000 }); Anchor = $(if ($t0) { $t0 } else { $l0 }); AnchorName = 'ONT detected ON (T0)'
                    LossAt = $l0; Mac = (NormMac $r.'Client MAC'); Ip4 = $r.IPv4; Gw4 = $r.'IPv4 gateway'; Ping4 = $r.'Ping4 target'; Ping6 = $r.'Ping6 target'
                    AppInet4 = $(if ($r.'Internet IPv4 (s)') { [double]::Parse($r.'Internet IPv4 (s)', $INV) } else { $null }) })
        }
    } else {
        $test = 'Test 3'
        $starts = @($rows | ForEach-Object { ToMs $_.Started })
        for ($k = 0; $k -lt $rows.Count; $k++) {
            $r = $rows[$k]; $s = $starts[$k]; $nx = if ($k + 1 -lt $rows.Count) { $starts[$k + 1] } else { $s + 180000 }
            [void]$WINS.Add([pscustomobject]@{ Iter = [int]$r.Iteration; Medium = 'WIFI'; Passed = ($r.Result -eq 'PASS'); Stage = ''; StageText = $r.'Fail stage'; Reason = $r.Reason; LogCause = $r.'Lower-layer cause'
                    From = $s - $BeforeSec * 1000; To = $nx; Anchor = $s; AnchorName = 'iteration start'; LossAt = 0; Mac = (NormMac $r.'Client MAC'); Ip4 = $r.IPv4; Gw4 = $r.Gateway
                    Ping4 = $r.'Ping4 target'; Ping6 = $r.'Ping6 target'; AppInet4 = $null })
        }
    }
    $runId = [string]$rows[0].'Run ID'; $device = [string]$rows[0].Device
    foreach ($w in $WINS) { if (-not $w.Stage) { foreach ($k in $STAGE4.Keys + $STAGE3.Keys) { if ($w.StageText -and ($STAGE4[$k] -eq $w.StageText -or $STAGE3[$k] -eq $w.StageText)) { $w.Stage = $k } } } }
}
if ($WINS.Count -eq 0) { throw 'No iterations found in the test result.' }
$analyse = @($WINS | Where-Object { $test -eq 'Test 4' -or $All -or -not $_.Passed })
$cut = @($WINS | Where-Object { -not $NoCut -and ($All -or -not $_.Passed) })
Say "=== Packet root cause - $test $runId ($($WINS.Count) iteration rows, analysing $($analyse.Count)) ===" 'Cyan'
if ($analyse.Count -eq 0) { Say 'Nothing to analyse: every iteration passed (use -All to analyse passed ones too).' 'Green'; return }

# ------------------------------------------------------------------------------------------------ capture files
$files = @(Get-ChildItem -LiteralPath $PcapDir -Recurse -File -ErrorAction SilentlyContinue | Where-Object { $_.Extension -in @('.pcapng', '.pcap', '.cap') -and $_.FullName -notlike "$OutDir*" -and $_.Name -notlike '.part*' })
if ($files.Count -eq 0) { throw "No .pcapng / .pcap files under $PcapDir" }
$caps = foreach ($f in $files) {
    $med = if ($f.Name -match '^(ETH|WIFI)_') { $Matches[1] } else { '*' }
    $a = 0.0; $e = 0.0
    try {
        $o = Native $ws.Capinfos @('-T', '-r', '-a', '-e', '-S', $f.FullName)
        $parts = (@($o) | Select-Object -Last 1) -split "`t"
        if ($parts.Count -ge 3) { $a = [double]::Parse($parts[1], $INV) * 1000; $e = [double]::Parse($parts[2], $INV) * 1000 }
    } catch { }
    [pscustomobject]@{ Path = $f.FullName; Name = $f.Name; Medium = $med; Start = $a; End = $e; Size = $f.Length }
}
$caps = @($caps | Sort-Object Start)
Say ("Captures: {0} file(s), {1:N1} MB" -f $caps.Count, (($caps | Measure-Object Size -Sum).Sum / 1MB)) 'DarkGray'

# ------------------------------------------------------------------------------------------------ one tshark pass per relevant file
$WANT = [ordered]@{
    t = 'frame.time_epoch'; src = 'eth.src'; dst = 'eth.dst'; ip4s = 'ip.src'; ip4d = 'ip.dst'; ip6s = 'ipv6.src'; ip6d = 'ipv6.dst'
    dhcp = 'dhcp.option.dhcp'; yi = 'dhcp.ip.your'; dsid = 'dhcp.option.dhcp_server_id'; dlease = 'dhcp.option.ip_address_lease_time'; dch = 'dhcp.hw.mac_addr'
    drouter = 'dhcp.option.router'; ddns = 'dhcp.option.domain_name_server'; dreq = 'dhcp.option.requested_ip_address'
    d6 = 'dhcpv6.msgtype'; arpop = 'arp.opcode'; arps = 'arp.src.proto_ipv4'; arpd = 'arp.dst.proto_ipv4'; arpsm = 'arp.src.hw_mac'
    icmpt = 'icmp.type'; icmpc = 'icmp.code'; i6t = 'icmpv6.type'; i6c = 'icmpv6.code'; ralife = 'icmpv6.nd.ra.router_lifetime'; raflag = 'icmpv6.nd.ra.flag'
    prefix = 'icmpv6.opt.prefix'; natgt = 'icmpv6.nd.na.target_address'; nstgt = 'icmpv6.nd.ns.target_address'
    dnsid = 'dns.id'; dnsr = 'dns.flags.response'; rcode = 'dns.flags.rcode'; qname = 'dns.qry.name'; qtype = 'dns.qry.type'; dnsa = 'dns.a'; dnsaaaa = 'dns.aaaa'
    hhost = 'http.host'; huri = 'http.request.uri'; hcode = 'http.response.code'; hloc = 'http.location'
    syn = 'tcp.flags.syn'; ack = 'tcp.flags.ack'; rst = 'tcp.flags.reset'; tsp = 'tcp.srcport'; tdp = 'tcp.dstport'
    eapol = 'eapol.type'; msgnr = 'wlan_rsna_eapol.keydes.msgnr'; sni = 'tls.handshake.extensions_server_name'
}
$known = @{}
try { foreach ($ln in (Native $ws.Tshark @('-G', 'fields'))) { $p = $ln.Split("`t"); if ($p.Count -ge 3 -and $p[0] -eq 'F') { $known[$p[2]] = 1 } } } catch { }
$FIELDS = [ordered]@{}; foreach ($k in $WANT.Keys) { if ($known.Count -eq 0 -or $known.ContainsKey($WANT[$k])) { $FIELDS[$k] = $WANT[$k] } }
$C = @{}; $ix = 0; foreach ($k in $FIELDS.Keys) { $C[$k] = $ix; $ix++ }
$DFILTER = 'dhcp || dhcpv6 || arp || icmp || icmpv6 || dns || eapol || http.request || http.response || (tcp.flags.syn == 1) || (tcp.flags.reset == 1) || (tls.handshake.type == 1)'
if ($known.Count -and -not $known.ContainsKey('dhcp.option.dhcp')) { $DFILTER = $DFILTER.Replace('dhcp ||', 'bootp ||') }

$need = @($caps | Where-Object { $cf = $_; @($analyse + $cut | Where-Object { ($cf.Medium -eq '*' -or $cf.Medium -eq $_.Medium) -and ($cf.End -eq 0 -or ($cf.Start -le $_.To -and $cf.End -ge $_.From)) }).Count -gt 0 })
$PK = @{}     # medium -> sorted list of string[] (col 't' converted to ms in a parallel array)
$PT = @{}
$fargs = @(); foreach ($v in $FIELDS.Values) { $fargs += @('-e', $v) }
$n = 0
foreach ($cf in $need) {
    $n++
    Write-Host ("  tshark [{0}/{1}] {2} ({3:N0} MB)" -f $n, $need.Count, $cf.Name, ($cf.Size / 1MB)) -ForegroundColor DarkGray
    $out = Native $ws.Tshark (@('-r', $cf.Path, '-n', '-Y', $DFILTER, '-T', 'fields', '-E', 'separator=/t', '-E', 'occurrence=f', '-E', 'quote=n') + $fargs)
    if (-not $PK.ContainsKey($cf.Medium)) { $PK[$cf.Medium] = New-Object Collections.Generic.List[object]; }
    foreach ($ln in @($out)) {
        if (-not $ln) { continue }
        $a = $ln.Split("`t")
        if ($a.Count -lt $FIELDS.Count) { $a = $a + (@('') * ($FIELDS.Count - $a.Count)) }
        $PK[$cf.Medium].Add($a)
    }
}
foreach ($m in @($PK.Keys)) {
    $arr = @($PK[$m] | Sort-Object { [double]::Parse($_[0], $INV) })
    $PK[$m] = $arr
    $PT[$m] = [double[]]@($arr | ForEach-Object { [double]::Parse($_[0], $INV) * 1000.0 })
}
function V($a, [string]$k) { if ($C.ContainsKey($k)) { $a[$C[$k]] } else { '' } }
function IsTrue([string]$s) { $s -eq '1' -or $s -eq 'True' -or $s -eq 'true' }
function LowerBound([double[]]$arr, [double]$x) { $lo = 0; $hi = $arr.Count; while ($lo -lt $hi) { $mid = [int][math]::Floor(($lo + $hi) / 2); if ($arr[$mid] -lt $x) { $lo = $mid + 1 } else { $hi = $mid } }; $lo }
function WindowPackets($w) {
    $res = New-Object Collections.Generic.List[object]
    foreach ($m in @($w.Medium, '*')) {
        if (-not $PK.ContainsKey($m)) { continue }
        $arr = $PK[$m]; $ts = $PT[$m]
        for ($i = (LowerBound $ts $w.From); $i -lt $ts.Count -and $ts[$i] -le $w.To; $i++) {
            $a = $arr[$i]
            if ($m -eq '*' -and $w.Mac) {      # pktmon / mixed capture: keep this client's frames + broadcast / multicast
                $s = V $a 'src'; $d = V $a 'dst'
                if ($s -ne $w.Mac -and $d -ne $w.Mac -and $d -notmatch '^(ff:ff:ff:ff:ff:ff|33:33:|01:00:5e:)') { continue }
            }
            $res.Add([pscustomobject]@{ ms = $ts[$i]; a = $a })
        }
    }
    @($res | Sort-Object ms)
}
function Covered($w) { @($caps | Where-Object { ($_.Medium -eq '*' -or $_.Medium -eq $w.Medium) -and $_.Start -le $w.To -and ($_.End -ge $w.From -or $_.End -eq 0) }).Count -gt 0 }

# ------------------------------------------------------------------------------------------------ analysis of one window
$D4 = @{ '1' = 'DISCOVER'; '2' = 'OFFER'; '3' = 'REQUEST'; '4' = 'DECLINE'; '5' = 'ACK'; '6' = 'NAK'; '7' = 'RELEASE'; '8' = 'INFORM' }
$D6 = @{ '1' = 'Solicit'; '2' = 'Advertise'; '3' = 'Request'; '4' = 'Confirm'; '5' = 'Renew'; '6' = 'Rebind'; '7' = 'Reply'; '8' = 'Release'; '9' = 'Decline'; '11' = 'Information-request' }
$RC = @{ '0' = 'NOERROR'; '1' = 'FORMERR'; '2' = 'SERVFAIL'; '3' = 'NXDOMAIN'; '4' = 'NOTIMP'; '5' = 'REFUSED' }
$U4 = @{ '0' = 'network unreachable'; '1' = 'host unreachable'; '3' = 'port unreachable'; '9' = 'network prohibited'; '10' = 'host prohibited'; '13' = 'administratively prohibited' }
$U6 = @{ '0' = 'no route to destination'; '1' = 'administratively prohibited'; '3' = 'address unreachable'; '4' = 'port unreachable'; '5' = 'source address failed policy'; '6' = 'reject route' }
$prevPrefix = @{}

function Analyse($w) {
    $wp = WindowPackets $w
    $rel = { param($ms) [math]::Round(($ms - $w.Anchor) / 1000.0, 1) }
    $mac = $w.Mac
    $F = New-Object Collections.ArrayList      # findings: sev (FAIL/WARN/INFO), layer, code, text
    $TL = New-Object Collections.ArrayList     # timeline: rel, text
    function Fd([string]$sev, [string]$layer, [string]$code, [string]$text) { [void]$F.Add([pscustomobject]@{ sev = $sev; layer = $layer; code = $code; text = $text }) }
    function T([double]$ms, [string]$text) { [void]$TL.Add([pscustomobject]@{ rel = (& $rel $ms); text = $text }) }

    $x = [ordered]@{ pkts = $wp.Count; ontMac = ''; ontIp = ''; ack = $null; offer = $null; firstDisc = $null; ra = $null; dnsOk = $null; inet = $null; ncsi = $null; ont1 = $null; prefix = '' }
    if (-not (Covered $w)) { Fd 'FAIL' 'Capture' 'NO-CAPTURE' 'No packet capture covers this iteration (capture not running then).' ; return [pscustomobject]@{ F = $F; TL = $TL; X = $x } }
    if ($wp.Count -eq 0) { Fd 'FAIL' 'Link' 'NO-TRAFFIC' 'Capture was running but the laptop sent / received no DHCP, ARP, DNS, IPv6 or ping traffic in this window: the link / Wi-Fi never came up.'; return [pscustomobject]@{ F = $F; TL = $TL; X = $x } }
    $fromClient = { param($a) (-not $mac) -or (V $a 'src') -eq $mac }

    # ---------- EAPOL (Wi-Fi 4-way handshake, visible when the Npcap driver passes it up)
    $m1 = 0; $m2 = 0; $m3 = 0; $m4 = 0
    foreach ($p in $wp) { $nr = V $p.a 'msgnr'; if ($nr) { switch ($nr) { '1' { $m1++ } '2' { $m2++ } '3' { $m3++ } '4' { $m4++ } }; if ($nr -eq '1' -and $m1 -eq 1) { T $p.ms 'EAPOL 4-way handshake message 1 from the ONT' }; if ($nr -eq '4' -and $m4 -eq 1) { T $p.ms 'EAPOL message 4 - Wi-Fi keys installed' } } }
    if ($m1 -gt 0 -and $m3 -eq 0) { Fd 'FAIL' 'Wi-Fi' 'RC-L2-HANDSHAKE' "4-way handshake never completed: ONT sent message 1 x$m1, laptop answered message 2 x$m2, ONT never sent message 3 -> the ONT rejected the laptop's key (wrong password, or WPA2/WPA3 / PMF mismatch)." }
    elseif ($m1 -gt 1) { Fd 'WARN' 'Wi-Fi' 'OBS-HANDSHAKE-RETRY' "4-way handshake needed $m1 attempts." }

    # ---------- DHCPv4
    $disc = 0; $req = 0; $offers = 0; $acks = 0; $naks = 0; $decl = 0; $clientAny = $false
    foreach ($p in $wp) {
        $t = V $p.a 'dhcp'; if (-not $t) { continue }
        $chaddr = NormMac (V $p.a 'dch'); if ($mac -and $chaddr -and $chaddr -ne $mac) { continue }
        $name = $D4[$t]; if (-not $name) { $name = "type $t" }
        switch ($t) {
            '1' { $disc++; $clientAny = $true; if ($null -eq $x.firstDisc) { $x.firstDisc = $p.ms }; if ($disc -le 3) { T $p.ms "DHCP DISCOVER from the laptop" } }
            '3' { $req++; $clientAny = $true; if ($null -eq $x.firstDisc) { $x.firstDisc = $p.ms }; if ($req -le 3) { T $p.ms "DHCP REQUEST for $(V $p.a 'dreq')$(if ($disc -eq 0) { ' (INIT-REBOOT: Windows asks for its cached address)' })" } }
            '2' { $offers++; if ($null -eq $x.offer) { $x.offer = $p.ms; $x.ontMac = V $p.a 'src'; $x.ontIp = (V $p.a 'dsid'); if (-not $x.ontIp) { $x.ontIp = V $p.a 'ip4s' } }; if ($offers -le 2) { T $p.ms "DHCP OFFER $(V $p.a 'yi') from $(V $p.a 'ip4s')" } }
            '5' { $acks++; if ($null -eq $x.ack) { $x.ack = $p.ms; if (-not $x.ontMac) { $x.ontMac = V $p.a 'src' }; if (-not $x.ontIp) { $x.ontIp = V $p.a 'dsid' }; T $p.ms "DHCP ACK $(V $p.a 'yi') lease $(V $p.a 'dlease') s, router $(V $p.a 'drouter'), DNS $(V $p.a 'ddns')" } }
            '6' { $naks++; T $p.ms "DHCP NAK from $(V $p.a 'ip4s')" }
            '4' { $decl++; T $p.ms "DHCP DECLINE from the laptop (address $(V $p.a 'dreq') already in use)" }
        }
    }
    if (-not $x.ontIp -and $w.Gw4) { $x.ontIp = $w.Gw4 }
    if ($naks) { Fd 'FAIL' 'DHCPv4' 'RC-L3-DHCP4-NAK' "ONT DHCP server answered NAK x$naks (it refused the address the laptop asked for)." }
    if ($decl) { Fd 'FAIL' 'DHCPv4' 'RC-L3-IP-CONFLICT' "Laptop DECLINED the offered address x$($decl): another device already uses it (IP conflict)." }
    if ($clientAny -and -not $acks -and -not $naks) {
        $span = if ($x.firstDisc) { [math]::Round(($wp[-1].ms - $x.firstDisc) / 1000.0, 0) } else { 0 }
        if ($offers) { Fd 'FAIL' 'DHCPv4' 'RC-L3-DHCP4-NOACK' "ONT OFFERED an address but never ACKed the laptop's REQUEST ($req request(s))." }
        else { Fd 'FAIL' 'DHCPv4' 'RC-L3-DHCP4-TIMEOUT' "ONT DHCP server silent: laptop sent $disc DISCOVER + $req REQUEST over $span s, no OFFER / ACK came back." }
    } elseif (-not $clientAny -and -not $acks -and $w.Stage -in @('IPV4', 'CONNECT', 'LINK')) {
        Fd 'FAIL' 'DHCPv4' 'NO-DHCP' 'Laptop sent no DHCP at all: the link / association never reached the IP stage.'
    }
    if ($x.ack -and $x.firstDisc) {
        $ask = & $rel $x.firstDisc; $got = & $rel $x.ack
        if (($x.ack - $x.firstDisc) -gt 8000) { Fd 'WARN' 'DHCPv4' 'OBS-DHCP-SLOW' "DHCP took $([math]::Round(($x.ack - $x.firstDisc) / 1000.0, 1)) s: laptop asked at +$(F1 $ask) s, ONT answered at +$(F1 $got) s (its DHCP server was not ready yet)." }
    }
    # ARP conflict: someone else claims the laptop's IPv4
    $ip4 = $w.Ip4; if (-not $ip4) { foreach ($p in $wp) { if ((V $p.a 'dhcp') -eq '5') { $ip4 = V $p.a 'yi'; break } } }
    foreach ($p in $wp) {
        if ((V $p.a 'arpop') -eq '2' -and $ip4 -and (V $p.a 'arps') -eq $ip4 -and $mac -and (NormMac (V $p.a 'arpsm')) -ne $mac) { Fd 'FAIL' 'DHCPv4' 'RC-L3-IP-CONFLICT' "Device $(V $p.a 'arpsm') answered ARP for the laptop's address $ip4 (IP conflict)."; break }
    }

    # ---------- IPv6
    $rs = 0; $raN = 0; $sol = 0; $adv = 0; $rep = 0; $life = $null; $flagM = $false; $flagO = $false; $pfx = ''
    $tent = @{}
    foreach ($p in $wp) {
        $t6 = V $p.a 'i6t'
        if ($t6 -eq '133' -and (& $fromClient $p.a)) { $rs++; if ($rs -le 2) { T $p.ms 'IPv6 Router Solicitation from the laptop' } }
        elseif ($t6 -eq '134') {
            $raN++
            if ($raN -eq 1) {
                $x.ra = $p.ms; $life = V $p.a 'ralife'; $pfx = V $p.a 'prefix'
                $fl = V $p.a 'raflag'; $fv = 0
                if ($fl -match '^0x([0-9a-fA-F]+)$') { $fv = [Convert]::ToInt32($Matches[1], 16) } elseif ($fl -match '^\d+$') { $fv = [int]$fl }
                $flagM = [bool]($fv -band 0x80); $flagO = [bool]($fv -band 0x40)
                T $p.ms "IPv6 Router Advertisement from $(V $p.a 'ip6s'): prefix $(if ($pfx) { $pfx } else { 'none' }), router lifetime $life s, M=$([int]$flagM) O=$([int]$flagO)"
            }
        }
        elseif ($t6 -eq '135' -and (V $p.a 'ip6s') -eq '::') { $tent[(V $p.a 'nstgt')] = $p.ms }
        elseif ($t6 -eq '136') { $tg = V $p.a 'natgt'; if ($tent.ContainsKey($tg) -and $mac -and (V $p.a 'src') -ne $mac) { Fd 'FAIL' 'IPv6' 'RC-L3-V6-DAD' "IPv6 duplicate address: $(V $p.a 'src') already uses $tg (DAD failed)." } }
        $m6 = V $p.a 'd6'
        if ($m6) {
            switch ($m6) { '1' { $sol++ } '2' { $adv++ } '7' { $rep++ } }
            if (($m6 -eq '1' -and $sol -le 2) -or ($m6 -eq '2' -and $adv -eq 1) -or ($m6 -eq '7' -and $rep -eq 1)) { T $p.ms "DHCPv6 $($D6[$m6])" }
        }
    }
    $x.prefix = $pfx
    if (-not $x.ontMac) { foreach ($p in $wp) { if ((V $p.a 'i6t') -eq '134' -or ((V $p.a 'arpop') -eq '2' -and $x.ontIp -and (V $p.a 'arps') -eq $x.ontIp)) { $x.ontMac = V $p.a 'src'; break } } }
    if ($x.ontMac) { foreach ($p in $wp) { if ((V $p.a 'src') -eq $x.ontMac) { $x.ont1 = $p.ms; T $p.ms 'First packet from the ONT'; break } } }
    $v6needed = $w.Stage -in @('IPV6', 'INET6', 'PING6')
    if ($rs -gt 0 -and $raN -eq 0) { Fd 'FAIL' 'IPv6' 'RC-L3-V6-NO-RA' "Laptop sent $rs Router Solicitation(s), the ONT sent no Router Advertisement -> no IPv6 address / gateway possible." }
    elseif ($raN -eq 0 -and $v6needed) { Fd 'FAIL' 'IPv6' 'RC-L3-V6-NO-RA' 'No IPv6 Router Advertisement from the ONT in this iteration.' }
    if ($raN -gt 0 -and "$life" -eq '0') { Fd 'FAIL' 'IPv6' 'RC-L3-V6-RA-LIFETIME0' 'ONT Router Advertisement has router lifetime 0: the ONT says it is NOT an IPv6 default router (its WAN IPv6 / delegated prefix is not up yet).' }
    if ($raN -gt 0 -and -not $pfx -and -not $flagM) { Fd 'FAIL' 'IPv6' 'RC-L3-V6-NO-PREFIX' 'Router Advertisement carries no prefix and M=0: the laptop cannot build a global IPv6 address.' }
    if ($sol -gt 0 -and $adv -eq 0 -and $rep -eq 0) { Fd $(if ($flagM -or $v6needed) { 'FAIL' } else { 'WARN' }) 'IPv6' 'RC-L3-DHCP6-TIMEOUT' "DHCPv6 server silent: $sol Solicit(s), no Advertise / Reply." }
    $pk6 = "$($w.Medium)"
    if ($pfx -and $prevPrefix.ContainsKey($pk6) -and $prevPrefix[$pk6] -ne $pfx) { Fd 'INFO' 'IPv6' 'OBS-PREFIX-CHANGED' "IPv6 prefix changed since the previous iteration: $($prevPrefix[$pk6]) -> $pfx (new delegated prefix from the WAN)." }
    if ($pfx) { $prevPrefix[$pk6] = $pfx }

    # ---------- DNS
    $q = @{}; $qN = 0; $ansOk = 0; $rcodes = @{}; $servers = @{}; $firstQ = $null
    foreach ($p in $wp) {
        $id = V $p.a 'dnsid'; if (-not $id) { continue }
        $isResp = IsTrue (V $p.a 'dnsr')
        $srvIp = if (V $p.a 'ip4s') { if ($isResp) { V $p.a 'ip4s' } else { V $p.a 'ip4d' } } else { if ($isResp) { V $p.a 'ip6s' } else { V $p.a 'ip6d' } }
        if ($srvIp -match '^(224\.0\.0\.251|ff02::fb|224\.0\.0\.252|ff02::1:3)$') { continue }      # mDNS / LLMNR
        if (-not $isResp) {
            if (-not (& $fromClient $p.a)) { continue }
            $key = "$id|$(V $p.a 'qname')"; if (-not $q.ContainsKey($key)) { $q[$key] = $p.ms; $qN++; $servers[$srvIp] = 1 + [int]$servers[$srvIp]; if ($null -eq $firstQ) { $firstQ = $p.ms; T $p.ms "First DNS query: $(V $p.a 'qname') -> $srvIp" } }
        } else {
            $rcd = V $p.a 'rcode'; $rcn = $RC[$rcd]; if (-not $rcn) { $rcn = "rcode $rcd" }
            $key = "$id|$(V $p.a 'qname')"; if ($q.ContainsKey($key)) { $q.Remove($key) }
            $rcodes[$rcn] = 1 + [int]$rcodes[$rcn]
            if ($rcd -eq '0' -and ((V $p.a 'dnsa') -or (V $p.a 'dnsaaaa'))) { $ansOk++; if ($null -eq $x.dnsOk) { $x.dnsOk = $p.ms; T $p.ms "First DNS answer: $(V $p.a 'qname') = $(V $p.a 'dnsa')$(V $p.a 'dnsaaaa') from $srvIp" } }
            elseif ($rcd -ne '0' -and $rcodes[$rcn] -eq 1) { T $p.ms "DNS $rcn for $(V $p.a 'qname') from $srvIp" }
        }
    }
    $unans = $q.Count; $srvTxt = (@($servers.Keys) -join ', ')
    if ($qN -gt 0 -and $ansOk -eq 0) {
        if ($rcodes['SERVFAIL']) { Fd 'FAIL' 'DNS' 'RC-WAN-DNS-SERVFAIL' "ONT DNS ($srvTxt) answered SERVFAIL x$($rcodes['SERVFAIL']): its upstream DNS is unreachable -> WAN not up." }
        elseif ($rcodes['REFUSED']) { Fd 'FAIL' 'DNS' 'RC-DNS-REFUSED' "DNS server $srvTxt REFUSED the queries x$($rcodes['REFUSED'])." }
        elseif ($unans -gt 0) { Fd 'FAIL' 'DNS' 'RC-WAN-DNS-NOANSWER' "$qN DNS quer$(if ($qN -eq 1) { 'y' } else { 'ies' }) to $srvTxt, none answered -> ONT DNS proxy not forwarding (WAN down) or DNS server unreachable." }
    } elseif ($ansOk -gt 0 -and $firstQ -and ($x.dnsOk - $firstQ) -gt 3000) {
        $bad = @(); foreach ($k in $rcodes.Keys) { if ($k -ne 'NOERROR') { $bad += "$k x$($rcodes[$k])" } }
        Fd 'WARN' 'DNS' 'OBS-DNS-LATE' "DNS started answering only at +$(F1 (& $rel $x.dnsOk)) s, $([math]::Round(($x.dnsOk - $firstQ) / 1000.0, 1)) s after the first query$(if ($bad.Count) { " (before that: $($bad -join ', '))" })."
    }

    # ---------- Internet: ICMP echo, unreachables, TCP, NCSI
    $echoReq = @{}; $echoRep = @{}; $unr = @{}; $synTo = @{}; $synAck = @{}; $rstFrom = @{}
    foreach ($p in $wp) {
        $a = $p.a; $it4 = V $a 'icmpt'; $it6 = V $a 'i6t'
        $dst = if (V $a 'ip4d') { V $a 'ip4d' } else { V $a 'ip6d' }; $src = if (V $a 'ip4s') { V $a 'ip4s' } else { V $a 'ip6s' }
        if ($it4 -eq '8' -or $it6 -eq '128') { if (& $fromClient $a) { $echoReq[$dst] = 1 + [int]$echoReq[$dst] } }
        elseif ($it4 -eq '0' -or $it6 -eq '129') {
            $echoRep[$src] = 1 + [int]$echoRep[$src]
            if (-not (IsLocalIp $src) -and $null -eq $x.inet) { $x.inet = $p.ms; T $p.ms "First ping reply from the Internet ($src)" }
        }
        elseif (($it4 -eq '3' -and $src -ne $ip4) -or ($it6 -eq '1')) {
            $txt = if ($it4 -eq '3') { $U4[(V $a 'icmpc')] } else { $U6[(V $a 'i6c')] }; if (-not $txt) { $txt = "code $(V $a 'icmpc')$(V $a 'i6c')" }
            $k = "$src|$txt"; $unr[$k] = 1 + [int]$unr[$k]; if ($unr[$k] -eq 1) { T $p.ms "ICMP $txt from $src" }
        }
        if (IsTrue (V $a 'syn')) {
            if (-not (IsTrue (V $a 'ack'))) { if ((& $fromClient $a) -and -not (IsLocalIp $dst)) { $synTo["$dst`:$(V $a 'tdp')"] = 1 + [int]$synTo["$dst`:$(V $a 'tdp')"] } }
            elseif (-not (IsLocalIp $src)) { $synAck["$src`:$(V $a 'tsp')"] = 1; if ($null -eq $x.inet) { $x.inet = $p.ms; T $p.ms "First TCP connection to the Internet ($src port $(V $a 'tsp'))" } }
        }
        if ((IsTrue (V $a 'rst')) -and -not (& $fromClient $a)) { $rstFrom[$src] = 1 + [int]$rstFrom[$src] }
        $hc = V $a 'hcode'
        if ((V $a 'hhost') -match 'msftconnecttest|msftncsi') { if (-not $x.ncsiAsked) { $x.ncsiAsked = $p.ms } }
        if ($hc) {
            if ($hc -eq '200' -and $null -eq $x.ncsi -and $x.ncsiAsked) { $x.ncsi = $p.ms; T $p.ms 'NCSI probe (msftconnecttest) answered 200 - Windows sees Internet' }
            elseif ($hc -match '^30[1278]$') { Fd 'WARN' 'Internet' 'OBS-HTTP-REDIRECT' "HTTP redirect $hc to $(V $a 'hloc') - ONT / ISP landing page or captive portal intercepting the NCSI probe." }
        }
    }
    foreach ($k in $unr.Keys) {
        $src, $txt = $k.Split('|', 2)
        $sev = if ($null -eq $x.inet) { 'FAIL' } else { 'WARN' }
        Fd $sev 'Internet' 'RC-WAN-UNREACHABLE' "$src answered '$txt' x$($unr[$k]) -> $(if ($src -eq $x.ontIp -or (IsLocalIp $src)) { 'the ONT has no WAN route yet (WAN session down)' } else { 'a router on the path rejects the traffic' })."
    }
    $inetTargets = @($echoReq.Keys | Where-Object { -not (IsLocalIp $_) })
    foreach ($tg in $inetTargets) { if (-not $echoRep[$tg]) { Fd $(if ($null -eq $x.inet) { 'FAIL' } else { 'WARN' }) 'Internet' 'RC-WAN-NOREPLY' "Ping to $tg x$($echoReq[$tg]) - no reply at all." } }
    $lanT = @($echoReq.Keys | Where-Object { IsLocalIp $_ -and $_ -notmatch '^(ff|22[4-9]|23)' })
    foreach ($tg in $lanT) { if (-not $echoRep[$tg]) { Fd 'FAIL' 'LAN' 'RC-LAN-NOREPLY' "Ping to the ONT / LAN address $tg x$($echoReq[$tg]) - no reply (ONT LAN side not answering)." } }
    $deadSyn = @($synTo.Keys | Where-Object { -not $synAck.ContainsKey($_) })
    if ($deadSyn.Count -gt 0 -and $null -eq $x.inet) { Fd 'FAIL' 'Internet' 'RC-WAN-TCP-NOANSWER' "TCP connections to the Internet not answered ($(@($deadSyn | Select-Object -First 3) -join ', ')$(if ($deadSyn.Count -gt 3) { ', ...' }))." }
    if ($null -eq $x.inet -and $x.ncsi) { $x.inet = $x.ncsi }
    if ($null -eq $x.inet -and $x.dnsOk -and $x.dnsOk -gt 0) { $x.inet = $x.dnsOk }
    if ($x.ack -and $x.inet -and ($x.inet - $x.ack) -gt 10000) {
        $why = @(); foreach ($fi in $F) { if ($fi.layer -in @('DNS', 'Internet') -and $fi.code -notlike 'OBS-HTTP*') { $why += $fi.code } }
        Fd 'WARN' 'Internet' 'OBS-WAN-LATE' "LAN was ready at +$(F1 (& $rel $x.ack)) s (DHCPACK) but the first Internet answer came at +$(F1 (& $rel $x.inet)) s: the ONT WAN came up $([math]::Round(($x.inet - $x.ack) / 1000.0, 1)) s after its LAN$(if ($why.Count) { " ($(($why | Select-Object -Unique) -join ', ') until then)" })."
    }
    [pscustomobject]@{ F = $F; TL = @($TL | Sort-Object rel); X = $x }
}

# ------------------------------------------------------------------------------------------------ run it
$LAYER_ORDER = @('Capture', 'Link', 'Wi-Fi', 'LAN', 'DHCPv4', 'IPv6', 'DNS', 'Internet')
$results = New-Object Collections.ArrayList
foreach ($w in ($analyse | Sort-Object Iter, Medium)) {
    $r = Analyse $w
    $fails = @($r.F | Where-Object { $_.sev -eq 'FAIL' })
    # the app checks IPv4 before IPv6: when the app failed on an IPv4-side stage, prefer the IPv4-side packet finding
    $order = $LAYER_ORDER
    $first = $null
    foreach ($ly in $order) { $first = @($fails | Where-Object { $_.layer -eq $ly }) | Select-Object -First 1; if ($first) { break } }
    if (-not $first) {
        foreach ($code in @('OBS-WAN-LATE', 'OBS-DNS-LATE', 'RC-WAN-UNREACHABLE', 'RC-WAN-NOREPLY', 'OBS-HTTP-REDIRECT', 'OBS-DHCP-SLOW', 'OBS-HANDSHAKE-RETRY')) {
            $first = @($r.F | Where-Object { $_.code -eq $code }) | Select-Object -First 1; if ($first) { break }
        }
    }
    $appLayer = $STAGE_LAYER[$w.Stage]
    if ($first -and $appLayer) { $same = @($fails | Where-Object { $_.layer -eq $appLayer }) | Select-Object -First 1; if ($same) { $first = $same } }
    $agree = if ($w.Passed) { $(if ($first -and $first.sev -eq 'FAIL') { 'App PASS, packets show a problem' } elseif ($first) { 'App PASS, packets show a delay' } else { '' }) }
             elseif (-not $first) { 'No packet evidence' }
             elseif ($appLayer -and $first.layer -eq $appLayer) { 'Yes' }
             elseif ($first.layer -in @('Capture')) { 'No capture' }
             else { "Differs (packets: $($first.layer))" }
    $x = $r.X
    $rel = { param($ms) if ($ms) { F1 (($ms - $w.Anchor) / 1000.0) } else { '' } }
    $tag = if ($first) { $first.code } elseif ($w.Passed) { 'OK' } else { 'UNKNOWN' }
    [void]$results.Add([pscustomobject][ordered]@{
            Iteration = $w.Iter; Medium = $(if ($w.Medium -eq 'ETH') { 'Ethernet' } else { 'Wi-Fi' }); Result = $(if ($w.Passed) { 'PASS' } else { 'FAIL' })
            'App fail stage' = $w.StageText; 'App reason' = $w.Reason; 'Windows event cause' = $w.LogCause
            'Packet verdict' = $(if ($first) { $first.text } elseif ($w.Passed) { 'No problem seen in the packets' } else { 'Packets show nothing abnormal in this window' })
            'Root cause code' = $(if ($first) { $first.code } else { '' }); 'Blocking layer' = $(if ($first) { $first.layer } else { '' }); 'Packets agree with app' = $agree
            ('Time zero') = $w.AnchorName
            'First ONT packet (s)' = (& $rel $x.ont1); 'DHCP ACK (s)' = (& $rel $x.ack); 'IPv6 RA (s)' = (& $rel $x.ra); 'First DNS answer (s)' = (& $rel $x.dnsOk); 'First Internet answer (s)' = (& $rel $x.inet)
            'NCSI 200 (s)' = (& $rel $x.ncsi); 'IPv6 prefix' = $x.prefix; 'Packets used' = $x.pkts
            'Other findings' = ((@($r.F | Where-Object { $_ -ne $first }) | ForEach-Object { "[$($_.sev)] $($_.text)" }) -join ' | ')
            'Iteration pcap' = ''; _w = $w; _tl = $r.TL; _f = $r.F; _tag = $tag })
    $col = if ($w.Passed -and (-not $first -or $first.sev -eq 'INFO')) { 'Green' } elseif ($w.Passed) { 'Yellow' } elseif ($agree -eq 'Yes') { 'Red' } else { 'Magenta' }
    Say ("  iter {0,3} {1,-8} {2,-4} {3}" -f $w.Iter, $results[-1].Medium, $results[-1].Result, $(if ($first) { "$($first.code): $($first.text)" } else { $results[-1].'Packet verdict' })) $col
}

# ------------------------------------------------------------------------------------------------ per-iteration pcaps
if ($cut.Count -and (Test-Path -LiteralPath $ws.Editcap)) {
    foreach ($w in $cut) {
        $res = @($results | Where-Object { $_._w -eq $w }) | Select-Object -First 1
        $tag = if ($res) { $res._tag } else { $(if ($w.Passed) { 'PASS' } else { 'FAIL' }) }
        $name = 'iter{0:000}_{1}_{2}.pcapng' -f $w.Iter, $w.Medium, ($tag -replace '[^A-Za-z0-9-]+', '_')
        $outF = Join-Path $OutDir $name
        $srcs = @($caps | Where-Object { ($_.Medium -eq '*' -or $_.Medium -eq $w.Medium) -and $_.Start -le $w.To -and ($_.End -ge $w.From -or $_.End -eq 0) })
        if ($srcs.Count -eq 0) { continue }
        $a = [DateTimeOffset]::FromUnixTimeMilliseconds([long]$w.From).LocalDateTime.ToString('yyyy-MM-dd HH:mm:ss', $INV)
        $b = [DateTimeOffset]::FromUnixTimeMilliseconds([long]$w.To + 1000).LocalDateTime.ToString('yyyy-MM-dd HH:mm:ss', $INV)
        $parts = @(); $j = 0
        foreach ($s in $srcs) { $j++; $tmp = Join-Path $OutDir (".part{0}_{1}.pcapng" -f $j, [guid]::NewGuid().ToString('N').Substring(0, 6)); [void](Native $ws.Editcap @('-A', $a, '-B', $b, $s.Path, $tmp)); if (Test-Path -LiteralPath $tmp) { $parts += $tmp } }
        if ($parts.Count -eq 1) { Move-Item -LiteralPath $parts[0] -Destination $outF -Force }
        elseif ($parts.Count -gt 1) { [void](Native $ws.Mergecap (@('-w', $outF) + $parts)); $parts | ForEach-Object { Remove-Item -LiteralPath $_ -ErrorAction SilentlyContinue } }
        if ($res -and (Test-Path -LiteralPath $outF)) { $res.'Iteration pcap' = $name }
    }
}

# ------------------------------------------------------------------------------------------------ CSV
$cols = @($results[0].PSObject.Properties.Name | Where-Object { $_ -notlike '_*' })
$sb = New-Object Text.StringBuilder
[void]$sb.Append("Packet root cause,$test,$(CsvCell $runId),$(CsvCell $device),PCAP_RootCause.ps1 v$AnalyzerVersion`r`n`r`n")
[void]$sb.Append((($cols | ForEach-Object { CsvCell $_ }) -join ',')).Append("`r`n")
foreach ($r in $results) { [void]$sb.Append((($cols | ForEach-Object { CsvCell $r.$_ }) -join ',')).Append("`r`n") }
$csvOut = Join-Path $OutDir 'rootcause_summary.csv'
[IO.File]::WriteAllText($csvOut, $sb.ToString(), (New-Object Text.UTF8Encoding $true))

# ------------------------------------------------------------------------------------------------ HTML
$h = New-Object Text.StringBuilder
function A([string]$s) { [void]$h.Append($s).Append("`n") }
A '<!DOCTYPE html><html><head><meta charset="utf-8"><title>Packet root cause</title><style>'
A 'body{font-family:Segoe UI,Arial,sans-serif;margin:24px;color:#1f2328;background:#fff}h1{font-size:22px;margin:0 0 4px}h2{font-size:17px;margin:28px 0 8px}'
A '.sub{color:#59636e;font-size:13px}table{border-collapse:collapse;width:100%;font-size:12.5px;margin-top:8px}th,td{border:1px solid #d1d9e0;padding:5px 7px;text-align:left;vertical-align:top}'
A 'th{background:#f6f8fa;font-weight:600}.FAIL{color:#b42318;font-weight:600}.PASS{color:#1a7f37;font-weight:600}.WARN{color:#9a6700}.INFO{color:#59636e}'
A '.card{border:1px solid #d1d9e0;border-radius:8px;padding:12px 14px;margin:12px 0}.tl td:first-child{width:70px;text-align:right;font-variant-numeric:tabular-nums}.k{display:inline-block;margin-right:16px}'
A '.agree{font-size:12px;padding:1px 6px;border-radius:10px;background:#eef1f4}.bar{display:flex;gap:14px;flex-wrap:wrap;margin:10px 0}.tile{border:1px solid #d1d9e0;border-radius:8px;padding:8px 12px;min-width:120px}.tile b{font-size:20px;display:block}'
A '</style></head><body>'
A "<h1>Packet root cause &middot; $test</h1><div class='sub'>Run $(HtmlEnc $runId) &middot; $(HtmlEnc $device) &middot; $($results.Count) iteration row(s) analysed &middot; $($caps.Count) capture file(s) &middot; PCAP_RootCause.ps1 v$AnalyzerVersion &middot; generated $((Get-Date).ToString('yyyy-MM-dd HH:mm'))</div>"
$byCode = $results | Where-Object { $_.'Root cause code' } | Group-Object 'Root cause code' | Sort-Object Count -Descending
A "<div class='bar'><div class='tile'><b>$(@($results | Where-Object { $_.Result -eq 'FAIL' }).Count)</b>failed rows</div><div class='tile'><b>$(@($results | Where-Object { $_.'Packets agree with app' -eq 'Yes' }).Count)</b>packets confirm the app</div><div class='tile'><b>$(@($results | Where-Object { $_.'Packets agree with app' -like 'Differs*' }).Count)</b>packets point elsewhere</div>"
foreach ($g in ($byCode | Select-Object -First 4)) { A "<div class='tile'><b>$($g.Count)</b>$(HtmlEnc $g.Name)</div>" }
A '</div>'
A '<h2>Summary</h2><table><tr><th>#</th><th>Medium</th><th>Result</th><th>App stage / reason</th><th>Packet verdict</th><th>Agrees</th><th>ONT 1st pkt</th><th>DHCP ACK</th><th>RA</th><th>DNS ok</th><th>Internet</th></tr>'
foreach ($r in $results) {
    A ("<tr><td><a href='#i{0}{1}'>{0}</a></td><td>{1}</td><td class='{2}'>{2}</td><td>{3}</td><td>{4}</td><td>{5}</td><td>{6}</td><td>{7}</td><td>{8}</td><td>{9}</td><td>{10}</td></tr>" -f `
            $r.Iteration, $r.Medium, $r.Result, (HtmlEnc (($r.'App fail stage', $r.'App reason') -join ' ').Trim()), (HtmlEnc $r.'Packet verdict'), $(if ($r.'Packets agree with app') { "<span class='agree'>$(HtmlEnc $r.'Packets agree with app')</span>" }),
            $r.'First ONT packet (s)', $r.'DHCP ACK (s)', $r.'IPv6 RA (s)', $r.'First DNS answer (s)', $r.'First Internet answer (s)')
}
A '</table><div class="sub">Times in seconds from time zero: ONT detected ON (Test 4) or the Wi-Fi ON command (Test 3).</div>'
A '<h2>Iterations</h2>'
foreach ($r in $results) {
    A "<div class='card' id='i$($r.Iteration)$($r.Medium)'><b>Iteration $($r.Iteration) &middot; $($r.Medium) &middot; <span class='$($r.Result)'>$($r.Result)</span></b> $(if ($r.'Packets agree with app') { "<span class='agree'>$(HtmlEnc $r.'Packets agree with app')</span>" })"
    if ($r.'App reason' -or $r.'App fail stage') { A "<div class='sub'>App: $(HtmlEnc $r.'App fail stage') - $(HtmlEnc $r.'App reason')</div>" }
    if ($r.'Windows event cause') { A "<div class='sub'>Windows event log: $(HtmlEnc $r.'Windows event cause')</div>" }
    if ($r.'Iteration pcap') { A "<div class='sub'>Packets: <code>$(HtmlEnc $r.'Iteration pcap')</code></div>" }
    A '<ul>'
    foreach ($f in $r._f) { A "<li class='$($f.sev)'>[$($f.sev)] $(HtmlEnc $f.layer): $(HtmlEnc $f.text)</li>" }
    if (@($r._f).Count -eq 0) { A "<li class='PASS'>No problem seen in the packets.</li>" }
    A '</ul><table class="tl"><tr><th>+s</th><th>Packet event</th></tr>'
    foreach ($e in @($r._tl | Select-Object -First 45)) { A "<tr><td>$(F1 $e.rel)</td><td>$(HtmlEnc $e.text)</td></tr>" }
    A '</table></div>'
}
A '<h2>How to read this</h2><div class="sub">Layers are checked in order: capture coverage, link, Wi-Fi 4-way handshake (EAPOL), LAN, DHCPv4, IPv6 (RS/RA, DHCPv6, DAD), DNS, Internet (ping, TCP, NCSI).'
A ' The first layer that fails is the packet verdict. "Differs" means the app stopped at another stage than where the packets break: open that iteration pcap in Wireshark.'
A ' Wi-Fi management frames (association, deauth reason codes) are not visible to a normal Windows capture; for those the Windows event cause column is the evidence.</div>'
A '</body></html>'
$htmlOut = Join-Path $OutDir 'rootcause_report.html'
[IO.File]::WriteAllText($htmlOut, $h.ToString(), (New-Object Text.UTF8Encoding $false))

Say ''
Say "Report : $htmlOut" 'Green'
Say "Summary: $csvOut" 'Green'
if (@($results | Where-Object { $_.'Iteration pcap' }).Count) { Say "Iteration pcaps in: $OutDir" 'Green' }
if (-not $NoOpen -and [Environment]::UserInteractive -and $env:OS -eq 'Windows_NT') { try { Invoke-Item $htmlOut } catch { } }
[pscustomobject]@{ Html = $htmlOut; Csv = $csvOut; Rows = $results.Count; Failed = @($results | Where-Object { $_.Result -eq 'FAIL' }).Count }
