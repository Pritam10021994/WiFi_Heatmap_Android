<#
.SYNOPSIS
    Test Case 3 for a Windows laptop: Wi-Fi Connect–Disconnect with data ping.
    Same steps and the same KPIs as the ONT WiFi Heatmap Android app (CSV with the same 56 columns,
    PDF summary, lower-layer cause, Google-Sheet sync with the same Apps Script).

.DESCRIPTION
    Agenda (per iteration):
      1. Baseline – laptop connected to the ONT SSID (profile set to "Connect automatically").
      2. Wi-Fi OFF  – disable the Wi-Fi adapter, confirm it is off, hold for -OffSeconds.
      3. Wi-Fi ON   – enable the adapter, time to radio up and to auto-connect to the same SSID.
      4. IP         – time to IPv4 (DHCPv4, not APIPA) and global IPv6 (SLAAC / DHCPv6);
                      "Validated" = Windows NCSI reports Internet.
      5. Ping       – wait -PrePingDelaySec, ping IPv4 target, wait -PingGapSec, ping IPv6 target
                      (ICMP / TCP / HTTP / HTTPS, bound to the Wi-Fi source address).
      6. Failure    – reason + exact lower-layer cause from the Windows event logs
                      (WLAN-AutoConfig, DHCP / DHCPv6 client, NCSI).
    Outputs (results\<PC>_<RunId>\): CSV, HTML + PDF report, lower-layer .log, run JSON,
    optional packet capture (.pcapng via pktmon) and the Windows WLAN report.

    Run as Administrator (adapter enable/disable needs it). Easiest: double-click Run_Test3.bat.

.EXAMPLE
    .\WiFi_ConnDisc_Test.ps1                                   # interactive: asks for the main settings
.EXAMPLE
    .\WiFi_ConnDisc_Test.ps1 -Iterations 50 -OffSeconds 10 -OntModel HG8145X6 -OntFirmware V5R021 -Capture
.EXAMPLE
    .\WiFi_ConnDisc_Test.ps1 -PingType TCP -Port 443 -PingIpVersion IPV4
.EXAMPLE
    .\WiFi_ConnDisc_Test.ps1 -Demo                             # sample report without touching Wi-Fi
#>
[CmdletBinding()]
param(
    # ---------------- test (same names / defaults as the Android app)
    [int]$Iterations = 10,                 # 0 = until Ctrl+C
    [int]$OffSeconds = 10,
    [int]$GapSeconds = 5,
    [int]$ConnectTimeoutSec = 60,
    [int]$IpTimeoutSec = 30,
    [int]$PrePingDelaySec = 5,
    [int]$PingGapSec = 5,
    [switch]$Ipv6Optional,                 # IPv6 missing = warning instead of FAIL
    # ---------------- ping settings
    [ValidateSet('AUTO', 'IPV4', 'IPV6')][string]$PingIpVersion = 'AUTO',
    [ValidateSet('ICMP', 'TCP', 'HTTP', 'HTTPS')][string]$PingType = 'ICMP',
    [string]$Ipv4Target = '8.8.8.8',
    [string]$Ipv6Target = '2001:4860:4860::8888',
    [int]$PingCount = 5,
    [int]$PingIntervalMs = 500,
    [int]$PingTimeoutMs = 2000,
    [int]$PingGeneralTimeoutSec = 0,       # 0 = infinite
    [int]$PacketSize = 0,                  # ICMP only, 0 = auto (56 bytes, same as Android)
    [int]$Ttl = 0,                         # ICMP only, 0 = auto
    [ValidateSet('DONT', 'DO', 'WANT')][string]$DontFragment = 'DONT',   # ICMP only
    [int]$Port = 0,                        # TCP/HTTP/HTTPS, 0 = 80 / 443
    [switch]$RefusedNotReached,            # TCP: do NOT count ECONNREFUSED as reached
    [switch]$NoResolve,                    # targets must be IP addresses
    # ---------------- details
    [string]$OntModel = '',
    [string]$OntFirmware = '',
    [string]$OntSerial = '',
    [string]$Tester = $env:USERNAME,
    [string]$DeviceName = $env:COMPUTERNAME,
    [string]$Adapter = '',                 # Wi-Fi adapter name, auto-detected when empty
    [string]$OutDir = '',
    # ---------------- extras
    [switch]$Capture,                      # packet capture: Wireshark dumpcap (pktmon when Wireshark is missing) + packet root cause
    [int]$SnapLen = 1024,                  # bytes kept per packet (0 = full packets)
    [switch]$NoWlanReport,
    [switch]$NoPdf,
    [string]$Browser = '',                 # Edge / Chrome path for the PDF (auto)
    [string]$ScriptUrl = '',               # Apps Script web-app URL → sync to Google Sheet + Drive
    [string]$ApiKey = '',
    [switch]$Demo                          # synthetic run → sample CSV / PDF, no Wi-Fi changes
)

$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot 'Pcap_Tools.ps1')
[Threading.Thread]::CurrentThread.CurrentCulture = [Globalization.CultureInfo]::InvariantCulture
$INV = [Globalization.CultureInfo]::InvariantCulture
$ScriptVersion = '1.1.0'   # 1.1.0: Wireshark capture + packet root cause (PCAP_RootCause.ps1)
$IsWin = ($env:OS -eq 'Windows_NT')
if (-not $OutDir) { $OutDir = Join-Path $PSScriptRoot 'results' }

# ===================================================================================== basics
function NowMs { [DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds() }
function Fmt([long]$ms) { if ($ms -gt 0) { [DateTimeOffset]::FromUnixTimeMilliseconds($ms).LocalDateTime.ToString('yyyy-MM-dd HH:mm:ss') } else { '' } }
function R1($v) { if ($null -eq $v) { return $null }; return [math]::Round([double]$v, 1) }
function AvgL($list) { $a = @($list | Where-Object { $null -ne $_ }); if ($a.Count -eq 0) { return $null }; return [long][math]::Round(($a | Measure-Object -Average).Average) }
function MinOf($list) { $a = @($list | Where-Object { $null -ne $_ }); if ($a.Count -eq 0) { return $null }; return ($a | Measure-Object -Minimum).Minimum }
function MaxOf($list) { $a = @($list | Where-Object { $null -ne $_ }); if ($a.Count -eq 0) { return $null }; return ($a | Measure-Object -Maximum).Maximum }
function Say([string]$t, [string]$c = 'Gray') { Write-Host $t -ForegroundColor $c }
function OneLine([string]$s, [int]$max = 300) { $x = ($s -replace '\s*[\r\n]+\s*', ' | ').Trim(); if ($x.Length -gt $max) { $x.Substring(0, $max) + '...' } else { $x } }
function Ternary($c, $a, $b) { if ($c) { $a } else { $b } }

$STAGE = @{ NONE = '—'; WIFI_OFF = 'Wi-Fi OFF'; WIFI_ON = 'Wi-Fi ON'; CONNECT = 'Auto-connect'; IPV4 = 'IPv4'; IPV6 = 'IPv6'; PING4 = 'Ping IPv4'; PING6 = 'Ping IPv6'; ABORTED = 'Aborted' }

# ===================================================================================== config (CdConfig names)
$Cfg = [ordered]@{
    offSeconds = $OffSeconds; iterations = $Iterations; gapSeconds = $GapSeconds
    connectTimeoutSec = $ConnectTimeoutSec; ipTimeoutSec = $IpTimeoutSec
    pingCount = [math]::Max(1, [math]::Min(100, $PingCount)); pingTimeoutMs = $PingTimeoutMs; pingIntervalMs = $PingIntervalMs
    ipv4Target = $Ipv4Target; ipv6Target = $Ipv6Target; requireIpv6 = (-not $Ipv6Optional)
    prePingDelaySec = $PrePingDelaySec; pingGapSec = $PingGapSec
    pingIpVersion = $PingIpVersion; pingType = $PingType; pingGeneralTimeoutSec = $PingGeneralTimeoutSec
    pingPacketSize = [math]::Max(0, [math]::Min(65000, $PacketSize)); pingTtl = [math]::Max(0, [math]::Min(255, $Ttl)); pingDf = $DontFragment
    pingPort = $Port; pingRefusedAsReached = (-not $RefusedNotReached); pingResolveNames = (-not $NoResolve)
}
function PingV4 { $Cfg.pingIpVersion -ne 'IPV6' }
function PingV6 { $Cfg.pingIpVersion -ne 'IPV4' }
function EffPort { if ($Cfg.pingPort -gt 0) { $Cfg.pingPort } elseif ($Cfg.pingType -eq 'HTTPS') { 443 } else { 80 } }
function PingDescribe {
    $s = $Cfg.pingType
    if ($Cfg.pingType -ne 'ICMP') { $s += " :$(EffPort)" }
    $s += ' · ' + $(switch ($Cfg.pingIpVersion) { 'IPV4' { 'IPv4 only' } 'IPV6' { 'IPv6 only' } default { 'IPv4+IPv6' } })
    $s += " · x$($Cfg.pingCount) every $($Cfg.pingIntervalMs) ms · timeout $($Cfg.pingTimeoutMs) ms"
    $s += ' · session ' + $(if ($Cfg.pingGeneralTimeoutSec -eq 0) { '∞' } else { "$($Cfg.pingGeneralTimeoutSec)s" })
    if ($Cfg.pingType -eq 'ICMP') {
        $s += ' · size ' + $(if ($Cfg.pingPacketSize -eq 0) { 'auto' } else { "$($Cfg.pingPacketSize) B" }) +
              ' · TTL ' + $(if ($Cfg.pingTtl -eq 0) { 'auto' } else { $Cfg.pingTtl }) + " · DF $($Cfg.pingDf)"
    }
    if ($Cfg.pingType -eq 'TCP' -and $Cfg.pingRefusedAsReached) { $s += ' · RST=reached' }
    if (-not $Cfg.pingResolveNames) { $s += ' · no DNS' }
    $s
}
function ConfigDescribe {
    $targets = @(); if (PingV4) { $targets += $Cfg.ipv4Target }; if (PingV6) { $targets += $Cfg.ipv6Target }
    "OFF $($Cfg.offSeconds)s · $(if ($Cfg.iterations -eq 0) { '∞' } else { $Cfg.iterations }) iter · gap $($Cfg.gapSeconds)s · " +
    "connect ≤$($Cfg.connectTimeoutSec)s · IP ≤$($Cfg.ipTimeoutSec)s · wait $($Cfg.prePingDelaySec)s · " +
    "ping $($targets -join " → gap $($Cfg.pingGapSec)s → ") · $(PingDescribe)" + $(if ($Cfg.requireIpv6) { '' } else { ' · IPv6 optional' })
}

# ===================================================================================== IP helpers
function IsIpLiteral([string]$t) { $a = $null; [Net.IPAddress]::TryParse($t, [ref]$a) }
function V6Kind([string]$addr) {
    $a = $null
    if (-not [Net.IPAddress]::TryParse(($addr -split '%')[0], [ref]$a)) { return 'OTHER' }
    if ($a.AddressFamily -ne 'InterNetworkV6') { return 'OTHER' }
    if ($a.IsIPv6LinkLocal) { return 'LINK_LOCAL' }
    $b0 = $a.GetAddressBytes()[0]
    if (($b0 -band 0xfe) -eq 0xfc) { return 'ULA' }
    if (($b0 -band 0xe0) -eq 0x20) { return 'GLOBAL' }
    'OTHER'
}
function GlobalV6($list) { @($list | Where-Object { (V6Kind $_) -eq 'GLOBAL' }) }

# ===================================================================================== Windows Wi-Fi access
$script:Nic = $null          # Get-NetAdapter object
$script:IfGuid = ''

function Find-WifiAdapter {
    $all = @(Get-NetAdapter -Physical -ErrorAction SilentlyContinue | Where-Object {
            $_.NdisPhysicalMedium -eq 9 -or $_.PhysicalMediaType -match '802\.11' -or $_.InterfaceDescription -match 'Wi-?Fi|Wireless|WLAN|802\.11' })
    if ($Adapter) { $all = @($all | Where-Object { $_.Name -eq $Adapter -or $_.InterfaceDescription -eq $Adapter }) }
    if ($all.Count -eq 0) { throw "No Wi-Fi adapter found$(if ($Adapter) { " named '$Adapter'" }). Use -Adapter `"Wi-Fi`"." }
    $up = @($all | Where-Object { $_.Status -eq 'Up' })
    if ($up.Count -gt 0) { return $up[0] }
    $all[0]
}

function DotNetNic {
    foreach ($n in [Net.NetworkInformation.NetworkInterface]::GetAllNetworkInterfaces()) { if ($n.Id -eq $script:IfGuid) { return $n } }
    $null
}

function AdapterStatus { try { (Get-NetAdapter -Name $script:Nic.Name -ErrorAction Stop).Status } catch { 'Missing' } }

function IpState {
    $o = [ordered]@{ up = $false; v4 = ''; v6 = @(); gw4 = ''; gw6 = ''; dns = @(); dhcp = '' }
    $n = DotNetNic
    if ($null -eq $n) { return $o }
    $o.up = ($n.OperationalStatus -eq 'Up')
    try {
        $p = $n.GetIPProperties()
        foreach ($u in $p.UnicastAddresses) {
            if ($u.Address.AddressFamily -eq 'InterNetwork' -and -not $o.v4) { $o.v4 = $u.Address.ToString() }
            elseif ($u.Address.AddressFamily -eq 'InterNetworkV6') {
                $st = 'Preferred'; try { $st = [string]$u.DuplicateAddressDetectionState } catch { }
                if ($st -eq 'Preferred' -or $st -eq 'Deprecated') { $o.v6 += ($u.Address.ToString() -split '%')[0] }
            }
        }
        foreach ($g in $p.GatewayAddresses) {
            $ga = $g.Address.ToString()
            if ($g.Address.AddressFamily -eq 'InterNetwork' -and $ga -ne '0.0.0.0' -and -not $o.gw4) { $o.gw4 = $ga }
            if ($g.Address.AddressFamily -eq 'InterNetworkV6' -and -not $o.gw6) { $o.gw6 = ($ga -split '%')[0] }
        }
        $o.dns = @($p.DnsAddresses | ForEach-Object { ($_.ToString() -split '%')[0] })
        $o.dhcp = (@($p.DhcpServerAddresses | ForEach-Object { $_.ToString() }) -join ' ')
    } catch { }
    $o
}

function Get-WlanInfo {
    $o = [ordered]@{ ssid = ''; bssid = ''; band = ''; channel = 0; rssi = 0; linkMbps = 0; rxMbps = 0; radio = ''; state = ''; auth = ''; profile = ''; signal = '' }
    $block = $null; $cur = @()
    $lines = @(netsh wlan show interfaces 2>$null)
    $blocks = @(); foreach ($l in $lines) { if ($l -match '^\s*Name\s*:' -and $cur.Count) { $blocks += , $cur; $cur = @() }; $cur += $l }; if ($cur.Count) { $blocks += , $cur }
    foreach ($b in $blocks) { if (($b -join "`n") -match ('(?m)^\s*Name\s*:\s*' + [regex]::Escape($script:Nic.Name) + '\s*$')) { $block = $b } }
    if ($null -eq $block -and $blocks.Count) { $block = $blocks[0] }
    if ($null -eq $block) { return $o }
    $kv = @{}
    foreach ($l in $block) { if ($l -match '^\s*([^:]+?)\s*:\s(.*)$') { $kv[$matches[1].Trim()] = $matches[2].Trim() } }
    function G($keys) { foreach ($k in $keys) { if ($kv.ContainsKey($k) -and $kv[$k]) { return $kv[$k] } }; '' }
    $o.ssid = G @('SSID'); $o.bssid = G @('AP BSSID', 'BSSID'); $o.radio = G @('Radio type'); $o.state = G @('State')
    $o.auth = G @('Authentication'); $o.profile = G @('Profile')
    $ch = G @('Channel'); if ($ch -match '(\d+)') { $o.channel = [int]$matches[1] }
    $tx = G @('Transmit rate (Mbps)'); if ($tx -match '([\d.]+)') { $o.linkMbps = [int][double]$matches[1] }
    $rx = G @('Receive rate (Mbps)'); if ($rx -match '([\d.]+)') { $o.rxMbps = [int][double]$matches[1] }
    $sig = G @('Signal'); $o.signal = $sig
    $rs = G @('Rssi', 'RSSI')
    if ($rs -match '(-?\d+)') { $o.rssi = [int]$matches[1] } elseif ($sig -match '(\d+)\s*%') { $o.rssi = [int]([int]$matches[1] / 2 - 100) }
    $band = G @('Band')
    if ($band -match '([\d.]+)\s*GHz') { $o.band = "$($matches[1]) GHz" }
    elseif ($o.channel -ge 1 -and $o.channel -le 14) { $o.band = '2.4 GHz' }
    elseif ($o.channel -ge 32) { $o.band = '5 GHz' }
    $o
}

function LinkBrief {
    $w = Get-WlanInfo; $ip = IpState
    [ordered]@{
        ssid = $w.ssid; bssid = $w.bssid; band = $w.band; channel = $w.channel; rssi = $w.rssi; linkMbps = $w.linkMbps
        clientMac = ($script:Nic.MacAddress -replace '-', ':'); ipv4 = $ip.v4; ipv6 = @($ip.v6); gateway = $ip.gw4; dns = @($ip.dns)
    }
}

function Lease4 {
    try {
        $a = Get-NetIPAddress -InterfaceIndex $script:Nic.ifIndex -AddressFamily IPv4 -ErrorAction Stop | Where-Object { $_.PrefixOrigin -eq 'Dhcp' } | Select-Object -First 1
        if ($a) { return [long]$a.ValidLifetime.TotalSeconds }
    } catch { }
    0
}

function NcsiInternet([string]$fam = 'any') {
    try {
        $p = Get-NetConnectionProfile -InterfaceIndex $script:Nic.ifIndex -ErrorAction Stop
        if ($fam -eq '4') { return ([string]$p.IPv4Connectivity -eq 'Internet') }
        if ($fam -eq '6') { return ([string]$p.IPv6Connectivity -eq 'Internet') }
        return ([string]$p.IPv4Connectivity -eq 'Internet' -or [string]$p.IPv6Connectivity -eq 'Internet')
    } catch { return $false }
}

function SsidVisible([string]$ssid) {
    try { $s = (netsh wlan show networks mode=bssid 2>$null) -join "`n"; return ($s -match ('(?m)^\s*SSID \d+\s*:\s*' + [regex]::Escape($ssid) + '\s*$')) } catch { return $false }
}

# ===================================================================================== lower layer (Windows event logs)
$LOWER_LOGS = @(
    'Microsoft-Windows-WLAN-AutoConfig/Operational',
    'Microsoft-Windows-Dhcp-Client/Admin', 'Microsoft-Windows-Dhcp-Client/Operational',
    'Microsoft-Windows-Dhcpv6-Client/Admin', 'Microsoft-Windows-Dhcpv6-Client/Operational',
    'Microsoft-Windows-NCSI/Operational'
)
function ShortLog([string]$l) { ($l -replace '^Microsoft-Windows-', '') -replace '/Operational', '' -replace '/Admin', '(Admin)' }

function Get-LowerEvents([long]$fromMs, [long]$toMs) {
    $out = @()
    if (-not $IsWin) { return $out }
    $s = [DateTimeOffset]::FromUnixTimeMilliseconds($fromMs).LocalDateTime
    $e = [DateTimeOffset]::FromUnixTimeMilliseconds($toMs).LocalDateTime
    foreach ($log in $LOWER_LOGS) {
        try {
            foreach ($ev in @(Get-WinEvent -FilterHashtable @{ LogName = $log; StartTime = $s; EndTime = $e } -ErrorAction Stop)) {
                $msg = ''; try { $msg = [string]$ev.Message } catch { }
                if (-not $msg) { $msg = ($ev.Properties | ForEach-Object { $_.Value }) -join ', ' }
                $t = [DateTimeOffset]::new($ev.TimeCreated).ToUnixTimeMilliseconds()
                $out += [pscustomobject]@{
                    t = $t; log = $log; id = $ev.Id; level = [int]$ev.Level; msg = $msg
                    line = "$($ev.TimeCreated.ToString('MM-dd HH:mm:ss.fff')) $($ev.LevelDisplayName) $(ShortLog $log) [$($ev.Id)]: $(OneLine $msg 400)"
                }
            }
        } catch { }
    }
    @($out | Sort-Object t)
}

function ReasonOf([string]$msg) {
    $m = [regex]::Match($msg, '(?im)^\s*(?:Failure Reason|Reason|Reason Code|Error Code|Error)\s*:\s*(.+?)\s*$')
    if ($m.Success) { return $m.Groups[1].Value }
    OneLine (($msg -split "`n")[0]) 200
}

<# Lower-layer cause for ONE failed iteration (stage-aware, severity-aware). Lowest priority number wins.
   Informational events (security started/succeeded, DHCP cache match, routine DHCP retries on an iteration
   that DID get its address) are never reported as a cause. #>
function Decode-Lower($events, [string]$stage = '') {
    $WLAN_FAIL = @{ 8002 = 'WLAN connect failed'; 11002 = '802.11 association failed'; 11006 = 'Wi-Fi security (WPA 4-way handshake) failed'; 12013 = '802.1X authentication failed' }
    $cands = New-Object Collections.ArrayList; $evidence = New-Object Collections.ArrayList
    $dhcp4Retries = 0; $dhcp6Retries = 0
    foreach ($e in $events) {
        $lvl = 4; if ($e.PSObject.Properties['level'] -and $e.level) { $lvl = [int]$e.level }      # 1 critical · 2 error · 3 warning · 4 info
        $p = 99; $c = ''
        if ($e.log -like '*WLAN-AutoConfig*') {
            if ($WLAN_FAIL.ContainsKey([int]$e.id)) { $p = 1; $c = "$($WLAN_FAIL[[int]$e.id]) – $(ReasonOf $e.msg)" }
            elseif ($e.id -eq 8003 -and $e.msg -notmatch 'disabled|turned off|by the user|adapter') { $p = 2; $c = "Wi-Fi disconnected after connecting – $(ReasonOf $e.msg)" }
        } elseif ($e.log -like '*Dhcpv6*') {
            if ($lvl -le 3) { $p = 3; $c = "DHCPv6 client $(Ternary ($lvl -le 2) 'error' 'warning'): $(OneLine $e.msg 200)" }
            elseif ($stage -eq 'IPV6' -and $e.msg -match 'timed out|timeout') { $dhcp6Retries++; [void]$evidence.Add($e.line) }
        } elseif ($e.log -like '*Dhcp-Client*') {
            if ($lvl -le 3) { $p = 3; $c = "DHCPv4 client $(Ternary ($lvl -le 2) 'error' 'warning'): $(OneLine $e.msg 200)" }
            elseif ($stage -eq 'IPV4' -and $e.msg -match 'timed out|timeout') { $dhcp4Retries++; [void]$evidence.Add($e.line) }
        } elseif ($e.log -like '*NCSI*') {
            if ($stage -like 'PING*' -and $e.msg -match 'Internet' -and $e.msg -match '\b(None|LocalNetwork|Local|NoTraffic|Subnet)\b') { $p = 5; $c = "Windows internet check (NCSI) dropped Internet: $(OneLine $e.msg 200)" }
        }
        if ($p -lt 99) { [void]$evidence.Add($e.line); [void]$cands.Add([pscustomobject]@{ p = $p; c = $c }) }
    }
    if ($dhcp4Retries -gt 0) { [void]$cands.Add([pscustomobject]@{ p = 4; c = "DHCPv4: $dhcp4Retries DHCP request retries timed out – no DHCPOFFER/ACK received from the ONT" }) }
    if ($dhcp6Retries -gt 0) { [void]$cands.Add([pscustomobject]@{ p = 4; c = "DHCPv6: $dhcp6Retries DHCPv6 request retries timed out – no Advertise/Reply received from the ONT" }) }
    $best = $cands | Sort-Object p | Select-Object -First 1
    $cause = if ($best) { $best.c } else {
        switch -Wildcard ($stage) {
            'PING*' { 'No Wi-Fi, DHCP or NCSI error event in this window – the link and addresses were healthy, so the loss is on the IP path (ONT routing/NAT/firewall, upstream, or ICMP rate-limiting)' }
            'IPV6' { 'No DHCPv6 / Wi-Fi error event logged – SLAAC needs a Router Advertisement, which Windows does not log; check the .pcapng for RA (ICMPv6 type 134)' }
            default { 'No Wi-Fi / DHCP error event logged by Windows in this window' }
        }
    }
    [pscustomobject]@{ cause = $cause; lines = @($evidence | Select-Object -Last 14) }
}

# ===================================================================================== ping engines (bound to the Wi-Fi source address)
function Resolve-Target([string]$t, [bool]$v6) {
    $fam = Ternary $v6 'InterNetworkV6' 'InterNetwork'
    $a = $null
    if ([Net.IPAddress]::TryParse($t, [ref]$a)) { if ([string]$a.AddressFamily -eq $fam) { return $a } else { throw "$t is not an $(Ternary $v6 'IPv6' 'IPv4') address" } }
    if (-not $Cfg.pingResolveNames) { throw "DNS OFF – Resolve host names is off and '$t' is not an IP address" }
    $r = @([Net.Dns]::GetHostAddresses($t) | Where-Object { [string]$_.AddressFamily -eq $fam })
    if ($r.Count -eq 0) { throw "no $(Ternary $v6 'AAAA' 'A') record for $t" }
    $r[0]
}

function IcmpOnce([string]$ip, [bool]$v6, [string]$src, [int]$timeout) {
    $pa = @('-n', '1', '-w', "$timeout", $(Ternary $v6 '-6' '-4'))
    if ($src) { $pa += @('-S', $src) }
    $size = Ternary ($Cfg.pingPacketSize -gt 0) $Cfg.pingPacketSize 56
    $pa += @('-l', "$size")
    if ($Cfg.pingTtl -gt 0) { $pa += @('-i', "$($Cfg.pingTtl)") }
    if (-not $v6 -and $Cfg.pingDf -ne 'DONT') { $pa += '-f' }
    $pa += $ip
    $out = (& ping.exe @pa 2>&1 | Out-String)
    $note = ''
    if ($out -match 'needs to be fragmented|DF set') { $note = 'EMSGSIZE – packet needs fragmentation but DF set' }
    elseif ($out -match 'net unreachable|network unreachable') { $note = 'ENETUNREACH – destination net unreachable' }
    elseif ($out -match 'host unreachable') { $note = 'EHOSTUNREACH – destination host unreachable' }
    elseif ($out -match 'TTL expired') { $note = "TTL $($Cfg.pingTtl) expired in transit" }
    elseif ($out -match 'General failure|transmit failed') { $note = 'transmit failed (general failure)' }
    $m = [regex]::Match($out, '(?im)^.*?(?:time|zeit|temps|tiempo|tempo|czas)\s*([=<])\s*(\d+)\s*ms')
    if (-not $m.Success) { $m = [regex]::Match($out, '(?im)^\S.*?\s([=<])\s*(\d+)\s*ms(?!.*=)') }
    if ($m.Success -and -not $note) {
        $v = [double]$m.Groups[2].Value; if ($m.Groups[1].Value -eq '<') { $v = 0.5 }
        return @{ rtt = $v; note = '' }
    }
    @{ rtt = $null; note = $note }
}

function TcpConnect($addr, [int]$port, [string]$src, [int]$timeout) {
    $s = New-Object Net.Sockets.Socket($addr.AddressFamily, [Net.Sockets.SocketType]::Stream, [Net.Sockets.ProtocolType]::Tcp)
    if ($src) { $s.Bind((New-Object Net.IPEndPoint([Net.IPAddress]::Parse($src), 0))) }
    $iar = $s.BeginConnect($addr, $port, $null, $null)
    if (-not $iar.AsyncWaitHandle.WaitOne($timeout)) { $s.Close(); throw (New-Object TimeoutException 'TCP connect timeout') }
    try { $s.EndConnect($iar) } catch { $s.Close(); throw $_.Exception.GetBaseException() }
    $s
}

function TcpOnce($addr, [string]$src, [int]$timeout) {
    $sw = [Diagnostics.Stopwatch]::StartNew()
    try { $s = TcpConnect $addr (EffPort) $src $timeout; $s.Close(); return @{ rtt = $sw.Elapsed.TotalMilliseconds; note = '' } }
    catch {
        $ex = $_.Exception.GetBaseException()
        if ($ex -is [Net.Sockets.SocketException] -and [string]$ex.SocketErrorCode -eq 'ConnectionRefused') {
            $t = $sw.Elapsed.TotalMilliseconds
            return @{ rtt = $(Ternary $Cfg.pingRefusedAsReached $t $null); note = "ECONNREFUSED on port $(EffPort)$(Ternary $Cfg.pingRefusedAsReached ' (counted as reached)' '')" }
        }
        if ($ex -is [TimeoutException]) { return @{ rtt = $null; note = 'TCP connect timeout' } }
        return @{ rtt = $null; note = "$($ex.GetType().Name): $($ex.Message)" }
    }
}

function HttpOnce($addr, [string]$hostName, [string]$src, [int]$timeout, [bool]$https) {
    $sw = [Diagnostics.Stopwatch]::StartNew(); $s = $null
    try {
        $s = TcpConnect $addr (EffPort) $src $timeout
        $s.ReceiveTimeout = $timeout; $s.SendTimeout = $timeout
        $stream = New-Object Net.Sockets.NetworkStream($s, $true)
        if ($https) {
            $cb = [Net.Security.RemoteCertificateValidationCallback] { param($a, $b, $c, $d) $true }
            $ssl = New-Object Net.Security.SslStream($stream, $false, $cb)
            $ssl.AuthenticateAsClient($hostName)
            $stream = $ssl
        }
        $hdrHost = Ternary ($hostName.Contains(':')) "[$hostName]" $hostName
        if ((EffPort) -ne (Ternary $https 443 80)) { $hdrHost += ":$(EffPort)" }
        $req = [Text.Encoding]::ASCII.GetBytes("HEAD / HTTP/1.1`r`nHost: $hdrHost`r`nUser-Agent: ONT-WiFi-Test/$ScriptVersion (Windows)`r`nConnection: close`r`n`r`n")
        $stream.Write($req, 0, $req.Length); $stream.Flush()
        $buf = New-Object byte[] 256
        $n = $stream.Read($buf, 0, $buf.Length)
        $t = $sw.Elapsed.TotalMilliseconds
        if ($n -le 0) { return @{ rtt = $null; note = 'connection closed without HTTP response' } }
        $line = ([Text.Encoding]::ASCII.GetString($buf, 0, $n) -split "`r?`n")[0]
        return @{ rtt = $t; note = "HTTP status: $line" }
    } catch {
        $ex = $_.Exception.GetBaseException()
        return @{ rtt = $null; note = $(if ($ex -is [TimeoutException] -or $ex.Message -match 'timed out|timeout') { "$(Ternary $https 'HTTPS' 'HTTP') timeout" } else { "$($ex.GetType().Name): $($ex.Message)" }) }
    } finally { if ($s) { $s.Close() } }
}

function PingStats([string]$target, [string]$method, $rtts, $firstReply, [long]$totalMs, [string]$err) {
    $got = @($rtts | Where-Object { $null -ne $_ })
    $sent = @($rtts).Count
    [pscustomobject][ordered]@{
        target = $target; sent = $sent; received = $got.Count
        lossPct = $(if ($sent -eq 0) { 100.0 } else { R1 (($sent - $got.Count) * 100.0 / $sent) })
        minMs = $(if ($got.Count) { R1 (MinOf $got) } else { $null })
        avgMs = $(if ($got.Count) { R1 (($got | Measure-Object -Average).Average) } else { $null })
        maxMs = $(if ($got.Count) { R1 (MaxOf $got) } else { $null })
        firstReplyMs = $firstReply; totalMs = $totalMs; method = $method; error = $err; reason = ''
        rtts = @($got | ForEach-Object { R1 $_ })
    }
}

function Run-Ping([string]$target, [bool]$v6, [string]$src) {
    $start = NowMs
    try { $addr = Resolve-Target $target $v6 }
    catch { return (PingStats $target $(if ($_.Exception.Message -like 'DNS OFF*') { $Cfg.pingType } else { 'dns' }) @() $null ((NowMs) - $start) $_.Exception.Message) }
    $deadline = Ternary ($Cfg.pingGeneralTimeoutSec -gt 0) ($start + $Cfg.pingGeneralTimeoutSec * 1000L) ([long]::MaxValue)
    $rtts = New-Object Collections.ArrayList; $notes = New-Object Collections.ArrayList; $first = $null
    $ip = $addr.ToString()
    for ($seq = 1; $seq -le $Cfg.pingCount; $seq++) {
        if ((NowMs) -ge $deadline) { break }
        $t0 = NowMs
        $to = [int][math]::Max(1, [math]::Min([double]$Cfg.pingTimeoutMs, [double]($deadline - $t0)))
        switch ($Cfg.pingType) {
            'TCP' { $r = TcpOnce $addr $src $to }
            'HTTP' { $r = HttpOnce $addr $(Ternary (IsIpLiteral $target) $ip $target) $src $to $false }
            'HTTPS' { $r = HttpOnce $addr $(Ternary (IsIpLiteral $target) $ip $target) $src $to $true }
            default { $r = IcmpOnce $ip $v6 $src $to }
        }
        [void]$rtts.Add($r.rtt)
        if ($r.note -and -not ($r.note -like 'HTTP status:*' -and $null -ne $r.rtt -and $notes.Count)) { if (-not $notes.Contains($r.note)) { [void]$notes.Add($r.note) } }
        if ($null -ne $r.rtt -and $null -eq $first) { $first = (NowMs) - $start }
        if ($r.note -like 'EMSGSIZE*' -or $r.note -like 'ENETUNREACH*') { while ($rtts.Count -lt $Cfg.pingCount) { [void]$rtts.Add($null) }; break }
        $wait = $Cfg.pingIntervalMs - ((NowMs) - $t0)
        if ($seq -lt $Cfg.pingCount -and $wait -gt 0 -and (NowMs) -lt $deadline) { Start-Sleep -Milliseconds $wait }
    }
    if ($rtts.Count -lt $Cfg.pingCount -and (NowMs) -ge $deadline) { [void]$notes.Add("general timeout reached after $($rtts.Count) of $($Cfg.pingCount) requests") }
    $method = switch ($Cfg.pingType) {
        'TCP' { "TCP connect :$(EffPort) (Wi-Fi src $src)" }
        'HTTP' { "HTTP HEAD :$(EffPort) (Wi-Fi src $src)" }
        'HTTPS' { "HTTPS HEAD :$(EffPort) (Wi-Fi src $src)" }
        default { "ICMP $(8 + (Ternary ($Cfg.pingPacketSize -gt 0) $Cfg.pingPacketSize 56)) B, TTL $(Ternary ($Cfg.pingTtl -gt 0) $Cfg.pingTtl 'auto'), DF $(Ternary $v6 'n/a (IPv6)' $Cfg.pingDf) (ping.exe -S $src)" }
    }
    $errNotes = @($notes | Where-Object { -not ($_ -like 'HTTP status:*' -and @($rtts | Where-Object { $null -ne $_ }).Count -gt 0) })
    PingStats $target $method @($rtts) $first ((NowMs) - $start) ($errNotes -join '; ')
}

function PingReason($s, [string]$fam, [bool]$validated, [bool]$hasRoute) {
    $err = ([string]$s.error).ToUpper()
    if ($s.received -eq $s.sent -and $s.sent -gt 0) { return '' }
    if ($err -match 'ENETUNREACH' -or -not $hasRoute) { return "$fam network unreachable – no $fam default route on Wi-Fi" }
    if ($err -match 'EHOSTUNREACH') { return "$fam host unreachable – ICMP unreachable from ONT/upstream" }
    if ($err -match 'EMSGSIZE') { return "$fam packet larger than the path MTU with Don't-Fragment set – reduce packet size or set DF to DONT" }
    if ($err -match 'DNS OFF') { return "$fam ping not sent: $($s.error)" }
    if ($err -match 'REFUSED' -and $s.received -eq 0) { return "$fam $($s.target) refused the TCP connection (port closed) – host is reachable, service is not" }
    if ($s.error -and $s.received -eq 0 -and $err -notmatch 'TIMEOUT|TIMED OUT') { return "$fam ping error: $($s.error)" }
    if ($err -match 'GENERAL TIMEOUT' -and $s.received -gt 0) { return "$fam session hit the general timeout after $($s.sent) requests ($($s.received) answered)" }
    if ($s.received -eq 0 -and -not $validated) { return "No $fam ping replies and Windows reports NO INTERNET (NCSI) – ONT WAN/PPPoE down, NAT/firewall or upstream outage" }
    if ($s.received -eq 0) { return "No $fam ping replies from $($s.target) although Windows reports Internet – ICMP filtered upstream or target unreachable over $fam" }
    "$fam packet loss $($s.lossPct)% ($($s.received)/$($s.sent)) – unstable link or congestion"
}

# ===================================================================================== one iteration
function New-Iteration([int]$i) {
    [pscustomobject][ordered]@{
        index = $i; startedAt = (NowMs); passed = $false; failStage = 'NONE'; reason = ''; warnings = @()
        offConfirmMs = $null; offHeldMs = 0; radioOnMs = $null; connectMs = $null; ipv4Ms = $null; ipv4AfterAssocMs = $null
        ipv6Ms = $null; ipv6AfterAssocMs = $null; validatedMs = $null; link = $null; dhcpServer = ''; leaseSec = 0
        ping4 = $null; ping6 = $null; timeline = @(); endedAt = 0; wifiOnAt = 0; logCause = ''; logLines = @()
    }
}

function Invoke-Iteration([int]$i, [string]$ssid) {
    $it = New-Iteration $i
    $tl = New-Object Collections.ArrayList
    function T([string]$e) { [void]$tl.Add([pscustomobject]@{ tMs = (NowMs) - $it.startedAt; event = $e }) }
    function Done([string]$stage, [string]$reason) {
        $it.failStage = $stage; $it.reason = $reason; $it.passed = ($stage -eq 'NONE')
        T $(if ($stage -eq 'NONE') { 'PASS' } else { "FAIL at $($STAGE[$stage])" })
        $it.timeline = @($tl); $it.endedAt = NowMs
        return $it
    }

    # ---- Step 2: Wi-Fi OFF
    $offCmd = NowMs; T 'Wi-Fi OFF command (disable adapter)'
    try { Disable-NetAdapter -Name $script:Nic.Name -Confirm:$false -ErrorAction Stop } catch { return (Done 'WIFI_OFF' "Windows refused to disable the Wi-Fi adapter: $($_.Exception.Message)") }
    $offOk = $false
    while ((NowMs) - $offCmd -lt 10000) { if ((AdapterStatus) -eq 'Disabled') { $offOk = $true; break }; Start-Sleep -Milliseconds 100 }
    if (-not $offOk) { return (Done 'WIFI_OFF' "Wi-Fi adapter did not turn OFF within 10 s (status $(AdapterStatus))") }
    $offConfirm = NowMs; $it.offConfirmMs = $offConfirm - $offCmd; T 'Radio DISABLED'
    Write-Host ("   OFF {0}s " -f $Cfg.offSeconds) -NoNewline
    Start-Sleep -Seconds $Cfg.offSeconds
    $it.offHeldMs = (NowMs) - $offConfirm

    # ---- Step 3: Wi-Fi ON + auto-connect
    $onCmd = NowMs; $it.wifiOnAt = $onCmd; T 'Wi-Fi ON command (enable adapter)'
    try { Enable-NetAdapter -Name $script:Nic.Name -Confirm:$false -ErrorAction Stop } catch { T "Enable-NetAdapter error: $($_.Exception.Message)" }
    $radioAt = $null; $assocAt = $null
    while ((NowMs) - $onCmd -lt $Cfg.connectTimeoutSec * 1000L) {
        $n = DotNetNic
        if ($null -eq $radioAt -and $null -ne $n) { $radioAt = NowMs; $it.radioOnMs = $radioAt - $onCmd; T 'Radio ENABLED' }
        if ($null -ne $n -and $n.OperationalStatus -eq 'Up') { $assocAt = NowMs; break }
        Start-Sleep -Milliseconds 100
    }
    if ($null -eq $radioAt) { return (Done 'WIFI_ON' "Wi-Fi adapter did not come back within $($Cfg.connectTimeoutSec) s after enable (driver)") }
    if ($null -eq $assocAt) {
        $it.link = LinkBrief
        $r = Ternary (SsidVisible $ssid) "SSID '$ssid' is visible but Windows did not auto-connect within $($Cfg.connectTimeoutSec) s – check the profile is set to 'Connect automatically' / authentication (see lower-layer cause)" "SSID '$ssid' not seen in the scan within $($Cfg.connectTimeoutSec) s – ONT Wi-Fi down, out of range, band steering or hidden SSID"
        return (Done 'CONNECT' $r)
    }
    $w = Get-WlanInfo
    if ($w.ssid -and $w.ssid -ne $ssid) { $it.link = LinkBrief; return (Done 'CONNECT' "Auto-connected to a different SSID '$($w.ssid)' instead of '$ssid'") }
    $it.connectMs = $assocAt - $onCmd; T "CONNECTED $($w.ssid) $($w.bssid) ch $($w.channel)"

    # ---- Step 4: IPv4 + IPv6
    $v4At = $null; $v6At = $null; $valAt = $null; $drops = 0; $wasUp = $true; $k = 0
    $deadline = $assocAt + $Cfg.ipTimeoutSec * 1000L
    while ((NowMs) -lt $deadline) {
        $now = NowMs; $s = IpState
        if (-not $s.up -and $wasUp) { $drops++; T 'Wi-Fi link DOWN' }; if ($s.up -and -not $wasUp) { T 'Wi-Fi link UP' }; $wasUp = $s.up
        if ($null -eq $v4At -and $s.v4 -and -not $s.v4.StartsWith('169.254.')) { $v4At = $now; T "IPv4 $($s.v4)" }
        $g6 = GlobalV6 $s.v6
        if ($null -eq $v6At -and $g6.Count) { $v6At = $now; T "IPv6 $($g6[0])" }
        if (($k++ % 5) -eq 0 -and $null -eq $valAt -and (NcsiInternet)) { $valAt = NowMs; T 'Windows NCSI: Internet' }
        $v6done = ($null -ne $v6At) -or (-not $Cfg.requireIpv6 -and $null -ne $v4At -and $now - $v4At -gt 10000)
        if ($null -ne $v4At -and $v6done) { break }
        Start-Sleep -Milliseconds 100
    }
    $s = IpState
    $it.link = LinkBrief; $it.dhcpServer = $s.dhcp; $it.leaseSec = Lease4
    if ($v4At) { $it.ipv4Ms = $v4At - $onCmd; $it.ipv4AfterAssocMs = $v4At - $assocAt }
    if ($v6At) { $it.ipv6Ms = $v6At - $onCmd; $it.ipv6AfterAssocMs = $v6At - $assocAt }
    $stage = 'NONE'; $reason = ''; $warn = New-Object Collections.ArrayList
    if ($null -eq $v4At) {
        $stage = 'IPV4'
        $reason = if ($s.v4 -like '169.254.*') { "DHCPv4 failed – Windows self-assigned APIPA $($s.v4) (no DHCPOFFER/ACK from the ONT within $($Cfg.ipTimeoutSec) s)" }
                  elseif ($drops -gt 0) { "Wi-Fi link dropped $drops time(s) while waiting for DHCPv4 – no IPv4 within $($Cfg.ipTimeoutSec) s" }
                  else { "No IPv4 address within $($Cfg.ipTimeoutSec) s (DHCPv4 not completed)" }
        T "FAIL IPv4: $reason"
    } elseif (-not $s.gw4) { [void]$warn.Add('IPv4 address but no default gateway (DHCP option 3 missing)') }
    if ($null -eq $v6At) {
        $kinds = @($s.v6 | ForEach-Object { V6Kind $_ })
        $r6 = if (-not $script:V6Bound) { 'IPv6 is disabled on the Wi-Fi adapter (Internet Protocol Version 6 unticked)' }
              elseif ($kinds -contains 'ULA') { 'Only ULA IPv6 (fdxx::) – the ONT advertises no global prefix (WAN IPv6 / prefix delegation down?)' }
              elseif ($kinds -contains 'LINK_LOCAL') { "Only link-local IPv6 – no Router Advertisement with a global prefix (SLAAC) / DHCPv6 not answered within $($Cfg.ipTimeoutSec) s" }
              else { "No global IPv6 address within $($Cfg.ipTimeoutSec) s" }
        T ((Ternary $Cfg.requireIpv6 'FAIL IPv6: ' 'WARN IPv6: ') + $r6)
        if ($Cfg.requireIpv6 -and $stage -eq 'NONE') { $stage = 'IPV6'; $reason = $r6 } else { [void]$warn.Add("IPv6: $r6") }
    }

    # ---- Step 5: wait → ping IPv4 → gap → ping IPv6 (bound to the Wi-Fi source address)
    function Hold([int]$secs) {
        $end = (NowMs) + $secs * 1000L
        while ((NowMs) -lt $end) {
            if ($null -eq $script:valAtRef.Value -and (NcsiInternet)) { $script:valAtRef.Value = NowMs; T 'Windows NCSI: Internet' }
            Start-Sleep -Milliseconds 500
        }
    }
    $script:valAtRef = [ref]$valAt
    if ($v4At -or $v6At) { T "Wait $($Cfg.prePingDelaySec) s before ping"; Hold $Cfg.prePingDelaySec }
    $src4 = $s.v4; $src6 = @(GlobalV6 $s.v6)[0]
    if ($v4At -and (PingV4)) {
        T "Ping $($Cfg.ipv4Target) x$($Cfg.pingCount) – $(PingDescribe)"
        $p = Run-Ping $Cfg.ipv4Target $false $src4
        $p.reason = PingReason $p 'IPv4' ($null -ne $script:valAtRef.Value) ([bool]$s.gw4)
        $it.ping4 = $p
        T "Ping4 $($p.received)/$($p.sent) avg $($p.avgMs) ms"
        if ($p.received -eq 0 -and $stage -eq 'NONE') { $stage = 'PING4'; $reason = $p.reason } elseif ($p.reason) { [void]$warn.Add($p.reason) }
    }
    if ($v6At -and (PingV6)) {
        if ($v4At -and (PingV4) -and $Cfg.pingGapSec -gt 0) { T "Gap $($Cfg.pingGapSec) s between IPv4 and IPv6 ping"; Hold $Cfg.pingGapSec }
        T "Ping $($Cfg.ipv6Target) x$($Cfg.pingCount) – $($Cfg.pingType)"
        $p = Run-Ping $Cfg.ipv6Target $true $src6
        $s2 = IpState
        $p.reason = PingReason $p 'IPv6' ($null -ne $script:valAtRef.Value) ([bool]$s2.gw6)
        $it.ping6 = $p
        T "Ping6 $($p.received)/$($p.sent) avg $($p.avgMs) ms"
        if ($p.received -eq 0 -and $stage -eq 'NONE') { $stage = 'PING6'; $reason = $p.reason } elseif ($p.reason) { [void]$warn.Add($p.reason) }
    }
    $valAt = $script:valAtRef.Value
    if ($null -eq $valAt -and (NcsiInternet)) { $valAt = NowMs; T 'Windows NCSI: Internet' }
    if ($valAt) { $it.validatedMs = $valAt - $onCmd } else { [void]$warn.Add('Windows did not report Internet (NCSI) on the Wi-Fi network') }
    $it.warnings = @($warn)
    Done $stage $reason
}

# ===================================================================================== KPIs (same definitions as the Android app)
function Events($its) {
    function Ratio($sb) { $p = 0; $x = 0; $n = 0; foreach ($i in $its) { $v = & $sb $i; if ($null -eq $v) { $n++ } elseif ($v) { $p++ } else { $x++ } }; [pscustomobject]@{ pass = $p; fail = $x; notReached = $n } }
    [pscustomobject][ordered]@{
        iterations = @($its).Count
        connect = Ratio { param($i) if ($i.failStage -eq 'WIFI_OFF') { $null } else { $null -ne $i.connectMs } }
        ipv4 = Ratio { param($i) if ($null -eq $i.connectMs) { $null } else { $null -ne $i.ipv4Ms } }
        ping4 = Ratio { param($i) if ($null -eq $i.ping4) { $null } else { $i.ping4.received -gt 0 } }
        ipv6 = Ratio { param($i) if ($null -eq $i.connectMs) { $null } else { $null -ne $i.ipv6Ms } }
        ping6 = Ratio { param($i) if ($null -eq $i.ping6) { $null } else { $i.ping6.received -gt 0 } }
        overall = Ratio { param($i) [bool]$i.passed }
    }
}
function RatioPct($r) { $a = $r.pass + $r.fail; if ($a -eq 0) { $null } else { R1 ($r.pass * 100.0 / $a) } }
function RatioText($r) { $p = RatioPct $r; "$($r.pass) / $($r.fail)" + $(if ($null -ne $p) { " ($(N $p)% pass)" } else { '' }) + $(if ($r.notReached -gt 0) { " · $($r.notReached) not reached" } else { '' }) }

function Summary($its) {
    $its = @($its)
    if ($its.Count -eq 0) { return [pscustomobject]@{ done = 0; passed = 0; failed = 0; successPct = 0.0; avgConnectMs = $null; minConnectMs = $null; maxConnectMs = $null; avgIpv4Ms = $null; avgIpv6Ms = $null; avgPing4Ms = $null; avgPing6Ms = $null; ping4LossPct = $null; ping6LossPct = $null; topReason = '' } }
    $pass = @($its | Where-Object { $_.passed }).Count
    $conn = @($its | ForEach-Object { $_.connectMs } | Where-Object { $null -ne $_ })
    $p4 = @($its | ForEach-Object { $_.ping4 } | Where-Object { $null -ne $_ }); $p6 = @($its | ForEach-Object { $_.ping6 } | Where-Object { $null -ne $_ })
    function Loss($l) { $sent = ($l | Measure-Object -Property sent -Sum).Sum; if (-not $sent) { return $null }; R1 (($sent - ($l | Measure-Object -Property received -Sum).Sum) * 100.0 / $sent) }
    function AvgP($l) { $a = @($l | ForEach-Object { $_.avgMs } | Where-Object { $null -ne $_ }); if ($a.Count -eq 0) { $null } else { R1 (($a | Measure-Object -Average).Average) } }
    $top = $its | Where-Object { -not $_.passed -and $_.reason } | Group-Object reason | Sort-Object Count -Descending | Select-Object -First 1
    [pscustomobject][ordered]@{
        done = $its.Count; passed = $pass; failed = $its.Count - $pass; successPct = R1 ($pass * 100.0 / $its.Count)
        avgConnectMs = AvgL $conn; minConnectMs = MinOf $conn; maxConnectMs = MaxOf $conn
        avgIpv4Ms = AvgL @($its | ForEach-Object { $_.ipv4Ms }); avgIpv6Ms = AvgL @($its | ForEach-Object { $_.ipv6Ms })
        avgPing4Ms = AvgP $p4; avgPing6Ms = AvgP $p6; ping4LossPct = Loss $p4; ping6LossPct = Loss $p6
        topReason = $(if ($top) { "$($top.Name) (×$($top.Count))" } else { '' })
    }
}

# ===================================================================================== CSV (identical columns to the Android app)
$ITERATION_HEADERS = @(
    'Device', 'Device ID', 'Model', 'Run ID', 'Source', 'Iteration', 'Started', 'Result', 'Fail stage', 'Reason', 'Warnings',
    'OFF confirm (ms)', 'OFF held (s)', 'Radio ON (ms)', 'Auto-connect (ms)', 'IPv4 (ms from ON)', 'IPv4 (ms after assoc)',
    'IPv6 (ms from ON)', 'IPv6 (ms after assoc)', 'Validated (ms)', 'SSID', 'BSSID', 'Band', 'Channel', 'RSSI', 'Link (Mbps)',
    'Client MAC', 'IPv4', 'IPv6 (global)', 'Gateway', 'DNS', 'DHCP server', 'Lease (s)',
    'Ping4 target', 'Ping4 sent', 'Ping4 recv', 'Ping4 loss %', 'Ping4 min', 'Ping4 avg', 'Ping4 max', 'Ping4 first reply (ms)', 'Ping4 total (ms)', 'Ping4 reason',
    'Ping6 target', 'Ping6 sent', 'Ping6 recv', 'Ping6 loss %', 'Ping6 min', 'Ping6 avg', 'Ping6 max', 'Ping6 first reply (ms)', 'Ping6 total (ms)', 'Ping6 reason',
    'Timeline', 'Lower-layer cause', 'Lower-layer log lines'
)

function N($v) {
    if ($null -eq $v) { return '' }
    if ($v -is [double] -or $v -is [single] -or $v -is [decimal]) { $d = [double]$v; if ($d -eq [math]::Floor($d) -and [math]::Abs($d) -lt 1e15) { return $d.ToString('0.0', $INV) }; return $d.ToString('R', $INV) }
    [string]$v
}
function Cell($v) { $t = N $v; if ($t.IndexOfAny([char[]]@(',', '"', "`n", "`r")) -ge 0) { '"' + $t.Replace('"', '""') + '"' } else { $t } }
function TimelineText($it) { (@($it.timeline) | ForEach-Object { '+{0}s {1}' -f ($_.tMs / 1000.0).ToString('0.00', $INV), $_.event }) -join ' | ' }

function IterationRow($run, $it) {
    $l = $it.link; if ($null -eq $l) { $l = [ordered]@{ ssid = ''; bssid = ''; band = ''; channel = 0; rssi = 0; linkMbps = 0; clientMac = ''; ipv4 = ''; ipv6 = @(); gateway = ''; dns = @() } }
    function P($s) { if ($null -eq $s) { return @($null) * 10 }; @($s.target, $s.sent, $s.received, $s.lossPct, $s.minMs, $s.avgMs, $s.maxMs, $s.firstReplyMs, $s.totalMs, $s.reason) }
    $row = @(
        $run.deviceName, $run.deviceId, $run.deviceModel, $run.runId, $run.source, $it.index, (Fmt $it.startedAt),
        $(Ternary $it.passed 'PASS' 'FAIL'), $(Ternary $it.passed '' $STAGE[$it.failStage]), $it.reason, (@($it.warnings) -join '; '),
        $it.offConfirmMs, ($it.offHeldMs / 1000.0).ToString('0.0', $INV), $it.radioOnMs, $it.connectMs, $it.ipv4Ms, $it.ipv4AfterAssocMs,
        $it.ipv6Ms, $it.ipv6AfterAssocMs, $it.validatedMs, $l.ssid, $l.bssid, $l.band, $(if ($l.channel -gt 0) { $l.channel } else { $null }),
        $(if ($l.rssi -ne 0) { $l.rssi } else { $null }), $(if ($l.linkMbps -gt 0) { $l.linkMbps } else { $null }), $l.clientMac, $l.ipv4,
        ((GlobalV6 $l.ipv6) -join ' '), $l.gateway, (@($l.dns) -join ' '), $it.dhcpServer, $(if ($it.leaseSec -gt 0) { $it.leaseSec } else { $null })
    )
    $row += P $it.ping4
    $row += P $it.ping6
    $row += @((TimelineText $it), $it.logCause, (@($it.logLines) -join ' || '))
    , $row
}

function RunCsv($run) {
    $s = Summary $run.iterations; $e = Events $run.iterations; $b = $run.baseline
    $sb = New-Object Text.StringBuilder
    function KV($k, $v) { [void]$sb.Append((Cell $k)).Append(',').Append((Cell $v)).Append("`n") }
    [void]$sb.Append("Wi-Fi Connect-Disconnect Test (Test Case 3)`n")
    KV 'Run ID' $run.runId; KV 'Device' "$($run.deviceName) ($($run.deviceModel))"; KV 'Windows / Wi-Fi driver' "$($run.android) / $($run.firmware)"
    KV 'Tester' $run.tester; KV 'Source' $run.source; KV 'Config' (ConfigDescribe)
    KV 'Test device' "$($run.deviceModel) · $($run.android) · $($run.firmware)"
    KV 'ONT model' $run.ont.model; KV 'ONT firmware' $run.ont.firmware; KV 'ONT serial' $run.ont.serial
    KV 'Iterations performed' $e.iterations
    KV 'Wi-Fi auto-connect pass/fail' (RatioText $e.connect); KV 'IPv4 address pass/fail' (RatioText $e.ipv4); KV 'IPv4 ping pass/fail' (RatioText $e.ping4)
    KV 'IPv6 address pass/fail' (RatioText $e.ipv6); KV 'IPv6 ping pass/fail' (RatioText $e.ping6)
    KV 'Lower-layer logs' $run.logCapture
    KV 'SSID' $b.ssid; KV 'Band' $b.band; KV 'Channel' $b.channel; KV 'BSSID' $b.bssid; KV 'Client MAC' $b.clientMac
    KV 'Baseline RSSI (dBm)' $b.rssi; KV 'Baseline link (Mbps)' $b.linkMbps; KV 'Baseline IPv4' $b.ipv4; KV 'Baseline IPv6' (@($b.ipv6) -join ' ')
    KV 'Started' (Fmt $run.startedAt); KV 'Ended' (Fmt $run.endedAt); KV 'Stopped' $run.stoppedReason
    KV 'Iterations' "$($s.done) done · $($s.passed) pass · $($s.failed) fail · $(N $s.successPct)%"
    KV 'Auto-connect avg/min/max (ms)' ("{0} / {1} / {2}" -f (Ternary ($null -ne $s.avgConnectMs) $s.avgConnectMs '-'), (Ternary ($null -ne $s.minConnectMs) $s.minConnectMs '-'), (Ternary ($null -ne $s.maxConnectMs) $s.maxConnectMs '-'))
    KV 'IPv4 avg (ms)' $s.avgIpv4Ms; KV 'IPv6 avg (ms)' $s.avgIpv6Ms
    KV 'Ping4 avg RTT (ms) / loss %' ("{0} / {1}" -f (Ternary ($null -ne $s.avgPing4Ms) (N $s.avgPing4Ms) '-'), (Ternary ($null -ne $s.ping4LossPct) (N $s.ping4LossPct) '-'))
    KV 'Ping6 avg RTT (ms) / loss %' ("{0} / {1}" -f (Ternary ($null -ne $s.avgPing6Ms) (N $s.avgPing6Ms) '-'), (Ternary ($null -ne $s.ping6LossPct) (N $s.ping6LossPct) '-'))
    KV 'Most common failure' $s.topReason
    [void]$sb.Append("`n")
    [void]$sb.Append((($ITERATION_HEADERS | ForEach-Object { Cell $_ }) -join ',')).Append("`n")
    foreach ($it in $run.iterations) {
        $cells = [object[]](IterationRow $run $it)
        [void]$sb.Append([string]::Join(',', [string[]]@(foreach ($c in $cells) { Cell $c }))).Append("`n")
    }
    $sb.ToString()
}

# ===================================================================================== HTML / PDF report (same sections as the app PDF)
function HtmlEnc([string]$s) { [Net.WebUtility]::HtmlEncode([string]$s) }
function Stat($vals, [string]$unit = 'ms') {
    $a = @($vals | Where-Object { $null -ne $_ } | ForEach-Object { [double]$_ })
    if ($a.Count -eq 0) { return @('-', '-', '-', 0) }
    $m = $a | Measure-Object -Minimum -Average -Maximum
    @((N (R1 $m.Minimum)), (N (R1 $m.Average)), (N (R1 $m.Maximum)), $a.Count)
}

function ReportHtml($run) {
    $e = Events $run.iterations; $s = Summary $run.iterations; $b = $run.baseline; $its = @($run.iterations)
    $ok = ($s.failed -eq 0 -and $s.done -gt 0)
    $sb = New-Object Text.StringBuilder
    function A([string]$x) { [void]$sb.Append($x).Append("`n") }
    A '<!doctype html><html><head><meta charset="utf-8"><title>Wi-Fi Connect-Disconnect Test Report</title><style>'
    A '@page{size:A4;margin:14mm 12mm 16mm 12mm} body{font-family:Segoe UI,Helvetica,Arial,sans-serif;color:#111827;font-size:9.5pt;margin:0}'
    A 'h1{font-size:17pt;margin:0} h2{font-size:11.5pt;color:#1e3a8a;border-bottom:1.5px solid #1e3a8a;padding-bottom:2px;margin:16px 0 6px}'
    A '.hdr{background:#0f1f4b;color:#fff;padding:12px 14px;border-radius:6px} .hdr .sub{color:#c7d2fe;font-size:9pt;margin-top:3px}'
    A '.banner{margin:10px 0;padding:10px 14px;border-radius:6px;font-size:12pt;font-weight:600} .pass{background:#dcfce7;color:#14532d} .fail{background:#fee2e2;color:#7f1d1d}'
    A 'table{border-collapse:collapse;width:100%;margin:4px 0} th{background:#eef2ff;color:#1e3a8a;text-align:left;font-weight:600} th,td{border:1px solid #d1d5db;padding:3px 6px;vertical-align:top}'
    A 'td.n{text-align:right;font-variant-numeric:tabular-nums} .kv td:first-child{width:34%;color:#4b5563} .ok{color:#15803d;font-weight:600} .bad{color:#b91c1c;font-weight:600}'
    A '.small{font-size:8pt;color:#4b5563} h2{break-after:avoid;page-break-after:avoid} tr{break-inside:avoid;page-break-inside:avoid} .mono{font-family:Consolas,monospace;font-size:7.5pt;color:#374151} .it td{font-size:8pt} ol{margin:4px 0 4px 18px;padding:0}'
    A '</style></head><body>'
    A "<div class='hdr'><h1>Wi-Fi Connect-Disconnect Test Report</h1><div class='sub'>Test Case 3 · Run $(HtmlEnc $run.runId) · $(HtmlEnc $run.deviceName) · $(HtmlEnc (Fmt $run.startedAt)) → $(HtmlEnc (Fmt $run.endedAt))</div></div>"
    A "<div class='banner $(Ternary $ok 'pass' 'fail')'>$($e.iterations) iterations performed — $($s.passed) PASS · $($s.failed) FAIL · $(N $s.successPct)% success$(Ternary $run.stoppedReason " · $(HtmlEnc $run.stoppedReason)" '')</div>"

    A '<h2>Event pass / fail ratios</h2><table><tr><th>Event</th><th>Pass</th><th>Fail</th><th>Not reached</th><th>Pass / fail ratio</th><th>Pass %</th></tr>'
    foreach ($row in @(@('Wi-Fi auto-connect', $e.connect), @('IPv4 address', $e.ipv4), @('IPv4 ping', $e.ping4), @('IPv6 address', $e.ipv6), @('IPv6 ping', $e.ping6), @('Overall iteration', $e.overall))) {
        $r = $row[1]; $p = RatioPct $r
        A "<tr><td>$($row[0])</td><td class='n ok'>$($r.pass)</td><td class='n $(Ternary ($r.fail -gt 0) 'bad' '')'>$($r.fail)</td><td class='n'>$($r.notReached)</td><td class='n'>$($r.pass) : $($r.fail)</td><td class='n'>$(Ternary ($null -ne $p) "$(N $p)%" '-')</td></tr>"
    }
    A "</table><div class='small'>&ldquo;Not reached&rdquo; = an earlier step already failed in that iteration, so this event was never attempted (not counted as a fail).</div>"

    A '<h2>Test device (Windows laptop)</h2><table class="kv">'
    foreach ($kv in @(@('Device name', $run.deviceName), @('Model', $run.deviceModel), @('Operating system', $run.android), @('Wi-Fi adapter / driver', $run.firmware), @('Client MAC', $b.clientMac), @('Tester', $run.tester), @('Tool', "WiFi_ConnDisc_Test.ps1 v$ScriptVersion"))) { A "<tr><td>$($kv[0])</td><td>$(HtmlEnc $kv[1])</td></tr>" }
    A '</table><h2>ONT and Wi-Fi link (baseline)</h2><table class="kv">'
    foreach ($kv in @(@('ONT model', $run.ont.model), @('ONT firmware', $run.ont.firmware), @('ONT serial', $run.ont.serial), @('SSID', $b.ssid), @('BSSID', $b.bssid), @('Band / channel', "$($b.band) · ch $($b.channel)"), @('RSSI', "$($b.rssi) dBm (from Windows signal quality)"), @('Link rate', "$($b.linkMbps) Mbps"), @('IPv4 / gateway', "$($b.ipv4) / $($b.gateway)"), @('IPv6', (@($b.ipv6) -join ' ')))) { A "<tr><td>$($kv[0])</td><td>$(HtmlEnc $kv[1])</td></tr>" }
    A '</table>'

    A '<h2>Test agenda (per iteration)</h2><ol>'
    A "<li>Disable the Wi-Fi adapter, confirm OFF, hold <b>$($Cfg.offSeconds) s</b>.</li>"
    A "<li>Enable the adapter; time to radio up and to auto-connect to <b>$(HtmlEnc $b.ssid)</b> (limit $($Cfg.connectTimeoutSec) s).</li>"
    A "<li>Time to IPv4 (DHCPv4, APIPA = fail) and global IPv6 (SLAAC/DHCPv6), limit $($Cfg.ipTimeoutSec) s$(Ternary $Cfg.requireIpv6 '' ' (IPv6 optional)'); &ldquo;Validated&rdquo; = Windows NCSI reports Internet.</li>"
    A "<li>Wait <b>$($Cfg.prePingDelaySec) s</b>, ping $(Ternary (PingV4) (HtmlEnc $Cfg.ipv4Target) '—'), wait <b>$($Cfg.pingGapSec) s</b>, ping $(Ternary (PingV6) (HtmlEnc $Cfg.ipv6Target) '—') — $(HtmlEnc (PingDescribe)).</li>"
    A "<li>On failure: stage + reason + exact lower-layer cause (WLAN AutoConfig / DHCP / DHCPv6 / NCSI event logs). Then $($Cfg.gapSeconds) s gap and repeat ($(Ternary ($Cfg.iterations -eq 0) 'until stopped' "$($Cfg.iterations) iterations")).</li></ol>"
    A "<table class='kv'><tr><td>Configuration</td><td>$(HtmlEnc (ConfigDescribe))</td></tr><tr><td>Lower-layer logs</td><td>$(HtmlEnc $run.logCapture)</td></tr></table>"

    A '<h2>Timing statistics</h2><table><tr><th>KPI</th><th>Min</th><th>Avg</th><th>Max</th><th>Samples</th></tr>'
    $rows = @(
        @('Wi-Fi OFF confirm (ms)', ($its | ForEach-Object { $_.offConfirmMs })), @('Radio ON (ms)', ($its | ForEach-Object { $_.radioOnMs })),
        @('Auto-connect (ms from ON)', ($its | ForEach-Object { $_.connectMs })), @('IPv4 (ms from ON)', ($its | ForEach-Object { $_.ipv4Ms })),
        @('IPv4 (ms after association)', ($its | ForEach-Object { $_.ipv4AfterAssocMs })), @('IPv6 (ms from ON)', ($its | ForEach-Object { $_.ipv6Ms })),
        @('IPv6 (ms after association)', ($its | ForEach-Object { $_.ipv6AfterAssocMs })), @('Internet validated – NCSI (ms from ON)', ($its | ForEach-Object { $_.validatedMs })),
        @('Ping IPv4 avg RTT (ms)', ($its | ForEach-Object { if ($_.ping4) { $_.ping4.avgMs } })), @('Ping IPv6 avg RTT (ms)', ($its | ForEach-Object { if ($_.ping6) { $_.ping6.avgMs } })),
        @('Ping IPv4 first reply (ms)', ($its | ForEach-Object { if ($_.ping4) { $_.ping4.firstReplyMs } })), @('Ping IPv6 first reply (ms)', ($its | ForEach-Object { if ($_.ping6) { $_.ping6.firstReplyMs } }))
    )
    foreach ($r in $rows) { $st = Stat $r[1]; A "<tr><td>$($r[0])</td><td class='n'>$($st[0])</td><td class='n'>$($st[1])</td><td class='n'>$($st[2])</td><td class='n'>$($st[3])</td></tr>" }
    A "</table><div class='small'>Ping loss: IPv4 $(Ternary ($null -ne $s.ping4LossPct) "$(N $s.ping4LossPct)%" '-') · IPv6 $(Ternary ($null -ne $s.ping6LossPct) "$(N $s.ping6LossPct)%" '-')</div>"

    $fails = @($its | Where-Object { -not $_.passed })
    A '<h2>Failure causes</h2>'
    if ($fails.Count -eq 0) { A '<div class="small">No failed iterations.</div>' } else {
        A '<table><tr><th>Stage</th><th>Reason</th><th>Count</th><th>Exact lower-layer cause</th></tr>'
        foreach ($g in ($fails | Group-Object { "$($STAGE[$_.failStage])|$($_.reason)" } | Sort-Object Count -Descending)) {
            $f = $g.Group[0]; $causes = (@($g.Group | ForEach-Object { $_.logCause } | Where-Object { $_ } | Select-Object -Unique) -join '<br>')
            A "<tr><td>$(HtmlEnc $STAGE[$f.failStage])</td><td>$(HtmlEnc $f.reason)</td><td class='n'>$($g.Count)</td><td>$(Ternary $causes $causes '<span class=small>—</span>')</td></tr>"
        }
        A '</table>'
    }

    A '<h2>Iterations</h2><table class="it"><tr><th>#</th><th>Result</th><th>OFF ok</th><th>Radio</th><th>Connect</th><th>IPv4</th><th>IPv6</th><th>Valid.</th><th>Ping4 recv / avg</th><th>Ping6 recv / avg</th><th>RSSI</th><th>Reason / lower-layer cause</th></tr>'
    foreach ($it in $its) {
        $p4 = Ternary $it.ping4 "$($it.ping4.received)/$($it.ping4.sent) · $(N $it.ping4.avgMs)" '-'
        $p6 = Ternary $it.ping6 "$($it.ping6.received)/$($it.ping6.sent) · $(N $it.ping6.avgMs)" '-'
        $why = HtmlEnc $it.reason; if ($it.logCause) { $why += "<br><span class='bad'>$(HtmlEnc $it.logCause)</span>" }
        if (@($it.logLines).Count) { $why += "<div class='mono'>$((@($it.logLines) | Select-Object -Last 4 | ForEach-Object { HtmlEnc $_ }) -join '<br>')</div>" }
        if (@($it.warnings).Count) { $why += "<div class='small'>⚠ $(HtmlEnc (@($it.warnings) -join '; '))</div>" }
        $rssi = Ternary ($it.link -and $it.link.rssi -ne 0) $it.link.rssi '-'
        A "<tr><td class='n'>$($it.index)</td><td class='$(Ternary $it.passed 'ok' 'bad')'>$(Ternary $it.passed 'PASS' ('FAIL · ' + $STAGE[$it.failStage]))</td><td class='n'>$(N $it.offConfirmMs)</td><td class='n'>$(N $it.radioOnMs)</td><td class='n'>$(N $it.connectMs)</td><td class='n'>$(N $it.ipv4Ms)</td><td class='n'>$(N $it.ipv6Ms)</td><td class='n'>$(N $it.validatedMs)</td><td class='n'>$p4</td><td class='n'>$p6</td><td class='n'>$rssi</td><td>$why</td></tr>"
    }
    A "</table><div class='small'>Times in ms from the Wi-Fi ON command unless stated. Generated $(HtmlEnc (Get-Date).ToString('yyyy-MM-dd HH:mm')) by WiFi_ConnDisc_Test.ps1 v$ScriptVersion (ONT WiFi Heatmap toolkit).</div>"
    A '</body></html>'
    $sb.ToString()
}

function Find-Browser {
    if ($Browser) { return $Browser }
    foreach ($p in @("${env:ProgramFiles(x86)}\Microsoft\Edge\Application\msedge.exe", "$env:ProgramFiles\Microsoft\Edge\Application\msedge.exe",
            "$env:ProgramFiles\Google\Chrome\Application\chrome.exe", "${env:ProgramFiles(x86)}\Google\Chrome\Application\chrome.exe", "$env:LOCALAPPDATA\Google\Chrome\Application\chrome.exe")) {
        if ($p -and (Test-Path $p)) { return $p }
    }
    ''
}

function Write-Pdf([string]$html, [string]$pdf) {
    $b = Find-Browser
    if (-not $b) { Say '  PDF skipped – Microsoft Edge / Chrome not found (open the .html and print to PDF)' 'Yellow'; return $false }
    $prof = Join-Path ([IO.Path]::GetTempPath()) ('wifi-test-pdf-' + [guid]::NewGuid().ToString('N'))
    $full = (Resolve-Path -LiteralPath $html).Path
    $uri = 'file:///' + (($full -replace '\\', '/').TrimStart('/') -replace ' ', '%20' -replace '#', '%23')
    $ba = @('--headless', '--disable-gpu', '--no-sandbox', '--no-first-run', "--user-data-dir=$prof", '--no-pdf-header-footer', '--print-to-pdf-no-header', "--print-to-pdf=$pdf", $uri)
    try { $p = Start-Process -FilePath $b -ArgumentList ($ba | ForEach-Object { if ($_ -match '\s') { '"' + $_ + '"' } else { $_ } }) -PassThru -WindowStyle Hidden -ErrorAction Stop } catch { $p = Start-Process -FilePath $b -ArgumentList $ba -PassThru }
    if (-not $p.WaitForExit(90000)) { try { $p.Kill() } catch { } }
    Remove-Item -Recurse -Force $prof -ErrorAction SilentlyContinue
    Test-Path $pdf
}

# ===================================================================================== Google Sheet sync (same Apps Script action as the apps)
function Sync-Sheet($run, [string]$pdfPath, [string]$logText) {
    $s = Summary $run.iterations; $e = Events $run.iterations; $b = $run.baseline
    $rows = New-Object Collections.ArrayList
    foreach ($it in $run.iterations) { [void]$rows.Add([object[]](IterationRow $run $it)) }
    $payload = [ordered]@{
        action = 'sync_cd'; apiKey = $ApiKey
        run = [ordered]@{
            runId = $run.runId; deviceId = $run.deviceId; deviceName = $run.deviceName; deviceModel = $run.deviceModel; android = $run.android; firmware = $run.firmware
            tester = $run.tester; source = $run.source; ssid = $b.ssid; band = $b.band; channel = $b.channel; bssid = $b.bssid; clientMac = $b.clientMac
            baselineRssi = $b.rssi; start = (Fmt $run.startedAt); end = (Fmt $run.endedAt)
            planned = $Cfg.iterations; done = $s.done; passed = $s.passed; failed = $s.failed; successPct = $s.successPct
            avgConnectMs = $s.avgConnectMs; minConnectMs = $s.minConnectMs; maxConnectMs = $s.maxConnectMs; avgIpv4Ms = $s.avgIpv4Ms; avgIpv6Ms = $s.avgIpv6Ms
            avgPing4Ms = $s.avgPing4Ms; avgPing6Ms = $s.avgPing6Ms; ping4LossPct = $s.ping4LossPct; ping6LossPct = $s.ping6LossPct
            topReason = $s.topReason; config = (ConfigDescribe); stoppedReason = $run.stoppedReason
            ontModel = $run.ont.model; ontFirmware = $run.ont.firmware; ontSerial = $run.ont.serial
            connectRatio = (RatioText $e.connect); ipv4Ratio = (RatioText $e.ipv4); ping4Ratio = (RatioText $e.ping4); ipv6Ratio = (RatioText $e.ipv6); ping6Ratio = (RatioText $e.ping6)
            logCapture = $run.logCapture
        }
        headers = $ITERATION_HEADERS
        rows = $rows.ToArray()
        rawJson = ($run | ConvertTo-Json -Depth 8 -Compress)
    }
    if ($pdfPath -and (Test-Path $pdfPath)) { $payload.pdfBase64 = [Convert]::ToBase64String([IO.File]::ReadAllBytes($pdfPath)) }
    if ($logText) { $payload.logText = $(if ($logText.Length -gt 3000000) { $logText.Substring($logText.Length - 3000000) } else { $logText }) }
    $json = ConvertTo-Json -InputObject $payload -Depth 8 -Compress
    [Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12
    $r = Invoke-RestMethod -Uri $ScriptUrl -Method Post -ContentType 'application/json; charset=utf-8' -Body ([Text.Encoding]::UTF8.GetBytes($json)) -TimeoutSec 120
    $r
}

# ===================================================================================== demo data (preview without touching Wi-Fi)
function Demo-Run {
    $rnd = New-Object Random 7
    $t0 = (NowMs) - 600000
    $base = [ordered]@{ ssid = 'ONT_5G_Demo'; bssid = 'a4:c6:4f:12:34:56'; band = '5 GHz'; channel = 36; rssi = -48; linkMbps = 866; clientMac = '3c:22:fb:aa:bb:cc'; ipv4 = '192.168.1.23'; ipv6 = @('2401:4900:1c2a:5e1::23', 'fe80::1c2:3ff:fe44:5566'); gateway = '192.168.1.1'; dns = @('192.168.1.1', '2401:4900:1c2a:5e1::1') }
    $its = @()
    for ($i = 1; $i -le 12; $i++) {
        $it = New-Iteration $i; $it.startedAt = $t0 + ($i - 1) * 45000; $it.wifiOnAt = $it.startedAt + 10400
        $it.offConfirmMs = 300 + $rnd.Next(250); $it.offHeldMs = 10000 + $rnd.Next(40); $it.radioOnMs = 700 + $rnd.Next(500)
        $it.link = $base; $it.dhcpServer = '192.168.1.1'; $it.leaseSec = 86400
        $mk = { param($tgt, $avg, $n, $recv) $r = @(); for ($k = 0; $k -lt $n; $k++) { if ($k -lt $recv) { $r += [double]($avg + $rnd.Next(-30, 30) / 10.0) } else { $r += $null } }; $p = PingStats $tgt 'ICMP 64 B, TTL auto, DF DONT (demo)' $r $(if ($recv -gt 0) { 900 + $rnd.Next(400) } else { $null }) 3200 ''; $p }
        if ($i -eq 5) {
            $it.failStage = 'CONNECT'; $it.reason = "SSID 'ONT_5G_Demo' is visible but Windows did not auto-connect within 60 s – check the profile is set to 'Connect automatically' / authentication (see lower-layer cause)"
            $it.logCause = 'WLAN connect failed – The network is not available. (Association rejected, status 17: AP cannot handle more stations)'
            $it.logLines = @('12-01 14:31:02.114 Error WLAN-AutoConfig [8002]: WLAN AutoConfig service failed to connect to a wireless network. | SSID: ONT_5G_Demo | Failure Reason:The network is not available.')
            $it.timeline = @([pscustomobject]@{ tMs = 0; event = 'Wi-Fi OFF command (disable adapter)' }, [pscustomobject]@{ tMs = 70400; event = 'FAIL at Auto-connect' })
            $its += $it; continue
        }
        $it.connectMs = 2600 + $rnd.Next(1400); $it.ipv4Ms = $it.connectMs + 400 + $rnd.Next(500); $it.ipv4AfterAssocMs = $it.ipv4Ms - $it.connectMs
        if ($i -ne 9) { $it.ipv6Ms = $it.ipv4Ms + 300 + $rnd.Next(1500); $it.ipv6AfterAssocMs = $it.ipv6Ms - $it.connectMs }
        $it.validatedMs = $it.ipv4Ms + 900 + $rnd.Next(800)
        $it.ping4 = & $mk '8.8.8.8' 12.4 5 5
        $it.ping4.reason = ''
        if ($i -eq 9) {
            $it.failStage = 'IPV6'; $it.reason = 'Only link-local IPv6 – no Router Advertisement with a global prefix (SLAAC) / DHCPv6 not answered within 30 s'
            $it.logCause = 'DHCPv6: Your computer was not able to obtain a DHCPv6 lease (no Advertise received)'
        } elseif ($i -eq 11) {
            $it.ping6 = & $mk '2001:4860:4860::8888' 15.1 5 0
            $it.ping6.lossPct = 100.0; $it.ping6.reason = 'No IPv6 ping replies from 2001:4860:4860::8888 although Windows reports Internet – ICMP filtered upstream or target unreachable over IPv6'
            $it.failStage = 'PING6'; $it.reason = $it.ping6.reason
        } else {
            $it.ping6 = & $mk '2001:4860:4860::8888' 14.8 5 $(if ($i -eq 3) { 4 } else { 5 })
            $it.ping6.reason = $(if ($i -eq 3) { 'IPv6 packet loss 20.0% (4/5) – unstable link or congestion' } else { '' })
            if ($i -eq 3) { $it.warnings = @($it.ping6.reason) }
        }
        $it.passed = ($it.failStage -eq 'NONE')
        $it.timeline = @([pscustomobject]@{ tMs = 0; event = 'Wi-Fi OFF command (disable adapter)' }, [pscustomobject]@{ tMs = 10400 + $it.connectMs; event = 'CONNECTED ONT_5G_Demo' }, [pscustomobject]@{ tMs = 10400 + $it.ipv4Ms; event = 'IPv4 192.168.1.23' }, [pscustomobject]@{ tMs = 30000; event = $(if ($it.passed) { 'PASS' } else { "FAIL at $($STAGE[$it.failStage])" }) })
        $it.endedAt = $it.startedAt + 40000
        $its += $it
    }
    [pscustomobject][ordered]@{
        runId = 'CD-DEMO-' + (Get-Date).ToString('yyyyMMdd-HHmm'); deviceId = 'WIN-DEMO'; deviceName = 'DEMO-LAPTOP'; deviceModel = 'Dell Latitude 5440 (demo)'
        android = 'Windows 11 Pro 23H2 (build 22631)'; firmware = 'Intel(R) Wi-Fi 6E AX211 160MHz · driver 23.60.0.10'; tester = 'Pritam'; source = 'Windows script (demo)'
        config = $Cfg; baseline = $base; iterations = $its; startedAt = $t0; endedAt = $t0 + 12 * 45000; stoppedReason = 'Completed'
        ont = [ordered]@{ model = $(Ternary $OntModel $OntModel 'HG8145X6 (demo)'); firmware = $(Ternary $OntFirmware $OntFirmware 'V5R021C00S210'); serial = $OntSerial; notes = '' }
        logCapture = 'Windows event logs: WLAN-AutoConfig, DHCP/DHCPv6 client, NCSI (demo)'
    }
}

# ===================================================================================== save outputs
function Save-Outputs($run, [string]$dir, [string]$logText) {
    New-Item -ItemType Directory -Force -Path $dir | Out-Null
    $bom = New-Object Text.UTF8Encoding $true
    $base = Join-Path $dir ("WiFi_ConnDisc_{0}_{1}" -f ($run.deviceName -replace '[^A-Za-z0-9]+', '-'), $run.runId)
    [IO.File]::WriteAllText("$base.csv", (RunCsv $run), $bom)
    [IO.File]::WriteAllText("$base.html", (ReportHtml $run), (New-Object Text.UTF8Encoding $false))
    [IO.File]::WriteAllText("$base.json", ($run | ConvertTo-Json -Depth 8), (New-Object Text.UTF8Encoding $false))
    if ($logText) { [IO.File]::WriteAllText("$base.log", $logText, (New-Object Text.UTF8Encoding $false)) }
    $pdf = ''
    if (-not $NoPdf) { if (Write-Pdf "$base.html" "$base.pdf") { $pdf = "$base.pdf" } }
    [pscustomobject]@{ base = $base; pdf = $pdf }
}

# ===================================================================================== main
if ($Demo) {
    Say 'DEMO – synthetic 12-iteration run (Wi-Fi is not touched)' 'Cyan'
    $run = Demo-Run
    $dir = Join-Path $OutDir ("DEMO_" + $run.runId)
    $o = Save-Outputs $run $dir "demo log`n"
    Say "Saved: $($o.base).csv / .html$(if ($o.pdf) { ' / .pdf' })" 'Green'
    return
}

if (-not $IsWin) { throw 'This script runs on Windows (use -Demo elsewhere).' }
$principal = New-Object Security.Principal.WindowsPrincipal([Security.Principal.WindowsIdentity]::GetCurrent())
if (-not $principal.IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)) { throw 'Run as Administrator (right-click → Run as administrator, or double-click Run_Test3.bat).' }

# interactive setup when started without parameters
if ($PSBoundParameters.Count -eq 0 -and [Environment]::UserInteractive) {
    function Ask([string]$q, $def) { $a = Read-Host "$q [$def]"; if ([string]::IsNullOrWhiteSpace($a)) { $def } else { $a.Trim() } }
    Say '=== Test Case 3 – Wi-Fi Connect-Disconnect (Windows) ===' 'Cyan'
    $Cfg.iterations = [int](Ask 'Iterations (0 = until Ctrl+C)' $Cfg.iterations)
    $Cfg.offSeconds = [int](Ask 'Wi-Fi OFF time (s)' $Cfg.offSeconds)
    $Cfg.pingType = (Ask 'Ping type ICMP/TCP/HTTP/HTTPS' $Cfg.pingType).ToUpper()
    $Cfg.pingIpVersion = (Ask 'IP version AUTO/IPV4/IPV6' $Cfg.pingIpVersion).ToUpper()
    $OntModel = Ask 'ONT model' $OntModel; $OntFirmware = Ask 'ONT firmware' $OntFirmware; $OntSerial = Ask 'ONT serial (optional)' $OntSerial
    $Tester = Ask 'Tester' $Tester
    if (Find-Wireshark) { $Capture = ((Ask 'Wireshark packet capture + packet root cause y/n' 'y') -match '^[yY]') }
    else { Say '  (Wireshark not installed: install it with Npcap for packet root cause - pktmon can still capture)' 'DarkGray'; $Capture = ((Ask 'Packet capture with pktmon (.pcapng) y/n' 'n') -match '^[yY]') }
}

$script:Nic = Find-WifiAdapter
$script:IfGuid = $script:Nic.InterfaceGuid
$script:V6Bound = $true
try { $script:V6Bound = [bool](Get-NetAdapterBinding -Name $script:Nic.Name -ComponentID ms_tcpip6 -ErrorAction Stop).Enabled } catch { }
if ($script:Nic.Status -ne 'Up') { throw "Wi-Fi adapter '$($script:Nic.Name)' is not connected. Connect the laptop to the ONT SSID first (tick 'Connect automatically')." }
$w0 = Get-WlanInfo
if (-not $w0.ssid) { throw 'Could not read the current SSID (netsh wlan show interfaces). Is Location / Wi-Fi access allowed for desktop apps?' }
$prof = (netsh wlan show profile name="$($w0.profile)" 2>$null) -join "`n"
if ($prof -and $prof -notmatch '(?im)Connection mode\s*:\s*Connect automatically') { Say "WARNING: profile '$($w0.profile)' is not set to 'Connect automatically' – auto-connect will fail." 'Yellow' }

$cs = $null; $os = $null
try { $cs = Get-CimInstance Win32_ComputerSystem; $os = Get-CimInstance Win32_OperatingSystem } catch { }
$drv = ''; try { $drv = (Get-NetAdapter -Name $script:Nic.Name).DriverVersion } catch { }
$runId = 'CD-' + (Get-Date).ToString('yyyyMMdd-HHmmss')
$run = [pscustomobject][ordered]@{
    runId = $runId; deviceId = 'WIN-' + ($script:Nic.MacAddress -replace '[-:]', ''); deviceName = $DeviceName
    deviceModel = $(if ($cs) { "$($cs.Manufacturer) $($cs.Model)".Trim() } else { 'Windows PC' })
    android = $(if ($os) { "$($os.Caption) $((Get-ItemProperty 'HKLM:\SOFTWARE\Microsoft\Windows NT\CurrentVersion' -ErrorAction SilentlyContinue).DisplayVersion) (build $($os.BuildNumber))" } else { 'Windows' })
    firmware = "$($script:Nic.InterfaceDescription) · driver $drv"
    tester = $Tester; source = 'Windows script'; config = $Cfg; baseline = (LinkBrief); iterations = @()
    startedAt = (NowMs); endedAt = 0; stoppedReason = ''
    ont = [ordered]@{ model = $OntModel; firmware = $OntFirmware; serial = $OntSerial; notes = '' }
    logCapture = 'Windows event logs: WLAN-AutoConfig, DHCP/DHCPv6 client, NCSI'
}
$dir = Join-Path $OutDir ("{0}_{1}" -f ($DeviceName -replace '[^A-Za-z0-9]+', '-'), $runId)
New-Item -ItemType Directory -Force -Path $dir | Out-Null

# make sure the DHCP client operational logs are on (logging only)
foreach ($l in @('Microsoft-Windows-Dhcp-Client/Operational', 'Microsoft-Windows-Dhcpv6-Client/Operational')) { try { & wevtutil sl $l /e:true 2>$null | Out-Null } catch { } }

Say ''
Say "=== Test Case 3 · $runId ===" 'Cyan'
Say "Laptop : $($run.deviceModel) · $($run.android)"
Say "Wi-Fi  : $($script:Nic.Name) · $($run.firmware)"
Say "SSID   : $($w0.ssid) · $($w0.bssid) · $($w0.band) ch $($w0.channel) · $($w0.rssi) dBm"
Say "ONT    : $OntModel $OntFirmware $OntSerial"
Say "Config : $(ConfigDescribe)"
Say "Output : $dir"
Say 'Agenda : OFF → hold → ON → auto-connect → IPv4/IPv6 → wait → ping v4 → gap → ping v6 → repeat   (Ctrl+C = stop, results are kept)' 'DarkGray'
Say ''

$etl = Join-Path $dir 'capture.etl'; $capturing = $false; $pcap = $null
if ($Capture) {
    $pcap = Start-PacketCapture @{ WIFI = $script:Nic } $dir $SnapLen
    if ($pcap -and $pcap.Ok) { Say "Wireshark capture ON ($($script:Nic.Name)) -> $($pcap.Dir) (keeps running across Wi-Fi OFF/ON)" 'DarkCyan' }
    elseif ($pcap) { Stop-PacketCapture $pcap; $pcap = $null; Say 'Wireshark dumpcap could not open the Wi-Fi adapter (Npcap missing / not admin?) - falling back to pktmon' 'Yellow' }
}
if ($Capture -and -not $pcap) {
    try { & pktmon filter remove 2>$null | Out-Null; & pktmon start --capture --pkt-size 0 --file-size 1024 --file-name "$etl" 2>&1 | Out-Null; $capturing = ($LASTEXITCODE -eq 0); if ($capturing) { Say 'Packet capture ON (pktmon)' 'DarkCyan' } else { Say 'pktmon could not start – capture skipped (Windows 10 2004+ needed)' 'Yellow' } }
    catch { Say 'pktmon not available – capture skipped' 'Yellow' }
}

$its = New-Object Collections.ArrayList
try {
    $i = 0
    while ($Cfg.iterations -eq 0 -or $i -lt $Cfg.iterations) {
        $i++
        Write-Host ("[{0}{1}] " -f $i, $(if ($Cfg.iterations) { "/$($Cfg.iterations)" } else { '' })) -NoNewline -ForegroundColor White
        $it = Invoke-Iteration $i $w0.ssid
        if (-not $it.passed) {
            Start-Sleep -Milliseconds 1500   # let the event logs flush
            $evs = Get-LowerEvents ($(if ($it.wifiOnAt) { $it.wifiOnAt } else { $it.startedAt }) - 300) (NowMs)
            $d = Decode-Lower $evs $it.failStage
            $it.logCause = $d.cause
            $it.logLines = @($d.lines)
        }
        [void]$its.Add($it)
        $c = Ternary ($null -ne $it.connectMs) ("conn {0:n1}s" -f ($it.connectMs / 1000.0)) 'conn -'
        $v4 = Ternary ($null -ne $it.ipv4Ms) ("v4 {0:n1}s" -f ($it.ipv4Ms / 1000.0)) 'v4 -'
        $v6 = Ternary ($null -ne $it.ipv6Ms) ("v6 {0:n1}s" -f ($it.ipv6Ms / 1000.0)) 'v6 -'
        $p4 = Ternary $it.ping4 "ping4 $($it.ping4.received)/$($it.ping4.sent) $(N $it.ping4.avgMs)ms" ''
        $p6 = Ternary $it.ping6 "ping6 $($it.ping6.received)/$($it.ping6.sent) $(N $it.ping6.avgMs)ms" ''
        if ($it.passed) { Say "$c · $v4 · $v6 · $p4 · $p6 → PASS" 'Green' }
        else { Say "$c · $v4 · $v6 · $p4 · $p6 → FAIL $($STAGE[$it.failStage]): $($it.reason)" 'Red'; if ($it.logCause) { Say "      lower layer: $($it.logCause)" 'Yellow' } }
        if ($Cfg.iterations -eq 0 -or $i -lt $Cfg.iterations) { Start-Sleep -Seconds $Cfg.gapSeconds }
    }
    $run.stoppedReason = 'Completed'
} catch [System.Management.Automation.PipelineStoppedException] {
    $run.stoppedReason = 'Stopped by user'
} catch {
    $run.stoppedReason = "Error: $($_.Exception.Message)"
    Say "ERROR: $($_.Exception.Message)" 'Red'
} finally {
    if ((AdapterStatus) -eq 'Disabled') { try { Enable-NetAdapter -Name $script:Nic.Name -Confirm:$false } catch { } }
    if (-not $run.stoppedReason) { $run.stoppedReason = 'Stopped by user (Ctrl+C)' }
    $run.endedAt = NowMs
    $run.iterations = @($its)
    if ($capturing) {
        try { & pktmon stop 2>&1 | Out-Null; & pktmon etl2pcap "$etl" --out (Join-Path $dir 'capture.pcapng') 2>&1 | Out-Null; Remove-Item $etl -ErrorAction SilentlyContinue; Say 'Packet capture saved: capture.pcapng (open in Wireshark)' 'DarkCyan' } catch { }
    }
    if ($pcap) { Stop-PacketCapture $pcap; Say "Wireshark capture saved: $(PcapSummaryText $pcap)" 'DarkCyan' }
    $lines = @(Get-LowerEvents ($run.startedAt - 1000) (NowMs) | ForEach-Object { $_.line })
    $logText = "# Lower-layer events – $runId – $($run.deviceName)`r`n# Logs: $($LOWER_LOGS -join ', ')`r`n" + ($lines -join "`r`n") + "`r`n"
    $o = Save-Outputs $run $dir $logText
    $pa = $null
    if (($pcap -or $capturing) -and @($run.iterations | Where-Object { -not $_.passed }).Count) { Say ''; $pa = Invoke-PcapAnalysis $dir }
    if (-not $NoWlanReport) {
        try { & netsh wlan show wlanreport 2>&1 | Out-Null; $wr = "$env:ProgramData\Microsoft\Windows\WlanReport\wlan-report-latest.html"; if (Test-Path $wr) { Copy-Item $wr (Join-Path $dir 'wlan-report.html') } } catch { }
    }
    $sum = Summary $run.iterations; $ev = Events $run.iterations
    Say ''
    Say "=== Result: $($sum.done) iterations · $($sum.passed) PASS · $($sum.failed) FAIL · $(N $sum.successPct)% ===" $(Ternary ($sum.failed -eq 0) 'Green' 'Yellow')
    Say "  Auto-connect $(RatioText $ev.connect)"
    Say "  IPv4 address $(RatioText $ev.ipv4)   ·   IPv4 ping $(RatioText $ev.ping4)"
    Say "  IPv6 address $(RatioText $ev.ipv6)   ·   IPv6 ping $(RatioText $ev.ping6)"
    Say "  Files: $($o.base).csv / .html$(if ($o.pdf) { ' / .pdf' }) / .log" 'Green'
    if ($pa) { Say "  Packet root cause: $($pa.Html)" 'Green' }
    if ($ScriptUrl) {
        try { $r = Sync-Sheet $run $o.pdf $logText; Say "  Google Sheet: $(if ($r.ok) { 'synced' } else { "failed – $($r.message)" })" $(Ternary $r.ok 'Green' 'Red') }
        catch { Say "  Google Sheet sync failed: $($_.Exception.Message)" 'Red' }
    }
    if ($o.pdf -and [Environment]::UserInteractive) { try { Invoke-Item $o.pdf } catch { } }
    if ($pa -and [Environment]::UserInteractive) { try { Invoke-Item $pa.Html } catch { } }
}
