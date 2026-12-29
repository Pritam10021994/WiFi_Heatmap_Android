<#
.SYNOPSIS
    Test Case 4 for a Windows laptop: ONT boot-up cycle – LAN IP allocation, Internet-up time and ping on
    the laptop's LAN media (Ethernet, and the laptop Wi-Fi if it is on the ONT too). No ONT SSH / Telnet / GUI login.
    The Android Wi-Fi client is measured by the ONT WiFi Heatmap app (Test Case 4 tile) with the same CSV columns.

.DESCRIPTION
    The ONT power is NOT controlled by this script – your PDU / APC power script does that (power cuts,
    2 s delays, power ON). This script only watches the laptop side and captures every boot:

      1. Wait for the ONT to go down    – Ethernet link loss (and Wi-Fi loss). Every further cut in the same
                                          cycle (flow chart: ON X s → cut → 2 s → ON …) is counted.
      2. ONT power-ON (T0)              – the moment the laptop detects the ONT is back ON: the first link-up
                                          after the power cut (Ethernet link, or Wi-Fi association if first).
      3. Boot-up, per medium            – link up, IPv4 (DHCP) and global IPv6 (SLAAC / DHCPv6) with times
                                          from T0 and from link-up, gateway, DNS, DHCP lease (new / reused),
                                          ONT LAN reachable, Internet IPv4 / IPv6 (first reply from the
                                          ping targets) and Windows NCSI Internet status for IPv4 / IPv6.
      4. Ping                           – 10 x IPv4 (8.8.8.8) and 10 x IPv6 (2001:4860:4860::8888), 1000 ms
                                          gap, on each medium from its own source address, all in parallel.
      5. Failure root cause             – stage + reason + lower-layer cause from the Windows event logs.
    Outputs (results\<PC>_<RunId>\): per-iteration CSV (one row per medium), HTML + PDF report with charts,
    lower-layer .log, run JSON.

    Run as Administrator (event logs / NCSI). Easiest: double-click Run_Test4.bat and answer the questions.

.EXAMPLE
    .\ONT_Bootup_Test.ps1                                         # interactive – asks iterations first (Enter = 10)
.EXAMPLE
    .\ONT_Bootup_Test.ps1 -Iterations 10 -WifiAdapter none -OntModel gnx46     # Ethernet only
.EXAMPLE
    .\ONT_Bootup_Test.ps1 -Iterations 250
.EXAMPLE
    .\ONT_Bootup_Test.ps1 -Demo                                   # sample report, touches nothing
#>
[CmdletBinding()]
param(
    [int]$Iterations = 0,                  # ONT boot-ups to capture (asked first when not given; Enter = 10)
    # ---------------- media
    [string]$EthAdapter = '',              # Ethernet adapter name (auto); 'none' = skip Ethernet
    [string]$WifiAdapter = '',             # Wi-Fi adapter name (auto);   'none' = skip Wi-Fi
    [string]$OntIp = '',                   # ONT LAN IP (auto = current gateway, else 192.168.1.1)
    # ---------------- boot detection / timing
    [int]$WaitDownTimeoutSec = 0,          # 0 = wait for the power script forever
    [int]$BootTimeoutSec = 300,            # from the last power cut: limit for link + IPv4 + IPv6 + Internet on every medium
    [int]$SettleSec = 5,                   # after everything is up, before the pings
    [switch]$Ipv6Optional,                 # IPv6 missing = warning instead of FAIL
    [switch]$WifiKick,                     # if Wi-Fi has not reconnected 30 s after Ethernet got IPv4, 'netsh wlan connect'
    # ---------------- ping (Test Case 4 defaults: 10 pings, 1000 ms gap)
    [string]$Ipv4Target = '8.8.8.8',
    [string]$Ipv6Target = '2001:4860:4860::8888',
    [int]$PingCount = 10,
    [int]$PingIntervalMs = 1000,
    [int]$PingTimeoutMs = 1000,
    [int]$PacketSize = 0,                  # 0 = ping.exe default (32 B)
    [string]$PingExe = 'ping.exe',
    # ---------------- details / outputs
    [string]$OntModel = '',
    [string]$OntFirmware = '',
    [string]$OntSerial = '',
    [string]$Tester = $env:USERNAME,
    [string]$DeviceName = $env:COMPUTERNAME,
    [string]$OutDir = '',
    [switch]$NoPdf,
    [switch]$Capture,                      # Wireshark capture on the measured adapters + packet root cause at the end
    [switch]$NoCapture,
    [int]$SnapLen = 1024,                  # bytes kept per packet (0 = full packets)
    [string]$Browser = '',
    [switch]$Demo
)

$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot 'Pcap_Tools.ps1')
[Threading.Thread]::CurrentThread.CurrentCulture = [Globalization.CultureInfo]::InvariantCulture
$INV = [Globalization.CultureInfo]::InvariantCulture
$ScriptVersion = '1.4.0'
# 1.0.0  first laptop kit (Ethernet + Wi-Fi)
# 1.1.0  no ONT Telnet/SSH/GUI login, iterations prompt (default 10)
# 1.2.0  T0 = laptop detects the ONT ON (first link-up / Wi-Fi association), no marker file
# 1.3.0  IPv4 time = DHCPACK when Windows re-applies its cached lease; stale pre-outage NCSI ignored
# 1.4.0  optional Wireshark capture per adapter + packet root cause report (PCAP_RootCause.ps1)
$IsWin = ($env:OS -eq 'Windows_NT')
if (-not $OutDir) { $OutDir = Join-Path $PSScriptRoot 'results' }

# ===================================================================================== basics
function NowMs { [DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds() }
function Pause-Ms([int]$ms) { if ($ms -gt 0) { Start-Sleep -Milliseconds $ms } }
function Fmt([long]$ms) { if ($ms -gt 0) { [DateTimeOffset]::FromUnixTimeMilliseconds($ms).LocalDateTime.ToString('yyyy-MM-dd HH:mm:ss') } else { '' } }
function FmtT([long]$ms) { if ($ms -gt 0) { [DateTimeOffset]::FromUnixTimeMilliseconds($ms).LocalDateTime.ToString('HH:mm:ss.f') } else { '' } }
function R1($v) { if ($null -eq $v) { return $null }; return [math]::Round([double]$v, 1) }
function Sec($ms) { if ($null -eq $ms) { return $null }; return [math]::Round([double]$ms / 1000.0, 1) }
function MinOf($list) { $a = @($list | Where-Object { $null -ne $_ }); if ($a.Count -eq 0) { return $null }; return ($a | Measure-Object -Minimum).Minimum }
function MaxOf($list) { $a = @($list | Where-Object { $null -ne $_ }); if ($a.Count -eq 0) { return $null }; return ($a | Measure-Object -Maximum).Maximum }
function Say([string]$t, [string]$c = 'Gray') { Write-Host $t -ForegroundColor $c }
function OneLine([string]$s, [int]$max = 300) { $x = ($s -replace '\s*[\r\n]+\s*', ' | ').Trim(); if ($x.Length -gt $max) { $x.Substring(0, $max) + '...' } else { $x } }
function Ternary($c, $a, $b) { if ($c) { $a } else { $b } }
function N($v) {
    if ($null -eq $v) { return '' }
    if ($v -is [double] -or $v -is [single] -or $v -is [decimal]) { return ([double]$v).ToString('0.###', $INV) }
    [string]$v
}
function YN($b) { if ($null -eq $b) { '' } elseif ($b) { 'Yes' } else { 'No' } }

$MEDIA = @('ETH', 'WIFI')
$MNAME = @{ ETH = 'Ethernet'; WIFI = 'Wi-Fi' }
$STAGE = @{ NONE = '—'; DOWN = 'ONT power loss'; LINK = 'Link / Wi-Fi reconnect'; IPV4 = 'IPv4 (DHCP)'; IPV6 = 'IPv6'; INET4 = 'Internet IPv4'; INET6 = 'Internet IPv6'; PING4 = 'Ping IPv4'; PING6 = 'Ping IPv6'; ABORTED = 'Aborted' }

# ===================================================================================== IP helpers
function V6Kind([string]$addr) {
    $a = $null
    if (-not [Net.IPAddress]::TryParse(($addr -split '%')[0], [ref]$a)) { return 'OTHER' }
    if ([string]$a.AddressFamily -ne 'InterNetworkV6') { return 'OTHER' }
    if ($a.IsIPv6LinkLocal) { return 'LINK_LOCAL' }
    $b0 = $a.GetAddressBytes()[0]
    if (($b0 -band 0xfe) -eq 0xfc) { return 'ULA' }
    if (($b0 -band 0xe0) -eq 0x20) { return 'GLOBAL' }
    'OTHER'
}
function GlobalV6($list) { @($list | Where-Object { (V6Kind $_) -eq 'GLOBAL' }) }
function IsApipa([string]$v4) { $v4 -like '169.254.*' }
function SameSubnet24([string]$a, [string]$b) { if (-not $a -or -not $b) { return $true }; (($a -split '\.')[0..2] -join '.') -eq (($b -split '\.')[0..2] -join '.') }

# ===================================================================================== adapters
$script:Med = @{}     # ETH / WIFI → @{ nic; guid; name; ifIndex; mac }

function Find-Adapters {
    $phys = @(Get-NetAdapter -Physical -ErrorAction SilentlyContinue | Where-Object { $_.InterfaceDescription -notmatch 'Bluetooth|Virtual|VPN|Hyper-V|TAP|Loopback' })
    $wifi = @($phys | Where-Object { $_.NdisPhysicalMedium -eq 9 -or $_.PhysicalMediaType -match '802\.11' -or $_.InterfaceDescription -match 'Wi-?Fi|Wireless|WLAN|802\.11' })
    $eth = @($phys | Where-Object { $wifi -notcontains $_ -and ($_.NdisPhysicalMedium -eq 14 -or $_.PhysicalMediaType -match '802\.3' -or $_.InterfaceDescription -match 'Ethernet|GbE|LAN|Realtek|Intel\(R\) Ethernet|USB.*(LAN|Ethernet)') })
    foreach ($p in @(@('ETH', $eth, $EthAdapter), @('WIFI', $wifi, $WifiAdapter))) {
        $m = $p[0]; $list = @($p[1]); $want = [string]$p[2]
        if ($want -eq 'none') { continue }
        if ($want) { $list = @(Get-NetAdapter -ErrorAction SilentlyContinue | Where-Object { $_.Name -eq $want -or $_.InterfaceDescription -eq $want }) }
        if ($list.Count -eq 0) { Say "  $($MNAME[$m]) adapter $(if ($want) { "'$want' " })not found – $($MNAME[$m]) will be skipped" 'Yellow'; continue }
        $up = @($list | Where-Object { $_.Status -eq 'Up' })
        $n = Ternary ($up.Count -gt 0) $up[0] $list[0]
        $script:Med[$m] = @{ nic = $n; guid = [string]$n.InterfaceGuid; name = $n.Name; ifIndex = [int]$n.ifIndex; mac = ($n.MacAddress -replace '-', ':').ToLower(); desc = $n.InterfaceDescription }
    }
}

function DotNetNic([string]$guid) {
    foreach ($n in [Net.NetworkInformation.NetworkInterface]::GetAllNetworkInterfaces()) { if ($n.Id -eq $guid) { return $n } }
    $null
}

<# Fast state of one medium (no CIM calls – safe to poll every 250 ms). #>
function MediaState([string]$m) {
    $o = [ordered]@{ up = $false; v4 = ''; v6 = @(); gw4 = ''; gw6 = ''; dns = @(); dhcp = ''; speedMbps = 0 }
    $n = DotNetNic $script:Med[$m].guid
    if ($null -eq $n) { return $o }
    $o.up = ([string]$n.OperationalStatus -eq 'Up')
    if (-not $o.up) { return $o }
    try { $o.speedMbps = [long]($n.Speed / 1000000) } catch { }
    try {
        $p = $n.GetIPProperties()
        foreach ($u in $p.UnicastAddresses) {
            if ([string]$u.Address.AddressFamily -eq 'InterNetwork' -and -not $o.v4) { $o.v4 = $u.Address.ToString() }
            elseif ([string]$u.Address.AddressFamily -eq 'InterNetworkV6') {
                $st = 'Preferred'; try { $st = [string]$u.DuplicateAddressDetectionState } catch { }
                if ($st -eq 'Preferred' -or $st -eq 'Deprecated') { $o.v6 += ($u.Address.ToString() -split '%')[0] }
            }
        }
        foreach ($g in $p.GatewayAddresses) {
            $ga = $g.Address.ToString()
            if ([string]$g.Address.AddressFamily -eq 'InterNetwork' -and $ga -ne '0.0.0.0' -and -not $o.gw4) { $o.gw4 = $ga }
            if ([string]$g.Address.AddressFamily -eq 'InterNetworkV6' -and -not $o.gw6) { $o.gw6 = ($ga -split '%')[0] }
        }
        $o.dns = @($p.DnsAddresses | ForEach-Object { ($_.ToString() -split '%')[0] })
        $o.dhcp = (@($p.DhcpServerAddresses | ForEach-Object { $_.ToString() }) -join ' ')
    } catch { }
    $o
}

function Get-WlanInfo([string]$name) {
    $o = [ordered]@{ ssid = ''; bssid = ''; band = ''; channel = 0; rssi = 0; linkMbps = 0; rxMbps = 0; radio = ''; state = ''; profile = '' }
    $block = $null; $cur = @()
    $lines = @(netsh wlan show interfaces 2>$null)
    $blocks = @(); foreach ($l in $lines) { if ($l -match '^\s*Name\s*:' -and $cur.Count) { $blocks += , $cur; $cur = @() }; $cur += $l }; if ($cur.Count) { $blocks += , $cur }
    foreach ($b in $blocks) { if (($b -join "`n") -match ('(?m)^\s*Name\s*:\s*' + [regex]::Escape($name) + '\s*$')) { $block = $b } }
    if ($null -eq $block -and $blocks.Count) { $block = $blocks[0] }
    if ($null -eq $block) { return $o }
    $kv = @{}
    foreach ($l in $block) { if ($l -match '^\s*([^:]+?)\s*:\s(.*)$') { $kv[$matches[1].Trim()] = $matches[2].Trim() } }
    function G($keys) { foreach ($k in $keys) { if ($kv.ContainsKey($k) -and $kv[$k]) { return $kv[$k] } }; '' }
    $o.ssid = G @('SSID'); $o.bssid = G @('AP BSSID', 'BSSID'); $o.radio = G @('Radio type'); $o.state = G @('State'); $o.profile = G @('Profile')
    $ch = G @('Channel'); if ($ch -match '(\d+)') { $o.channel = [int]$matches[1] }
    $tx = G @('Transmit rate (Mbps)'); if ($tx -match '([\d.]+)') { $o.linkMbps = [int][double]$matches[1] }
    $rx = G @('Receive rate (Mbps)'); if ($rx -match '([\d.]+)') { $o.rxMbps = [int][double]$matches[1] }
    $sig = G @('Signal'); $rs = G @('Rssi', 'RSSI')
    if ($rs -match '(-?\d+)') { $o.rssi = [int]$matches[1] } elseif ($sig -match '(\d+)\s*%') { $o.rssi = [int]([int]$matches[1] / 2 - 100) }
    $band = G @('Band')
    if ($band -match '([\d.]+)\s*GHz') { $o.band = "$($matches[1]) GHz" } elseif ($o.channel -ge 1 -and $o.channel -le 14) { $o.band = '2.4 GHz' } elseif ($o.channel -ge 32) { $o.band = '5 GHz' }
    $o
}

function NcsiState([int]$ifIndex) {
    try {
        $p = Get-NetConnectionProfile -InterfaceIndex $ifIndex -ErrorAction Stop | Select-Object -First 1
        return @{ v4 = ([string]$p.IPv4Connectivity -eq 'Internet'); v6 = ([string]$p.IPv6Connectivity -eq 'Internet'); text = "v4 $($p.IPv4Connectivity) · v6 $($p.IPv6Connectivity)" }
    } catch { return @{ v4 = $false; v6 = $false; text = '' } }
}

<# Slow details (CIM) – read once per iteration after the boot settled. #>
function DhcpDetails([int]$ifIndex) {
    $o = @{ leaseSec = 0; leaseObtained = 0; v6Origin = ''; v4Origin = '' }
    try {
        $a = Get-NetIPAddress -InterfaceIndex $ifIndex -AddressFamily IPv4 -ErrorAction Stop | Where-Object { $_.IPAddress -notlike '169.254.*' } | Select-Object -First 1
        if ($a) { $o.v4Origin = [string]$a.PrefixOrigin; if ([string]$a.PrefixOrigin -eq 'Dhcp') { $o.leaseSec = [long]$a.ValidLifetime.TotalSeconds } }
    } catch { }
    try {
        $c = Get-CimInstance Win32_NetworkAdapterConfiguration -Filter "InterfaceIndex=$ifIndex" -ErrorAction Stop
        if ($c -and $c.DHCPLeaseObtained) { $o.leaseObtained = [DateTimeOffset]::new([datetime]$c.DHCPLeaseObtained).ToUnixTimeMilliseconds() }
        if ($c -and $c.DHCPLeaseObtained -and $c.DHCPLeaseExpires) { $o.leaseSec = [long]([datetime]$c.DHCPLeaseExpires - [datetime]$c.DHCPLeaseObtained).TotalSeconds }
    } catch { }
    try {
        $kinds = @(Get-NetIPAddress -InterfaceIndex $ifIndex -AddressFamily IPv6 -ErrorAction Stop | Where-Object { (V6Kind $_.IPAddress) -eq 'GLOBAL' } | ForEach-Object {
                switch ("$($_.PrefixOrigin)/$($_.SuffixOrigin)") {
                    { $_ -like 'Dhcp/*' } { 'DHCPv6'; break }
                    { $_ -like 'RouterAdvertisement/Random' } { 'SLAAC (temporary)'; break }
                    { $_ -like 'RouterAdvertisement/*' } { 'SLAAC'; break }
                    default { $_ }
                } })
        $o.v6Origin = (@($kinds | Select-Object -Unique) -join ' + ')
    } catch { }
    $o
}

# ===================================================================================== parallel ping engine (ping.exe per request, bound to the medium's source IP)
$PING_SB = {
    param([string]$exe, [string]$target, [bool]$v6, [string]$src, [int]$count, [int]$intervalMs, [int]$timeoutMs, [int]$size)
    $res = New-Object System.Collections.ArrayList
    for ($k = 1; $k -le $count; $k++) {
        $t0 = [DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds()
        $pa = @('-n', '1', '-w', "$timeoutMs", $(if ($v6) { '-6' } else { '-4' }))
        if ($src) { $pa += @('-S', $src) }
        if ($size -gt 0) { $pa += @('-l', "$size") }
        $pa += $target
        $txt = ''
        try { $txt = (& $exe @pa 2>&1 | Out-String) } catch { $txt = "PING ERROR: $($_.Exception.Message)" }
        $t1 = [DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds()
        [void]$res.Add([pscustomobject]@{ seq = $k; t0 = $t0; t1 = $t1; text = $txt })
        if ($k -lt $count) { $w = $intervalMs - ($t1 - $t0); if ($w -gt 0) { Start-Sleep -Milliseconds $w } }
    }
    , $res.ToArray()
}
$script:Pool = $null
function Open-Pool { if (-not $script:Pool) { $script:Pool = [runspacefactory]::CreateRunspacePool(1, 16); $script:Pool.Open() } }
function Close-Pool { if ($script:Pool) { try { $script:Pool.Close(); $script:Pool.Dispose() } catch { }; $script:Pool = $null } }

function Start-PingSeries([string]$target, [bool]$v6, [string]$src, [int]$count, [int]$intervalMs, [int]$timeoutMs) {
    Open-Pool
    $ps = [powershell]::Create(); $ps.RunspacePool = $script:Pool
    [void]$ps.AddScript($PING_SB).AddArgument($PingExe).AddArgument($target).AddArgument($v6).AddArgument($src).AddArgument($count).AddArgument($intervalMs).AddArgument($timeoutMs).AddArgument($PacketSize)
    [pscustomobject]@{ ps = $ps; h = $ps.BeginInvoke(); target = $target; v6 = $v6; src = $src; started = (NowMs) }
}
function Test-PingDone($job) { $job.h.IsCompleted }
function Receive-PingSeries($job) {
    $out = @()
    try { foreach ($r in $job.ps.EndInvoke($job.h)) { foreach ($x in @($r)) { $out += $x } } } catch { }
    try { $job.ps.Dispose() } catch { }
    , $out
}

<# One ping.exe reply → @{ rtt; note } (multi-locale "time=12ms", "<1ms"; Windows counts "Destination host unreachable" as received – we do not). #>
function Parse-PingText([string]$out) {
    $note = ''
    if ($out -match 'PING ERROR') { $note = OneLine $out 120 }
    elseif ($out -match 'needs to be fragmented|DF set') { $note = 'EMSGSIZE – packet needs fragmentation but DF set' }
    elseif ($out -match 'net unreachable|network unreachable') { $note = 'ENETUNREACH – destination net unreachable' }
    elseif ($out -match 'host unreachable') { $note = 'EHOSTUNREACH – destination host unreachable' }
    elseif ($out -match 'TTL expired') { $note = 'TTL expired in transit' }
    elseif ($out -match 'General failure|transmit failed') { $note = 'transmit failed (general failure – no route / source address not usable)' }
    elseif ($out -match 'could not find host|Ping request could not') { $note = 'target name could not be resolved' }
    elseif ($out -match 'timed out') { $note = 'timeout' }
    $m = [regex]::Match($out, '(?im)^.*?(?:time|zeit|temps|tiempo|tempo|czas)\s*([=<])\s*(\d+)\s*ms')
    if (-not $m.Success) { $m = [regex]::Match($out, '(?im)^\S.*?\s([=<])\s*(\d+)\s*ms(?!.*=)') }
    if ($m.Success -and $note -notlike 'E*' -and $note -notlike 'transmit*' -and $note -notlike 'TTL*') {
        $v = [double]$m.Groups[2].Value; if ($m.Groups[1].Value -eq '<') { $v = 0.5 }
        return @{ rtt = $v; note = '' }
    }
    if (-not $note) { $note = 'no reply' }
    @{ rtt = $null; note = $note }
}

function PingStats([string]$target, [string]$src, $records) {
    $rtts = @(); $notes = @(); $first = $null; $start = 0
    foreach ($r in @($records)) {
        if (-not $start) { $start = $r.t0 }
        $p = Parse-PingText $r.text
        $rtts += , $p.rtt
        if ($null -ne $p.rtt -and $null -eq $first) { $first = [long]($r.t0 - $start + $p.rtt) }
        if ($p.note -and $p.note -ne 'timeout' -and $notes -notcontains $p.note) { $notes += $p.note }
        elseif ($p.note -eq 'timeout' -and $notes -notcontains 'timeout') { $notes += 'timeout' }
    }
    $got = @($rtts | Where-Object { $null -ne $_ })
    $sent = $rtts.Count
    [pscustomobject][ordered]@{
        target = $target; src = $src; sent = $sent; received = $got.Count
        lossPct = $(if ($sent -eq 0) { 100.0 } else { R1 (($sent - $got.Count) * 100.0 / $sent) })
        minMs = $(if ($got.Count) { R1 (MinOf $got) } else { $null })
        avgMs = $(if ($got.Count) { R1 (($got | Measure-Object -Average).Average) } else { $null })
        maxMs = $(if ($got.Count) { R1 (MaxOf $got) } else { $null })
        firstReplyMs = $first; error = (@($notes | Where-Object { $_ -ne 'timeout' -or $got.Count -lt $sent }) -join '; ')
        rtts = @($rtts | ForEach-Object { if ($null -eq $_) { 'x' } else { N (R1 $_) } }) -join ' '
        reason = ''
    }
}

function PingReason($s, [string]$fam, [string]$medium) {
    if ($null -eq $s) { return '' }
    if ($s.received -eq $s.sent -and $s.sent -gt 0) { return '' }
    $err = ([string]$s.error).ToUpper()
    if ($err -match 'ENETUNREACH|TRANSMIT FAILED') { return "$fam network unreachable on $medium – no $fam default route / source address not usable" }
    if ($err -match 'EHOSTUNREACH') { return "$fam host unreachable on $medium – ICMP unreachable from the ONT / upstream" }
    if ($s.received -eq 0) { return "No $fam ping replies from $($s.target) on $medium – ONT WAN / NAT / firewall or upstream" }
    "$fam packet loss $($s.lossPct)% ($($s.received)/$($s.sent)) on $medium"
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
    $s = [DateTimeOffset]::FromUnixTimeMilliseconds($fromMs).LocalDateTime; $e = [DateTimeOffset]::FromUnixTimeMilliseconds($toMs).LocalDateTime
    foreach ($log in $LOWER_LOGS) {
        try {
            foreach ($ev in @(Get-WinEvent -FilterHashtable @{ LogName = $log; StartTime = $s; EndTime = $e } -ErrorAction Stop)) {
                $msg = ''; try { $msg = [string]$ev.Message } catch { }
                if (-not $msg) { $msg = ($ev.Properties | ForEach-Object { $_.Value }) -join ', ' }
                $out += [pscustomobject]@{ t = [DateTimeOffset]::new($ev.TimeCreated).ToUnixTimeMilliseconds(); log = $log; id = $ev.Id; level = [int]$ev.Level; msg = $msg
                    line = "$($ev.TimeCreated.ToString('MM-dd HH:mm:ss.fff')) $($ev.LevelDisplayName) $(ShortLog $log) [$($ev.Id)]: $(OneLine $msg 400)" }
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
<# Lower-layer cause for one failed medium (stage-aware; info events never count as a cause). #>
function Decode-Lower($events, [string]$stage, [string]$medium, [string]$ifName) {
    $WLAN_FAIL = @{ 8002 = 'WLAN connect failed'; 11002 = '802.11 association failed'; 11006 = 'Wi-Fi security (WPA 4-way handshake) failed'; 12013 = '802.1X authentication failed' }
    $cands = New-Object Collections.ArrayList; $evidence = New-Object Collections.ArrayList; $d4 = 0; $d6 = 0
    foreach ($e in $events) {
        $mine = (-not $ifName) -or ($e.msg -match [regex]::Escape($ifName)) -or ($e.log -like '*WLAN*' -and $medium -eq 'WIFI') -or ($e.msg -notmatch '(?i)interface|adapter')
        if (-not $mine) { continue }
        $lvl = 4; if ($e.level) { $lvl = [int]$e.level }
        $p = 99; $c = ''
        if ($e.log -like '*WLAN-AutoConfig*') {
            if ($medium -ne 'WIFI') { continue }
            if ($WLAN_FAIL.ContainsKey([int]$e.id)) { $p = 1; $c = "$($WLAN_FAIL[[int]$e.id]) – $(ReasonOf $e.msg)" }
        } elseif ($e.log -like '*Dhcpv6*') {
            if ($lvl -le 3) { $p = 3; $c = "DHCPv6 client $(Ternary ($lvl -le 2) 'error' 'warning'): $(OneLine $e.msg 200)" }
            elseif ($stage -eq 'IPV6' -and $e.msg -match 'timed out|timeout') { $d6++; [void]$evidence.Add($e.line) }
        } elseif ($e.log -like '*Dhcp-Client*') {
            if ($lvl -le 3) { $p = 3; $c = "DHCPv4 client $(Ternary ($lvl -le 2) 'error' 'warning'): $(OneLine $e.msg 200)" }
            elseif ($stage -eq 'IPV4' -and $e.msg -match 'timed out|timeout') { $d4++; [void]$evidence.Add($e.line) }
        } elseif ($e.log -like '*NCSI*') {
            if ($stage -like 'INET*' -and $e.msg -match '\b(None|LocalNetwork|Local|NoTraffic|Subnet)\b') { $p = 5; $c = "Windows NCSI: $(OneLine $e.msg 200)" }
        }
        if ($p -lt 99) { [void]$evidence.Add($e.line); [void]$cands.Add([pscustomobject]@{ p = $p; c = $c }) }
    }
    if ($d4 -gt 0) { [void]$cands.Add([pscustomobject]@{ p = 4; c = "DHCPv4: $d4 request retries timed out – the ONT DHCP server did not answer (DHCP service not up yet after boot / LAN bridge not forwarding)" }) }
    if ($d6 -gt 0) { [void]$cands.Add([pscustomobject]@{ p = 4; c = "DHCPv6: $d6 request retries timed out – no Advertise/Reply from the ONT" }) }
    $best = $cands | Sort-Object p | Select-Object -First 1
    $cause = if ($best) { $best.c } else {
        switch ($stage) {
            'LINK' { Ternary ($medium -eq 'WIFI') 'No WLAN error logged – the ONT SSID did not come back / Windows did not rescan in time (see -WifiKick)' 'Ethernet link did not come up – ONT LAN port / cable / PHY' }
            'IPV6' { 'No DHCPv6 error logged – SLAAC needs a Router Advertisement from the ONT, which Windows does not log (ONT IPv6 LAN / RA not enabled or WAN IPv6 not up yet)' }
            { $_ -like 'INET*' -or $_ -like 'PING*' } { 'Link and LAN addresses were fine – the loss is beyond the ONT LAN: WAN / PPPoE / IPv6 prefix delegation not up, NAT / firewall, or upstream' }
            default { 'No Windows DHCP / WLAN error event in this window' }
        }
    }
    [pscustomobject]@{ cause = $cause; lines = @($evidence | Select-Object -Last 10) }
}

# ===================================================================================== one boot iteration
function New-MediumResult([string]$m) {
    [pscustomobject][ordered]@{
        medium = $m; adapter = $script:Med[$m].name; mac = $script:Med[$m].mac
        sawDown = $false; downAt = 0; upAt = 0; flaps = 0; speedMbps = 0; ssid = ''; bssid = ''; band = ''; channel = 0; rssi = 0; rxMbps = 0
        v4 = ''; v4At = 0; v4CachedAt = 0; ncsiNo4 = $false; ncsiNo6 = $false; apipaAt = 0; gw4 = ''; dns4 = ''; dhcp = ''; leaseSec = 0; leaseObtained = 0; leaseFresh = $null; v4Origin = ''
        v6 = ''; v6At = 0; v6Origin = ''; gw6 = ''; dns6 = ''
        gwReplyAt = 0; inet4At = 0; inet6At = 0; ncsi4At = 0; ncsi6At = 0; ncsiText = ''
        ping4 = $null; ping6 = $null; ontSees = ''
        kpi = [ordered]@{}; passed = $false; failStage = 'NONE'; reason = ''; warnings = @(); logCause = ''; logLines = @()
    }
}
function Reset-Medium($r) {
    $r.ncsiNo4 = $false; $r.ncsiNo6 = $false
    foreach ($f in @('upAt', 'v4At', 'v4CachedAt', 'apipaAt', 'v6At', 'gwReplyAt', 'inet4At', 'inet6At', 'ncsi4At', 'ncsi6At', 'speedMbps')) { $r.$f = 0 }
    $r.v4 = ''; $r.v6 = ''; $r.ssid = ''; $r.bssid = ''; $r.band = ''; $r.channel = 0; $r.rssi = 0; $r.rxMbps = 0
}
function Rel($at, $ref) { if ($at -gt 0 -and $ref -gt 0) { [long]($at - $ref) } else { $null } }
function TL($it, [string]$ev) { $it.timeline += [pscustomobject]@{ t = (NowMs); event = $ev } }

function New-Iteration([int]$i) {
    $md = [ordered]@{}; foreach ($m in $MEDIA) { if ($script:Med.ContainsKey($m)) { $md[$m] = New-MediumResult $m } }
    [pscustomobject][ordered]@{
        index = $i; watchFrom = (NowMs); lossAt = 0; cuts = @(); lastCutAt = 0; t0 = 0; t0Source = ''
        ontReadyAt = 0; bootDoneAt = 0; endedAt = 0; media = $md; timeline = @(); ont = $null; ontErrors = @(); ontRawFiles = @()
        ontBootAt = 0; ontUptimeSec = $null; passed = $false; summary = ''; aborted = ''
    }
}

<# T0 = the laptop detects the ONT is ON again: the first link-up (any medium) after the last power cut. #>
function Set-T0($it) {
    $it.t0 = 0; $it.t0Source = ''
    foreach ($mm in @($it.media.Keys)) {
        $u = $it.media[$mm].upAt
        if ($u -gt 0 -and ($it.t0 -eq 0 -or $u -lt $it.t0)) { $it.t0 = $u; $it.t0Source = "$($MNAME[$mm]) $(Ternary ($mm -eq 'WIFI') 'associated' 'link up') (ONT detected ON)" }
    }
    if (-not $it.t0) { $it.t0Source = 'ONT not detected ON' }
}

function Primary { if ($script:Med.ContainsKey('ETH')) { 'ETH' } else { 'WIFI' } }

<# Phase 1 – wait until the ONT goes down (power cut by the external power script). #>
function Wait-OntDown($it, [long]$alreadyDownAt) {
    $p = Primary
    if ($alreadyDownAt) { $it.lossAt = $alreadyDownAt; $it.cuts += $alreadyDownAt; $it.lastCutAt = $alreadyDownAt; TL $it "ONT lost again (next cycle) on $($MNAME[$p])"; return $true }
    $limit = Ternary ($WaitDownTimeoutSec -gt 0) ((NowMs) + $WaitDownTimeoutSec * 1000L) ([long]::MaxValue)
    $wifiDownAt = 0; $lastNote = NowMs
    while ((NowMs) -lt $limit) {
        $now = NowMs
        if ($script:Med.ContainsKey('WIFI') -and $p -ne 'WIFI') { if (-not (MediaState 'WIFI').up) { if (-not $wifiDownAt) { $wifiDownAt = $now } } else { $wifiDownAt = 0 } }
        if (-not (MediaState $p).up) {
            $it.lossAt = $(if ($wifiDownAt -and $now - $wifiDownAt -lt 15000) { [math]::Min($wifiDownAt, $now) } else { $now })
            $it.cuts += $now; $it.lastCutAt = $now
            TL $it "ONT power loss – $($MNAME[$p]) link down"
            return $true
        }
        if ($now - $lastNote -ge 60000) { Write-Host '.' -NoNewline -ForegroundColor DarkGray; $lastNote = $now }
        Pause-Ms 200
    }
    $false
}

<# Phase 2 – boot-up: link, IPv4, IPv6, ONT reachable, Internet v4/v6, NCSI – per medium, until all done or timeout.
   Returns the time of a new power loss when the ONT went down again after it had already handed out addresses. #>
function Watch-Boot($it) {
    $p = Primary
    $probes = @{}; $lastNcsi = 0; $lastKick = 0; $doneSince = 0
    $wifiProfile = $script:WifiProfile
    while ($true) {
        $now = NowMs
        # ---- ONT power-ON reference
        Set-T0 $it
        foreach ($m in @($it.media.Keys)) {
            $r = $it.media[$m]; $st = MediaState $m
            if (-not $st.up) {
                if (-not $r.sawDown) { $r.sawDown = $true; $r.downAt = $now }
                if ($r.upAt) {
                    if ($it.ontReadyAt -and $m -eq $p) { TL $it "$($MNAME[$m]) link down again after the ONT was up → next power cycle"; foreach ($kk in @($probes.Keys)) { $null = Receive-PingSeries $probes[$kk] }; $it.bootDoneAt = $now; return $now }
                    if ($it.ontReadyAt) { $r.flaps++ }
                    if ($m -eq $p) { $it.cuts += $now; $it.lastCutAt = $now; TL $it "power cut #$($it.cuts.Count) ($($MNAME[$m]) link down again)" }
                    else { TL $it "$($MNAME[$m]) link down" }
                    Reset-Medium $r
                }
                continue
            }
            if (-not $r.sawDown) { continue }          # still holding the pre-cut connection (Wi-Fi beacon-loss detection takes seconds)
            if (-not $r.upAt) {
                $r.upAt = $now; $r.speedMbps = $st.speedMbps
                if ($m -eq 'WIFI') { $w = Get-WlanInfo $r.adapter; $r.ssid = $w.ssid; $r.bssid = $w.bssid; $r.band = $w.band; $r.channel = $w.channel; $r.rssi = $w.rssi; $r.speedMbps = $w.linkMbps; $r.rxMbps = $w.rxMbps; TL $it "Wi-Fi connected $($w.ssid) $($w.band) ch$($w.channel)" }
                else { TL $it "Ethernet link up $($st.speedMbps) Mbps" }
            }
            if ($st.v4) {
                if (IsApipa $st.v4) { if (-not $r.apipaAt) { $r.apipaAt = $now; TL $it "$($MNAME[$m]) APIPA $($st.v4) (no DHCP answer yet)" } }
                elseif (-not $r.v4At) { $r.v4At = $now; $r.v4 = $st.v4; TL $it "$($MNAME[$m]) IPv4 $($st.v4)" }
            }
            if ($r.v4At) { $r.gw4 = $st.gw4; $r.dhcp = $st.dhcp; $r.dns4 = (@($st.dns | Where-Object { $_ -notmatch ':' }) -join ' '); $r.dns6 = (@($st.dns | Where-Object { $_ -match ':' }) -join ' ') }
            $g6 = @(GlobalV6 $st.v6)
            if ($g6.Count -and -not $r.v6At) { $r.v6At = $now; $r.v6 = ($g6 -join ' '); TL $it "$($MNAME[$m]) IPv6 $($g6[0])" }
            if ($r.v6At) { $r.v6 = ($g6 -join ' '); if ($st.gw6) { $r.gw6 = $st.gw6 }; $r.dns6 = (@($st.dns | Where-Object { $_ -match ':' }) -join ' ') }
            # ---- probes (single ping.exe each, from this medium's own address)
            $src4 = $r.v4; $src6 = Ternary $g6.Count $g6[0] ''
            if ($r.v4At -and -not $r.gwReplyAt -and -not $probes["$m|gw"]) { $probes["$m|gw"] = Start-PingSeries $(Ternary $OntIp $OntIp $r.gw4) $false $src4 1 0 800 }
            if ($r.v4At -and -not $r.inet4At -and -not $probes["$m|i4"]) { $probes["$m|i4"] = Start-PingSeries $Ipv4Target $false $src4 1 0 900 }
            if ($src6 -and -not $r.inet6At -and -not $probes["$m|i6"]) { $probes["$m|i6"] = Start-PingSeries $Ipv6Target $true $src6 1 0 900 }
        }
        foreach ($k in @($probes.Keys)) {
            $j = $probes[$k]
            if (-not (Test-PingDone $j)) { continue }
            $probes.Remove($k)
            $m, $kind = $k -split '\|'
            $r = $it.media[$m]; if (-not $r.upAt) { continue }
            foreach ($rec in (Receive-PingSeries $j)) {
                if ($rec.t0 -lt $r.upAt) { continue }          # sent before the last flap
                $pp = Parse-PingText $rec.text
                if ($null -eq $pp.rtt) { continue }
                $at = [long]($rec.t0 + $pp.rtt)
                switch ($kind) {
                    'gw' { if (-not $r.gwReplyAt) { $r.gwReplyAt = $at; TL $it "$($MNAME[$m]) ONT LAN $(Ternary $OntIp $OntIp $r.gw4) replies"; if (-not $it.ontReadyAt) { $it.ontReadyAt = $r.v4At; TL $it 'ONT ready – LAN IP handed out and the ONT answers' } } }
                    'i4' { if (-not $r.inet4At) { $r.inet4At = $at; TL $it "$($MNAME[$m]) Internet IPv4 up ($Ipv4Target replies)" } }
                    'i6' { if (-not $r.inet6At) { $r.inet6At = $at; TL $it "$($MNAME[$m]) Internet IPv6 up ($Ipv6Target replies)" } }
                }
            }
        }
        # ---- Windows NCSI (once a second)
        if ($now - $lastNcsi -ge 1000) {
            $lastNcsi = $now
            foreach ($m in @($it.media.Keys)) {
                $r = $it.media[$m]; if (-not $r.v4At -and -not $r.v6At) { continue }
                $n = NcsiState $script:Med[$m].ifIndex; $r.ncsiText = $n.text
                # Right after link-up Windows still returns the cached pre-outage NCSI state for ~0.5 s ("Internet") until
                # NCSI resets it. Accept "Internet" only after NCSI has shown "not Internet" in this boot, or once our own
                # ping to the Internet target has answered.
                if (-not $n.v4) { $r.ncsiNo4 = $true }; if (-not $n.v6) { $r.ncsiNo6 = $true }
                if ($n.v4 -and -not $r.ncsi4At -and ($r.ncsiNo4 -or $r.inet4At)) { $r.ncsi4At = $now; TL $it "$($MNAME[$m]) NCSI IPv4 Internet" }
                if ($n.v6 -and -not $r.ncsi6At -and ($r.ncsiNo6 -or $r.inet6At)) { $r.ncsi6At = $now; TL $it "$($MNAME[$m]) NCSI IPv6 Internet" }
            }
        }
        # ---- optional Wi-Fi kick (only when asked)
        if ($WifiKick -and $it.media.Contains('WIFI') -and $wifiProfile) {
            $wr = $it.media['WIFI']; $er = $(if ($it.media.Contains('ETH')) { $it.media['ETH'] } else { $null })
            if (-not $wr.upAt -and $er -and $er.v4At -and $now - $er.v4At -gt 30000 -and $now - $lastKick -gt 15000) {
                $lastKick = $now; try { & netsh wlan connect name="$wifiProfile" interface="$($wr.adapter)" 2>&1 | Out-Null } catch { }; TL $it "Wi-Fi kick: netsh wlan connect $wifiProfile"
            }
        }
        # ---- done?
        $need = $true
        foreach ($m in @($it.media.Keys)) {
            $r = $it.media[$m]
            $v6ok = ($r.v6At -and $r.inet6At) -or ($Ipv6Optional -and $r.v4At -and $now - $r.v4At -gt 60000)
            if (-not ($r.v4At -and $r.inet4At -and $v6ok)) { $need = $false }
        }
        if ($need) {
            if (-not $doneSince) { $doneSince = $now }
            $ncsiOk = $true; foreach ($r in $it.media.Values) { if (-not $r.ncsi4At -or (-not $r.ncsi6At -and -not $Ipv6Optional)) { $ncsiOk = $false } }
            if ($ncsiOk -or $now - $doneSince -gt 20000) { break }
        }
        if ($now - $it.lastCutAt -gt $BootTimeoutSec * 1000L) { TL $it "boot timeout ($BootTimeoutSec s after the power cut)"; break }
        Pause-Ms 250
    }
    foreach ($k in @($probes.Keys)) { $null = Receive-PingSeries $probes[$k] }
    Set-T0 $it
    $it.bootDoneAt = NowMs
    0
}

<# Phase 3 – 10 x IPv4 + 10 x IPv6 per medium, all series in parallel (each from its own source address). #>
function Run-Pings($it) {
    $jobs = @()
    foreach ($r in $it.media.Values) {
        if ($r.v4At -and $r.upAt) { $jobs += [pscustomobject]@{ r = $r; fam = 4; j = (Start-PingSeries $Ipv4Target $false $r.v4 $PingCount $PingIntervalMs $PingTimeoutMs) } }
        $g = @($r.v6 -split ' ' | Where-Object { $_ })
        if ($r.v6At -and $g.Count) { $jobs += [pscustomobject]@{ r = $r; fam = 6; j = (Start-PingSeries $Ipv6Target $true $g[0] $PingCount $PingIntervalMs $PingTimeoutMs) } }
    }
    if ($jobs.Count) { TL $it "ping: $($jobs.Count) series × $PingCount, gap $PingIntervalMs ms" }
    $limit = (NowMs) + [long]$PingCount * ($PingIntervalMs + $PingTimeoutMs + 1500) + 15000
    while (@($jobs | Where-Object { -not (Test-PingDone $_.j) }).Count -and (NowMs) -lt $limit) { Pause-Ms 200 }
    foreach ($x in $jobs) {
        $s = PingStats $(Ternary ($x.fam -eq 4) $Ipv4Target $Ipv6Target) $x.j.src (Receive-PingSeries $x.j)
        $s.reason = PingReason $s "IPv$($x.fam)" $MNAME[$x.r.medium]
        if ($x.fam -eq 4) { $x.r.ping4 = $s } else { $x.r.ping6 = $s }
    }
}

<# Verdict per medium. Every KPI is judged on its own (pass / fail / not reached). #>
function Evaluate($it) {
    $t0 = $it.t0
    foreach ($r in $it.media.Values) {
        $M = $MNAME[$r.medium]; $k = [ordered]@{}
        $lim = if ($it.aborted -and $t0) { "before the ONT went down again ($(N (Sec ($it.bootDoneAt - $t0))) s after ONT ON – next power cycle)" }
               elseif ($it.aborted) { 'before the ONT went down again (next power cycle)' }
               elseif ($t0) { "within $BootTimeoutSec s of the power cut (ONT was detected ON at +$(N (Sec ($t0 - $it.lastCutAt))) s)" }
               else { "within $BootTimeoutSec s of the power cut – the ONT was never detected ON" }
        $k.LINK = Ternary $r.upAt 'PASS' 'FAIL'
        $k.IPV4 = Ternary (-not $r.upAt) 'NR' (Ternary $r.v4At 'PASS' 'FAIL')
        $k.IPV6 = Ternary (-not $r.upAt) 'NR' (Ternary $r.v6At 'PASS' (Ternary $Ipv6Optional 'WARN' 'FAIL'))
        $k.INET4 = Ternary (-not $r.v4At) 'NR' (Ternary $r.inet4At 'PASS' 'FAIL')
        $k.INET6 = Ternary (-not $r.v6At) (Ternary ($k.IPV6 -eq 'WARN') 'NR' 'NR') (Ternary $r.inet6At 'PASS' (Ternary $Ipv6Optional 'WARN' 'FAIL'))
        $k.PING4 = Ternary ($null -eq $r.ping4) 'NR' (Ternary ($r.ping4.received -gt 0) 'PASS' 'FAIL')
        $k.PING6 = Ternary ($null -eq $r.ping6) 'NR' (Ternary ($r.ping6.received -gt 0) 'PASS' (Ternary $Ipv6Optional 'WARN' 'FAIL'))
        $r.kpi = $k
        $w = @()
        $fail = $null
        foreach ($s in @('LINK', 'IPV4', 'IPV6', 'INET4', 'INET6', 'PING4', 'PING6')) { if ($k[$s] -eq 'FAIL' -and -not $fail) { $fail = $s } }
        $r.failStage = Ternary $fail $fail 'NONE'; $r.passed = (-not $fail)
        $why = switch ($fail) {
            'LINK' { if (-not $r.sawDown) { "$M never dropped during the ONT power cycle – connected through another AP / switch?" } else { Ternary ($r.medium -eq 'WIFI') "Wi-Fi did not reconnect to the ONT $lim (SSID not back / Windows auto-connect)" "Ethernet link did not come up $lim" } }
            'IPV4' { Ternary $r.apipaAt "Only APIPA – the ONT DHCP server did not answer $lim" "No IPv4 address from the ONT $lim" }
            'IPV6' { 'No global IPv6 – no Router Advertisement with a prefix (SLAAC) / DHCPv6 not answered' }
            'INET4' { "LAN IPv4 ok but $Ipv4Target never replied – ONT WAN / NAT / upstream not up" }
            'INET6' { "Global IPv6 ok but $Ipv6Target never replied – ONT IPv6 WAN / prefix delegation / upstream" }
            'PING4' { $r.ping4.reason }
            'PING6' { $r.ping6.reason }
            default { '' }
        }
        $r.reason = $why
        if ($k.IPV6 -eq 'WARN') { $w += 'no global IPv6 (optional)' }
        if ($r.ping4 -and $r.ping4.received -gt 0 -and $r.ping4.received -lt $r.ping4.sent) { $w += $r.ping4.reason }
        if ($r.ping6 -and $r.ping6.received -gt 0 -and $r.ping6.received -lt $r.ping6.sent) { $w += $r.ping6.reason }
        if ($r.v4CachedAt) { $w += "IPv4 $($r.v4) was re-applied from the Windows cached lease at link-up; IPv4 time = DHCPACK from the ONT (1 s resolution)" }
        if ($r.apipaAt -and $r.v4At) { $w += "APIPA first, DHCP address after $(N (Sec ($r.v4At - $r.apipaAt))) s" }
        if ($null -ne $r.leaseFresh -and -not $r.leaseFresh) { $w += 'Windows kept the previous DHCP lease (no new DHCPACK after the boot)' }
        if ($OntIp -and $r.gw4 -and $r.gw4 -ne $OntIp) { $w += "IPv4 gateway $($r.gw4) is not the ONT $OntIp" }
        if ($r.v4At -and $OntIp -and -not (SameSubnet24 $r.v4 $OntIp)) { $w += "IPv4 $($r.v4) not in the ONT LAN subnet" }
        if ($r.inet4At -and -not $r.ncsi4At) { $w += 'Windows NCSI never showed IPv4 Internet although pings worked' }
        if ($r.v4At -and $r.flaps -gt 0) { $w += "link dropped $($r.flaps)x during boot" }
        $r.warnings = $w
    }
    $it.passed = (@($it.media.Values | Where-Object { -not $_.passed }).Count -eq 0)
}

# ===================================================================================== CSV
function Cell($v) { $t = N $v; if ($t.IndexOfAny([char[]]@(',', '"', "`n", "`r")) -ge 0) { '"' + $t.Replace('"', '""') + '"' } else { $t } }
function PF($p, [string]$f) { if ($null -eq $p) { return '' }; $v = $p.$f; if ($null -eq $v) { return '' }; $v }
function CsvLine($cells) { (@($cells) | ForEach-Object { Cell $_ }) -join ',' }
function TimelineText($it) { $ref = Ternary $it.t0 $it.t0 $it.lossAt; (@($it.timeline) | ForEach-Object { '{0}s {1}' -f ((($_.t - $ref) / 1000.0).ToString('+0.0;-0.0', $INV)), $_.event }) -join ' | ' }

$ITER_HEADERS = @('Run ID', 'Device', 'Iteration', 'Medium', 'Adapter', 'Client MAC', 'Result', 'Fail stage', 'Reason', 'Warnings',
    'Power loss at', 'Power cuts seen', 'ONT ON (T0)', 'T0 source', 'ONT kernel start (s after T0)', 'ONT ready – first LAN IP (s)',
    'Link up (s)', 'Link speed (Mbps)', 'SSID', 'BSSID', 'Band', 'Channel', 'RSSI (dBm)',
    'IPv4 obtained', 'IPv4', 'IPv4 (s from ONT ON)', 'IPv4 (s after link up)', 'IPv4 gateway', 'IPv4 DNS', 'DHCP server', 'Lease (s)', 'DHCP lease obtained (Windows)', 'New lease after boot',
    'IPv6 obtained', 'IPv6 (global)', 'IPv6 origin', 'IPv6 (s from ONT ON)', 'IPv6 (s after link up)', 'IPv6 gateway', 'IPv6 DNS',
    'ONT LAN reachable (s)', 'Internet IPv4 (s)', 'Internet IPv6 (s)', 'NCSI IPv4 Internet (s)', 'NCSI IPv6 Internet (s)', 'NCSI state',
    'Ping4 target', 'Ping4 sent', 'Ping4 recv', 'Ping4 loss %', 'Ping4 min', 'Ping4 avg', 'Ping4 max', 'Ping4 RTTs', 'Ping4 reason',
    'Ping6 target', 'Ping6 sent', 'Ping6 recv', 'Ping6 loss %', 'Ping6 min', 'Ping6 avg', 'Ping6 max', 'Ping6 RTTs', 'Ping6 reason',
    'KPI link', 'KPI IPv4', 'KPI IPv6', 'KPI Internet v4', 'KPI Internet v6', 'KPI Ping v4', 'KPI Ping v6',
    'ONT sees this client', 'Lower-layer cause', 'Lower-layer log lines', 'Timeline')

function IterRow($run, $it, $r) {
    $t0 = $it.t0
    $p4 = $r.ping4; $p6 = $r.ping6
    @($run.runId, $run.deviceName, $it.index, $MNAME[$r.medium], $r.adapter, $r.mac, $(Ternary $r.passed 'PASS' 'FAIL'), $STAGE[$r.failStage], $r.reason, ($r.warnings -join '; '),
        (Fmt $it.lossAt), $it.cuts.Count, (FmtT $t0), $it.t0Source, (Sec (Rel $it.ontBootAt $t0)), (Sec (Rel $it.ontReadyAt $t0)),
        (Sec (Rel $r.upAt $t0)), $(Ternary $r.speedMbps $r.speedMbps ''), $r.ssid, $r.bssid, $r.band, $(Ternary $r.channel $r.channel ''), $(Ternary $r.rssi $r.rssi ''),
        (YN ([bool]$r.v4At)), $r.v4, (Sec (Rel $r.v4At $t0)), (Sec (Rel $r.v4At $r.upAt)), $r.gw4, $r.dns4, $r.dhcp, $(Ternary $r.leaseSec $r.leaseSec ''), (FmtT $r.leaseObtained), (YN $r.leaseFresh),
        (YN ([bool]$r.v6At)), $r.v6, $r.v6Origin, (Sec (Rel $r.v6At $t0)), (Sec (Rel $r.v6At $r.upAt)), $r.gw6, $r.dns6,
        (Sec (Rel $r.gwReplyAt $t0)), (Sec (Rel $r.inet4At $t0)), (Sec (Rel $r.inet6At $t0)), (Sec (Rel $r.ncsi4At $t0)), (Sec (Rel $r.ncsi6At $t0)), $r.ncsiText,
        (PF $p4 'target'), (PF $p4 'sent'), (PF $p4 'received'), (PF $p4 'lossPct'), (PF $p4 'minMs'), (PF $p4 'avgMs'), (PF $p4 'maxMs'), (PF $p4 'rtts'), (PF $p4 'reason'),
        (PF $p6 'target'), (PF $p6 'sent'), (PF $p6 'received'), (PF $p6 'lossPct'), (PF $p6 'minMs'), (PF $p6 'avgMs'), (PF $p6 'maxMs'), (PF $p6 'rtts'), (PF $p6 'reason'),
        $r.kpi.LINK, $r.kpi.IPV4, $r.kpi.IPV6, $r.kpi.INET4, $r.kpi.INET6, $r.kpi.PING4, $r.kpi.PING6,
        $r.ontSees, $r.logCause, (@($r.logLines) -join ' || '), (TimelineText $it))
}

function RunCsv($run) {
    $sb = New-Object Text.StringBuilder
    foreach ($kv in @(@('Test', 'Test Case 4 – ONT boot-up cycle (LAN IP allocation, Internet, ping)'), @('Run ID', $run.runId), @('Device', $run.deviceName), @('Model', $run.deviceModel), @('OS', $run.os),
            @('Ethernet adapter', $run.ethDesc), @('Wi-Fi adapter', $run.wifiDesc), @('ONT IP', $run.ontIp), @('ONT model', $run.ont.model), @('ONT firmware', $run.ont.firmware), @('ONT serial', $run.ont.serial),
            @('ONT access', $run.ontAccess), @('Tester', $run.tester), @('Started', (Fmt $run.startedAt)), @('Ended', (Fmt $run.endedAt)), @('Stopped', $run.stoppedReason), @('Config', $run.configText))) {
        [void]$sb.Append((CsvLine $kv)).Append("`r`n")
    }
    [void]$sb.Append("`r`n").Append((CsvLine $ITER_HEADERS)).Append("`r`n")
    foreach ($it in $run.iterations) { foreach ($r in $it.media.Values) { [void]$sb.Append((CsvLine ([object[]](IterRow $run $it $r)))).Append("`r`n") } }
    $sb.ToString()
}

# ===================================================================================== KPI aggregation
$KPIS = [ordered]@{ LINK = 'Link / Wi-Fi reconnect'; IPV4 = 'IPv4 address from ONT'; IPV6 = 'Global IPv6 address'; INET4 = 'Internet IPv4 up'; INET6 = 'Internet IPv6 up'; PING4 = "Ping IPv4 ($Ipv4Target)"; PING6 = "Ping IPv6 ($Ipv6Target)" }
function KpiCount($its, [string]$m, [string]$k) {
    $o = @{ pass = 0; fail = 0; nr = 0; warn = 0 }
    foreach ($it in $its) { if (-not $it.media.Contains($m)) { continue }; switch ($it.media[$m].kpi[$k]) { 'PASS' { $o.pass++ } 'FAIL' { $o.fail++ } 'WARN' { $o.warn++ } default { $o.nr++ } } }
    $o
}
function Pct($a, $b) { if ($a + $b -eq 0) { $null } else { R1 ($a * 100.0 / ($a + $b)) } }
function SecList($its, [string]$m, [string]$field, [string]$ref = 't0') {
    @($its | ForEach-Object { if ($_.media.Contains($m)) { $r = $_.media[$m]; $base = Ternary ($ref -eq 'link') $r.upAt $_.t0; Sec (Rel $r.$field $base) } else { $null } })
}
function Stat3($vals) {
    $a = @($vals | Where-Object { $null -ne $_ } | ForEach-Object { [double]$_ })
    if ($a.Count -eq 0) { return @('-', '-', '-', 0) }
    $m = $a | Measure-Object -Minimum -Average -Maximum
    @((N (R1 $m.Minimum)), (N (R1 $m.Average)), (N (R1 $m.Maximum)), $a.Count)
}

# ===================================================================================== charts (inline SVG – fixed series order, line style + marker as second cue)
$SERIES_STYLE = [ordered]@{
    'Ethernet IPv4' = @{ c = '#257de0'; dash = ''; mk = 'c' }; 'Ethernet IPv6' = @{ c = '#f47230'; dash = ''; mk = 's' }
    'Wi-Fi IPv4' = @{ c = '#00b894'; dash = '6 4'; mk = 'c' }; 'Wi-Fi IPv6' = @{ c = '#f2a600'; dash = '6 4'; mk = 's' }
}
function NiceStep([double]$v) { if ($v -le 0) { return 1 }; $e = [math]::Pow(10, [math]::Floor([math]::Log10($v))); foreach ($f in @(1, 2, 2.5, 5, 10)) { if ($f * $e -ge $v) { return $f * $e } }; 10 * $e }
function Marker([string]$k, [double]$x, [double]$y, [string]$c) {
    if ($k -eq 's') { "<rect x='$([math]::Round($x-4,1))' y='$([math]::Round($y-4,1))' width='8' height='8' rx='1.5' fill='$c' stroke='#fff' stroke-width='1.5'/>" }
    else { "<circle cx='$([math]::Round($x,1))' cy='$([math]::Round($y,1))' r='4.2' fill='$c' stroke='#fff' stroke-width='1.5'/>" }
}
function LineChart([string]$title, [string]$unit, $series, $labels) {
    $W = 720; $H = 250; $L = 46; $R = 12; $T = 34; $B = 30
    $n = @($labels).Count; if ($n -eq 0) { return '' }
    $all = @(); foreach ($s in $series) { $all += @($s.values | Where-Object { $null -ne $_ }) }
    if ($all.Count -eq 0) { return "<div class='small'>$(HtmlEnc $title): no data.</div>" }
    $ystep = NiceStep ([double](MaxOf $all) / 5); $nt = [math]::Max(1, [int][math]::Ceiling([double](MaxOf $all) / $ystep)); $ymax = $ystep * $nt
    $pw = $W - $L - $R; $ph = $H - $T - $B
    $X = { param($i) $L + $(if ($n -eq 1) { $pw / 2 } else { $pw * $i / ($n - 1) }) }
    $Y = { param($v) $T + $ph - $ph * [double]$v / $ymax }
    $sb = New-Object Text.StringBuilder
    [void]$sb.Append("<figure class='chart'><figcaption>$(HtmlEnc $title)</figcaption><svg viewBox='0 0 $W $H' width='100%' role='img' aria-label='$(HtmlEnc $title)'>")
    # legend
    $lx = $L
    foreach ($s in $series) {
        $st = $SERIES_STYLE[$s.name]
        [void]$sb.Append("<line x1='$lx' y1='14' x2='$($lx+22)' y2='14' stroke='$($st.c)' stroke-width='2' stroke-dasharray='$($st.dash)'/>" + (Marker $st.mk ($lx + 11) 14 $st.c) + "<text x='$($lx+28)' y='18' class='lg'>$(HtmlEnc $s.name)</text>")
        $lx += 40 + 7 * $s.name.Length
    }
    for ($g = 0; $g -le $nt; $g++) {
        $v = $ystep * $g; $yy = [math]::Round((& $Y $v), 1)
        [void]$sb.Append("<line x1='$L' x2='$($W-$R)' y1='$yy' y2='$yy' class='grid'/><text x='$($L-6)' y='$($yy+3)' class='ax' text-anchor='end'>$(N (R1 $v))</text>")
    }
    [void]$sb.Append("<text x='10' y='$($T+$ph/2)' class='ax' transform='rotate(-90 10 $($T+$ph/2))' text-anchor='middle'>$(HtmlEnc $unit)</text>")
    $step = [math]::Max(1, [math]::Ceiling($n / 20))
    for ($i = 0; $i -lt $n; $i += $step) { [void]$sb.Append("<text x='$([math]::Round((& $X $i),1))' y='$($H-12)' class='ax' text-anchor='middle'>$($labels[$i])</text>") }
    [void]$sb.Append("<text x='$($L+$pw/2)' y='$($H-1)' class='ax' text-anchor='middle'>iteration (ONT boot)</text>")
    foreach ($s in $series) {
        $st = $SERIES_STYLE[$s.name]; $seg = @(); $vals = @($s.values)
        for ($i = 0; $i -le $n; $i++) {
            $v = if ($i -lt $n) { $vals[$i] } else { $null }
            if ($null -ne $v) { $seg += "$([math]::Round((& $X $i),1)),$([math]::Round((& $Y $v),1))" }
            elseif ($seg.Count) { if ($seg.Count -gt 1) { [void]$sb.Append("<polyline points='$($seg -join ' ')' fill='none' stroke='$($st.c)' stroke-width='2' stroke-dasharray='$($st.dash)' stroke-linejoin='round'/>") }; $seg = @() }
        }
        if ($n -le 60) { for ($i = 0; $i -lt $n; $i++) { if ($null -ne $vals[$i]) { [void]$sb.Append((Marker $st.mk (& $X $i) (& $Y $vals[$i]) $st.c) + "<title>$(HtmlEnc $s.name) · iteration $($labels[$i]) · $(N $vals[$i]) $unit</title>") } } }
        for ($i = 0; $i -lt $n; $i++) { if ($null -eq $vals[$i]) { [void]$sb.Append("<text x='$([math]::Round((& $X $i),1))' y='$($T+$ph-3)' class='miss' text-anchor='middle' fill='$($st.c)'>×</text>") } }
    }
    [void]$sb.Append("<line x1='$L' x2='$($W-$R)' y1='$($T+$ph)' y2='$($T+$ph)' class='base'/></svg></figure>")
    $sb.ToString()
}
function SeriesFor($its, [string]$f4, [string]$f6) {
    $s = @()
    foreach ($m in @('ETH', 'WIFI')) {
        if (-not (@($its | Where-Object { $_.media.Contains($m) }).Count)) { continue }
        $s += @{ name = "$($MNAME[$m]) IPv4"; values = @(SecList $its $m $f4) }
        $s += @{ name = "$($MNAME[$m]) IPv6"; values = @(SecList $its $m $f6) }
    }
    $s
}

# ===================================================================================== HTML / PDF report
function HtmlEnc([string]$s) { [Net.WebUtility]::HtmlEncode([string]$s) }
function ReportHtml($run) {
    $its = @($run.iterations); $ms = @($MEDIA | Where-Object { $m = $_; @($its | Where-Object { $_.media.Contains($m) }).Count })
    $allOk = @($its | Where-Object { $_.passed }).Count; $bad = $its.Count - $allOk
    $sb = New-Object Text.StringBuilder
    function A([string]$x) { [void]$sb.Append($x).Append("`n") }
    A '<!doctype html><html><head><meta charset="utf-8"><title>ONT Boot-up Cycle Test Report</title><style>'
    A '@page{size:A4;margin:13mm 11mm 15mm 11mm} body{font-family:Segoe UI,Helvetica,Arial,sans-serif;color:#111827;font-size:9.3pt;margin:0;background:#fff}'
    A 'h1{font-size:17pt;margin:0} h2{font-size:11.5pt;color:#1e3a8a;border-bottom:1.5px solid #1e3a8a;padding-bottom:2px;margin:15px 0 6px;break-after:avoid;page-break-after:avoid}'
    A '.hdr{background:#0f1f4b;color:#fff;padding:12px 14px;border-radius:6px} .hdr .sub{color:#c7d2fe;font-size:9pt;margin-top:3px}'
    A '.banner{margin:10px 0;padding:10px 14px;border-radius:6px;font-size:12pt;font-weight:600} .pass{background:#dcfce7;color:#14532d} .fail{background:#fee2e2;color:#7f1d1d}'
    A 'table{border-collapse:collapse;width:100%;margin:4px 0} th{background:#eef2ff;color:#1e3a8a;text-align:left;font-weight:600} th,td{border:1px solid #d1d5db;padding:3px 5px;vertical-align:top}'
    A 'td.n{text-align:right;font-variant-numeric:tabular-nums} .kv td:first-child{width:30%;color:#4b5563} .ok{color:#15803d;font-weight:600} .bad{color:#b91c1c;font-weight:600} .warn{color:#a16207;font-weight:600}'
    A '.small{font-size:7.8pt;color:#4b5563} tr{break-inside:avoid;page-break-inside:avoid} .mono{font-family:Consolas,monospace;font-size:7.2pt;color:#374151} .it td{font-size:7.6pt} ol{margin:4px 0 4px 18px;padding:0}'
    A '.chart{margin:6px 0 10px;break-inside:avoid;page-break-inside:avoid} figcaption{font-weight:600;font-size:9.5pt;margin-bottom:2px} .grid{stroke:#e5e7eb;stroke-width:1} .base{stroke:#9ca3af;stroke-width:1} .ax{font-size:9px;fill:#6b7280} .lg{font-size:10px;fill:#374151} .miss{font-size:11px;font-weight:700}'
    A '</style></head><body>'
    A "<div class='hdr'><h1>ONT Boot-up Cycle Test Report</h1><div class='sub'>Test Case 4 · Run $(HtmlEnc $run.runId) · $(HtmlEnc $run.deviceName) · ONT $(HtmlEnc $run.ont.model) $(HtmlEnc $run.ont.firmware) · $(HtmlEnc (Fmt $run.startedAt)) → $(HtmlEnc (Fmt $run.endedAt))</div></div>"
    A "<div class='banner $(Ternary ($bad -eq 0 -and $its.Count) 'pass' 'fail')'>$($its.Count) ONT boot-ups captured — $allOk with every medium PASS · $bad with a failure$(Ternary $run.stoppedReason " · $(HtmlEnc $run.stoppedReason)" '')</div>"

    A '<h2>KPI pass / fail per LAN medium</h2><table><tr><th>KPI</th>'
    foreach ($m in $ms) { A "<th>$($MNAME[$m]) pass</th><th>fail</th><th>n/r</th><th>pass %</th>" }
    A '</tr>'
    foreach ($k in $KPIS.Keys) {
        $row = "<tr><td>$(HtmlEnc $KPIS[$k])</td>"
        foreach ($m in $ms) { $c = KpiCount $its $m $k; $p = Pct $c.pass $c.fail; $row += "<td class='n ok'>$($c.pass)</td><td class='n $(Ternary ($c.fail) 'bad' '')'>$($c.fail)$(Ternary $c.warn " <span class='warn'>+$($c.warn)w</span>" '')</td><td class='n'>$($c.nr)</td><td class='n'>$(Ternary ($null -ne $p) "$(N $p)%" '-')</td>" }
        A "$row</tr>"
    }
    $ovr = "<tr><td><b>Medium overall</b></td>"
    foreach ($m in $ms) { $pp = @($its | Where-Object { $_.media.Contains($m) -and $_.media[$m].passed }).Count; $ff = @($its | Where-Object { $_.media.Contains($m) -and -not $_.media[$m].passed }).Count; $ovr += "<td class='n ok'>$pp</td><td class='n $(Ternary $ff 'bad' '')'>$ff</td><td class='n'>0</td><td class='n'>$(N (Pct $pp $ff))%</td>" }
    A "$ovr</tr></table><div class='small'>n/r = not reached (the address it needs was never obtained, so it was not attempted). w = warning (IPv6 optional).</div>"

    A '<h2>Timing after ONT power-ON (seconds)</h2><table><tr><th>KPI</th>'
    foreach ($m in $ms) { A "<th>$($MNAME[$m]) min</th><th>avg</th><th>max</th><th>n</th>" }
    A '</tr>'
    $off = @($its | ForEach-Object { Sec (Rel $_.t0 $_.lossAt) })
    $line = "<tr><td>Power loss → ONT detected ON (OFF time + boot to link)</td>"
    foreach ($m in $ms) { $s = Stat3 $off; $line += "<td class='n'>$($s[0])</td><td class='n'>$($s[1])</td><td class='n'>$($s[2])</td><td class='n'>$($s[3])</td>" }
    A "$line</tr>"
    $rows = @(@('Link up / Wi-Fi associated', 'upAt', 't0'), @('IPv4 address', 'v4At', 't0'), @('IPv4 after link up', 'v4At', 'link'), @('Global IPv6 address', 'v6At', 't0'), @('IPv6 after link up', 'v6At', 'link'),
        @('ONT LAN IP replies to ping', 'gwReplyAt', 't0'), @("Internet IPv4 ($Ipv4Target first reply)", 'inet4At', 't0'), @("Internet IPv6 ($Ipv6Target first reply)", 'inet6At', 't0'),
        @('Windows NCSI: IPv4 Internet', 'ncsi4At', 't0'), @('Windows NCSI: IPv6 Internet', 'ncsi6At', 't0'))
    foreach ($rw in $rows) {
        $line = "<tr><td>$(HtmlEnc $rw[0])</td>"
        foreach ($m in $ms) { $s = Stat3 (SecList $its $m $rw[1] $rw[2]); $line += "<td class='n'>$($s[0])</td><td class='n'>$($s[1])</td><td class='n'>$($s[2])</td><td class='n'>$($s[3])</td>" }
        A "$line</tr>"
    }
    foreach ($pf in @(@('Ping IPv4 avg RTT (ms)', 'ping4'), @('Ping IPv6 avg RTT (ms)', 'ping6'))) {
        $line = "<tr><td>$($pf[0])</td>"
        foreach ($m in $ms) { $s = Stat3 @($its | ForEach-Object { if ($_.media.Contains($m) -and $_.media[$m].($pf[1])) { $_.media[$m].($pf[1]).avgMs } }); $line += "<td class='n'>$($s[0])</td><td class='n'>$($s[1])</td><td class='n'>$($s[2])</td><td class='n'>$($s[3])</td>" }
        A "$line</tr>"
    }
    $line = '<tr><td>Ping loss IPv4 / IPv6 (all pings)</td>'
    foreach ($m in $ms) {
        $l = @(foreach ($f in @('ping4', 'ping6')) { $se = 0; $rc = 0; foreach ($it in $its) { if ($it.media.Contains($m) -and $it.media[$m].$f) { $se += $it.media[$m].$f.sent; $rc += $it.media[$m].$f.received } }; Ternary $se "$(N (R1 (($se - $rc) * 100.0 / $se)))% of $se" '-' })
        $line += "<td colspan='4' class='n'>$($l -join ' · ')</td>"
    }
    A "$line</tr></table>"
    $kern = @($its | Where-Object { $_.ontBootAt } | ForEach-Object { Sec (Rel $_.ontBootAt $_.t0) })
    A "<div class='small'>T0 = ONT ON: $(HtmlEnc $run.t0Method).$(if ($kern.Count) { " ONT kernel start (from ONT uptime over CLI) was $((Stat3 $kern)[1]) s after T0 on average." })</div>"

    $lab = @($its | ForEach-Object { $_.index })
    A '<h2>Charts</h2>'
    A (LineChart 'LAN address allocation time after ONT power-ON' 's' (SeriesFor $its 'v4At' 'v6At') $lab)
    A (LineChart 'Internet up after ONT power-ON (first reply from the ping targets)' 's' (SeriesFor $its 'inet4At' 'inet6At') $lab)
    $rtt = @(); foreach ($m in $ms) { foreach ($f in @(4, 6)) { $rtt += @{ name = "$($MNAME[$m]) IPv$f"; values = @($its | ForEach-Object { if ($_.media.Contains($m) -and $_.media[$m]."ping$f") { $_.media[$m]."ping$f".avgMs } else { $null } }) } } }
    A (LineChart "Ping average RTT ($PingCount pings, $PingIntervalMs ms gap)" 'ms' $rtt $lab)
    A "<div class='small'>× on the axis = no value in that iteration (failed or not reached). Solid = Ethernet, dashed = Wi-Fi; circle = IPv4, square = IPv6.</div>"

    $fails = @(foreach ($it in $its) { foreach ($r in $it.media.Values) { if (-not $r.passed) { [pscustomobject]@{ it = $it; r = $r } } } })
    A '<h2>Failure causes</h2>'
    if ($fails.Count -eq 0) { A '<div class="small">No failures.</div>' } else {
        A '<table><tr><th>Medium</th><th>Stage</th><th>Reason</th><th>Count</th><th>Iterations</th><th>Lower-layer cause</th></tr>'
        foreach ($g in ($fails | Group-Object { "$($_.r.medium)|$($_.r.failStage)|$($_.r.reason)" } | Sort-Object Count -Descending)) {
            $f = $g.Group[0].r; $causes = (@($g.Group | ForEach-Object { $_.r.logCause } | Where-Object { $_ } | Select-Object -Unique | ForEach-Object { HtmlEnc $_ }) -join '<br>')
            A "<tr><td>$($MNAME[$f.medium])</td><td>$(HtmlEnc $STAGE[$f.failStage])</td><td>$(HtmlEnc $f.reason)</td><td class='n'>$($g.Count)</td><td>$((@($g.Group | ForEach-Object { $_.it.index }) | Select-Object -First 30) -join ', ')</td><td>$(Ternary $causes $causes '—')</td></tr>"
        }
        A '</table>'
    }

    A '<h2>Iterations</h2><table class="it"><tr><th>#</th><th>Medium</th><th>Result</th><th>Cuts</th><th>Link</th><th>IPv4</th><th>IPv6</th><th>LAN gw</th><th>Inet v4</th><th>Inet v6</th><th>NCSI v4/v6</th><th>Ping4 recv/avg</th><th>Ping6 recv/avg</th><th>Address · notes</th></tr>'
    foreach ($it in $its) {
        foreach ($r in $it.media.Values) {
            $t0 = $it.t0
            $p4 = Ternary $r.ping4 "$($r.ping4.received)/$($r.ping4.sent) · $(N $r.ping4.avgMs)" '-'
            $p6 = Ternary $r.ping6 "$($r.ping6.received)/$($r.ping6.sent) · $(N $r.ping6.avgMs)" '-'
            $note = HtmlEnc ((@($r.v4, $(if ($r.v6) { ($r.v6 -split ' ')[0] }), $(if ($r.medium -eq 'WIFI' -and $r.band) { "$($r.band) ch$($r.channel) $($r.rssi) dBm $($r.speedMbps) Mbps" } elseif ($r.speedMbps) { "$($r.speedMbps) Mbps" })) | Where-Object { $_ }) -join ' · ')
            if ($r.ontSees) { $note += "<br><span class='small'>ONT: $(HtmlEnc $r.ontSees)</span>" }
            if ($r.reason) { $note += "<br><span class='bad'>$(HtmlEnc $r.reason)</span>" }
            if ($r.logCause) { $note += "<br><span class='small'>$(HtmlEnc $r.logCause)</span>" }
            if (@($r.warnings).Count) { $note += "<div class='small'>⚠ $(HtmlEnc (@($r.warnings) -join '; '))</div>" }
            A "<tr><td class='n'>$($it.index)</td><td>$($MNAME[$r.medium])</td><td class='$(Ternary $r.passed 'ok' 'bad')'>$(Ternary $r.passed 'PASS' ('FAIL · ' + $STAGE[$r.failStage]))</td><td class='n'>$($it.cuts.Count)</td><td class='n'>$(N (Sec (Rel $r.upAt $t0)))</td><td class='n'>$(N (Sec (Rel $r.v4At $t0)))</td><td class='n'>$(N (Sec (Rel $r.v6At $t0)))</td><td class='n'>$(N (Sec (Rel $r.gwReplyAt $t0)))</td><td class='n'>$(N (Sec (Rel $r.inet4At $t0)))</td><td class='n'>$(N (Sec (Rel $r.inet6At $t0)))</td><td class='n'>$(N (Sec (Rel $r.ncsi4At $t0))) / $(N (Sec (Rel $r.ncsi6At $t0)))</td><td class='n'>$p4</td><td class='n'>$p6</td><td>$note</td></tr>"
        }
    }
    A '</table><div class="small">Times in seconds after ONT power-ON (T0). Cuts = power cuts seen by the laptop in that cycle.</div>'

    A '<h2>Setup and agenda</h2><table class="kv">'
    foreach ($kv in @(@('Laptop', "$($run.deviceName) · $($run.deviceModel) · $($run.os)"), @('Ethernet adapter', $run.ethDesc), @('Wi-Fi adapter', $run.wifiDesc), @('ONT', "$($run.ont.model) $($run.ont.firmware) $($run.ont.serial) · LAN IP $($run.ontIp)"),
            @('ONT power', 'External PDU / APC power script (flow chart: ON X s → cut → 2 s → ON … → final power-ON → boot-up). Not controlled by this script; no ONT SSH / GUI login.'),
            @('ONT ON (T0)', $run.t0Method), @('ONT access', $run.ontAccess), @('Configuration', $run.configText), @('Tester', $run.tester), @('Tool', "ONT_Bootup_Test.ps1 v$ScriptVersion"))) { A "<tr><td>$($kv[0])</td><td>$(HtmlEnc $kv[1])</td></tr>" }
    A '</table><ol>'
    A '<li>Wait for the ONT power loss (Ethernet link down; Wi-Fi loss). Further cuts in the same cycle are counted.</li>'
    A '<li>From ONT power-ON: per medium, time to link-up / Wi-Fi association, IPv4 (DHCP – APIPA does not count), global IPv6 (SLAAC / DHCPv6), ONT LAN reply, Internet IPv4 / IPv6 (first ping reply) and Windows NCSI Internet.</li>'
    A "<li>$PingCount pings to $(HtmlEnc $Ipv4Target) and $PingCount to $(HtmlEnc $Ipv6Target), $PingIntervalMs ms gap, from each medium's own address (all in parallel).</li>"
    A '<li>Failures: stage + reason + Windows lower-layer cause (DHCP / DHCPv6 / WLAN / NCSI event logs). Then wait for the next power cycle.</li></ol>'
    A "<div class='small'>Generated $(HtmlEnc (Get-Date).ToString('yyyy-MM-dd HH:mm')) by ONT_Bootup_Test.ps1 v$ScriptVersion (ONT WiFi Heatmap toolkit).</div></body></html>"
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
    $prof = Join-Path ([IO.Path]::GetTempPath()) ('ont-boot-pdf-' + [guid]::NewGuid().ToString('N'))
    $full = (Resolve-Path -LiteralPath $html).Path
    $uri = 'file:///' + (($full -replace '\\', '/').TrimStart('/') -replace ' ', '%20' -replace '#', '%23')
    $ba = @('--headless', '--disable-gpu', '--no-sandbox', '--no-first-run', "--user-data-dir=$prof", '--no-pdf-header-footer', '--print-to-pdf-no-header', "--print-to-pdf=$pdf", $uri)
    try { $p = Start-Process -FilePath $b -ArgumentList ($ba | ForEach-Object { if ($_ -match '\s') { '"' + $_ + '"' } else { $_ } }) -PassThru -WindowStyle Hidden -ErrorAction Stop } catch { $p = Start-Process -FilePath $b -ArgumentList $ba -PassThru }
    if (-not $p.WaitForExit(90000)) { try { $p.Kill() } catch { } }
    Remove-Item -Recurse -Force $prof -ErrorAction SilentlyContinue
    Test-Path $pdf
}

function Save-Outputs($run, [string]$dir, [string]$logText) {
    New-Item -ItemType Directory -Force -Path $dir | Out-Null
    $bom = New-Object Text.UTF8Encoding $true; $plain = New-Object Text.UTF8Encoding $false
    $base = Join-Path $dir ("ONT_Bootup_{0}_{1}" -f ($run.deviceName -replace '[^A-Za-z0-9]+', '-'), $run.runId)
    [IO.File]::WriteAllText("$base.csv", (RunCsv $run), $bom)
    [IO.File]::WriteAllText("$base.html", (ReportHtml $run), $plain)
    [IO.File]::WriteAllText("$base.json", ($run | ConvertTo-Json -Depth 9), $plain)
    if ($logText) { [IO.File]::WriteAllText("$base.log", $logText, $plain) }
    $pdf = ''
    if (-not $NoPdf) { if (Write-Pdf "$base.html" "$base.pdf") { $pdf = "$base.pdf" } }
    [pscustomobject]@{ base = $base; pdf = $pdf }
}

# ===================================================================================== demo (sample report, nothing is touched)
function Demo-Run {
    $rnd = New-Object Random 11
    $script:Med = @{ ETH = @{ name = 'Ethernet'; mac = '3c:22:fb:aa:bb:01'; ifIndex = 7 }; WIFI = @{ name = 'Wi-Fi'; mac = '3c:22:fb:aa:bb:02'; ifIndex = 12 } }
    $script:OntAddr = '192.168.1.1'
    $t = (NowMs) - 3600000
    $its = @()
    for ($i = 1; $i -le 10; $i++) {
        $it = New-Iteration $i
        $it.lossAt = $t; $it.cuts = @($t, ($t + 9000)); $it.lastCutAt = $t + 9000; $it.t0 = $t + 11000 + 4000
        $t0 = $it.t0; $j = { param($a, $b) $rnd.Next($a, $b) }
        $e = $it.media['ETH']; $w = $it.media['WIFI']
        $e.upAt = $t0 + (& $j 36000 41000); $e.speedMbps = 1000
        $e.v4At = $e.upAt + (& $j 2500 6500); $e.v4 = '192.168.1.23'; $e.gw4 = '192.168.1.1'; $e.dns4 = '192.168.1.1'; $e.dhcp = '192.168.1.1'; $e.leaseSec = 86400; $e.leaseObtained = $e.v4At - 400; $e.leaseFresh = $true
        $it.ontReadyAt = $e.v4At
        $e.gwReplyAt = $e.v4At + (& $j 300 900)
        $e.inet4At = $t0 + (& $j 62000 78000); $e.ncsi4At = $e.inet4At + (& $j 1500 4000)
        $w.upAt = $t0 + (& $j 64000 92000); $w.ssid = 'GNXSD6600046_stability'; $w.bssid = 'a4:c6:4f:12:ad:ed'; $w.band = '5 GHz'; $w.channel = 40; $w.rssi = -(& $j 44 52); $w.speedMbps = 866; $w.rxMbps = 780
        $w.v4At = $w.upAt + (& $j 1800 4200); $w.v4 = '192.168.1.20'; $w.gw4 = '192.168.1.1'; $w.dns4 = '192.168.1.1'; $w.dhcp = '192.168.1.1'; $w.leaseSec = 86400; $w.leaseObtained = $w.v4At - 300; $w.leaseFresh = $true
        $w.gwReplyAt = $w.v4At + (& $j 200 700); $w.inet4At = [math]::Max($e.inet4At, $w.v4At) + (& $j 400 1500); $w.ncsi4At = $w.inet4At + (& $j 1200 3500)
        foreach ($r in @($e, $w)) {
            $r.v6At = [math]::Max($r.v4At, $t0 + (& $j 70000 88000)); $r.v6 = "2401:4900:1c2a:5e1::$(Ternary ($r -eq $e) '23' '20')"; $r.v6Origin = 'SLAAC'; $r.gw6 = 'fe80::1'; $r.dns6 = '2401:4900:1c2a:5e1::1'
            $r.inet6At = $r.v6At + (& $j 6000 14000); $r.ncsi6At = $r.inet6At + (& $j 2000 6000)
            $mk = { param($tgt, $avg, $recv) $recs = @(); for ($k = 0; $k -lt 10; $k++) { $recs += [pscustomobject]@{ seq = $k + 1; t0 = $t0 + 200000 + $k * 1000; t1 = 0; text = $(if ($k -lt $recv) { "Reply from ${tgt}: bytes=32 time=$([int]($avg + $rnd.Next(-4, 6)))ms TTL=117" } else { 'Request timed out.' }) } }; PingStats $tgt $r.v4 $recs }
            $r.ping4 = & $mk '8.8.8.8' $(Ternary ($r -eq $e) 11 14) 10
            $r.ping6 = & $mk '2001:4860:4860::8888' $(Ternary ($r -eq $e) 13 17) 10
        }
        if ($i -eq 4) {   # Wi-Fi never came back
            Reset-Medium $w; $w.ping4 = $null; $w.ping6 = $null; $w.ssid = ''; $w.v6 = ''; $w.v6At = 0; $w.leaseFresh = $null
            $w.logCause = 'WLAN connect failed – The network is not available. (SSID not broadcast yet when Windows scanned)'
            $w.logLines = @('12-03 10:14:22.114 Error WLAN-AutoConfig [8002]: WLAN AutoConfig service failed to connect to a wireless network. | SSID: GNXSD6600046_stability | Failure Reason:The network is not available.')
        }
        if ($i -eq 7) {   # no RA on Ethernet this boot
            $e.v6At = 0; $e.v6 = ''; $e.inet6At = 0; $e.ncsi6At = 0; $e.ping6 = $null
            $e.logCause = 'No DHCPv6 error logged – SLAAC needs a Router Advertisement from the ONT, which Windows does not log (ONT IPv6 LAN / RA not enabled or WAN IPv6 not up yet)'
        }
        if ($i -eq 9) { $w.ping6 = & { $recs = @(); for ($k = 0; $k -lt 10; $k++) { $recs += [pscustomobject]@{ seq = $k + 1; t0 = $t0 + 200000 + $k * 1000; t1 = 0; text = $(if ($k % 4 -ne 3) { "Reply from 2001:4860:4860::8888: time=$(18 + $k)ms" } else { 'Request timed out.' }) } }; PingStats '2001:4860:4860::8888' $w.v6 $recs } }
        foreach ($r in @($e, $w)) { foreach ($pp in @($r.ping4, $r.ping6)) { if ($pp) { $pp.reason = PingReason $pp $(Ternary ($pp.target -match ':') 'IPv6' 'IPv4') $MNAME[$r.medium] } } }
        $it.timeline = @([pscustomobject]@{ t = $it.lossAt; event = 'ONT power loss – Ethernet link down' }, [pscustomobject]@{ t = $it.lastCutAt; event = 'power cut #2' }, [pscustomobject]@{ t = $e.upAt; event = 'Ethernet link up 1000 Mbps' }, [pscustomobject]@{ t = $e.v4At; event = 'Ethernet IPv4 192.168.1.23' })
        Set-T0 $it
        Evaluate $it
        $it.endedAt = $t0 + 230000; $its += $it
        $t = $t0 + 330000
    }
    [pscustomobject][ordered]@{
        runId = 'BOOT-DEMO-' + (Get-Date).ToString('yyyyMMdd-HHmm'); deviceName = 'DEMO-LAPTOP'; deviceModel = 'Dell Latitude 5440 (demo)'; os = 'Windows 11 Pro 23H2 (build 22631)'
        ethDesc = 'Ethernet · Intel(R) Ethernet Connection I219-LM · 3c:22:fb:aa:bb:01'; wifiDesc = 'Wi-Fi · Intel(R) Wi-Fi 6E AX211 160MHz · 3c:22:fb:aa:bb:02'; ontIp = '192.168.1.1'
        ont = [ordered]@{ model = $(Ternary $OntModel $OntModel 'gnx46 (demo)'); firmware = $(Ternary $OntFirmware $OntFirmware 'demo-fw'); serial = $OntSerial }
        ontAccess = 'off'; tester = 'Pritam'; startedAt = $its[0].lossAt - 5000; endedAt = $its[-1].endedAt; stoppedReason = 'Completed'
        t0Method = 'first link-up seen by the laptop after the power cut (Ethernet link or Wi-Fi association) = ONT detected ON'; configText = (ConfigText); iterations = $its
    }
}

function ConfigText {
    "$(Ternary $Iterations $Iterations '?') boot-ups · boot timeout $BootTimeoutSec s · settle $SettleSec s · ping $PingCount × v4 $Ipv4Target + v6 $Ipv6Target, gap $PingIntervalMs ms, timeout $PingTimeoutMs ms$(if ($PacketSize) { ", $PacketSize B" })$(Ternary $Ipv6Optional ' · IPv6 optional' '')$(Ternary $WifiKick ' · Wi-Fi kick' '')"
}

# ===================================================================================== main
if ($Demo) {
    if (-not $Iterations) { $Iterations = 10 }
    Say 'DEMO – synthetic 10-boot run (nothing is touched)' 'Cyan'
    $run = Demo-Run
    $o = Save-Outputs $run (Join-Path $OutDir ('DEMO_' + $run.runId)) "demo log`n"
    Say "Saved: $($o.base).csv / .html$(if ($o.pdf) { ' / .pdf' })" 'Green'
    return
}

if (-not $IsWin) { throw 'This script runs on Windows (use -Demo elsewhere).' }
$principal = New-Object Security.Principal.WindowsPrincipal([Security.Principal.WindowsIdentity]::GetCurrent())
if (-not $principal.IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)) { Say 'Note: not running as Administrator – Windows event-log root causes may be incomplete (use Run_Test4.bat).' 'Yellow' }
function Ask([string]$q, $def) { $a = Read-Host "$q [$def]"; if ([string]::IsNullOrWhiteSpace($a)) { $def } else { $a.Trim() } }

Say "=== Test Case 4 – ONT boot-up cycle (Windows)  v$ScriptVersion ===" 'Cyan'
Say 'The ONT power cycles come from your PDU power script – this window only watches and measures.' 'DarkGray'
while ($Iterations -le 0) {
    $a = Read-Host 'How many ONT boot-ups (iterations) should be captured? [Enter = 10]'
    if ([string]::IsNullOrWhiteSpace($a)) { $Iterations = 10; break }
    [int]$n = 0; if ([int]::TryParse(($a + '').Trim(), [ref]$n) -and $n -gt 0) { $Iterations = $n } else { Say '  please type a number greater than 0' 'Yellow' }
}
Say "  → $Iterations boot-up(s)" 'DarkGray'
$interactive = ($PSBoundParameters.Keys | Where-Object { $_ -ne 'Iterations' }).Count -eq 0 -and [Environment]::UserInteractive

Find-Adapters
if ($script:Med.Count -eq 0) { throw 'No Ethernet or Wi-Fi adapter found (use -EthAdapter / -WifiAdapter).' }
foreach ($m in $MEDIA) { if ($script:Med.ContainsKey($m)) { $st = MediaState $m; Say ("  {0,-8}: {1} · {2} · {3}" -f $MNAME[$m], $script:Med[$m].name, $script:Med[$m].desc, $(if ($st.up) { "up · $($st.v4) gw $($st.gw4)" } else { 'DOWN' })) } }
if (-not $OntIp) { foreach ($m in $MEDIA) { if (-not $OntIp -and $script:Med.ContainsKey($m)) { $OntIp = (MediaState $m).gw4 } } }
if (-not $OntIp) { $OntIp = '192.168.1.1' }

if ($interactive -and $script:Med.ContainsKey('WIFI') -and $script:Med.ContainsKey('ETH')) {
    # the Android phone is the Wi-Fi client in this test; the laptop Wi-Fi is measured only when it is on the ONT too
    $ws = MediaState 'WIFI'
    $def = Ternary ($ws.up -and (SameSubnet24 $ws.v4 $OntIp) -and $ws.v4) 'y' 'n'
    if ((Ask "Also measure the laptop Wi-Fi ($($script:Med.WIFI.name))? y/n" $def) -notmatch '^[yY]') { $script:Med.Remove('WIFI'); Say '  laptop Wi-Fi not measured (Ethernet only)' 'DarkGray' }
}
$doPcap = $Capture -and -not $NoCapture
if ($interactive -and -not $NoCapture) {
    if (Find-Wireshark) { $doPcap = ((Ask 'Wireshark packet capture + packet root cause? y/n' 'y') -match '^[yY]') }
    else { Say '  (Wireshark not installed - install it with Npcap to get the packet root cause report)' 'DarkGray' }
}
if ($interactive) {
    $OntIp = Ask 'ONT LAN IP' $OntIp
    $Ipv6Optional = ((Ask 'Is IPv6 mandatory? y/n' 'y') -match '^[nN]')
    $OntModel = Ask 'ONT model' $OntModel; $OntFirmware = Ask 'ONT firmware' $OntFirmware; $OntSerial = Ask 'ONT serial (optional)' $OntSerial
    $Tester = Ask 'Tester' $Tester
}
$script:OntAddr = $OntIp
$script:WifiProfile = ''
if ($script:Med.ContainsKey('WIFI')) {
    $w0 = Get-WlanInfo $script:Med['WIFI'].name; $script:WifiProfile = $w0.profile
    if ($w0.profile) { $pf = (netsh wlan show profile name="$($w0.profile)" 2>$null) -join "`n"; if ($pf -and $pf -notmatch '(?im)Connection mode\s*:\s*Connect automatically') { Say "WARNING: Wi-Fi profile '$($w0.profile)' is not 'Connect automatically' – Wi-Fi will not come back after the boot." 'Yellow' } }
}

$cs = $null; $os = $null
try { $cs = Get-CimInstance Win32_ComputerSystem; $os = Get-CimInstance Win32_OperatingSystem } catch { }
$runId = 'BOOT-' + (Get-Date).ToString('yyyyMMdd-HHmmss')
$run = [pscustomobject][ordered]@{
    runId = $runId; deviceName = $DeviceName; deviceModel = $(if ($cs) { "$($cs.Manufacturer) $($cs.Model)".Trim() } else { 'Windows PC' })
    os = $(if ($os) { "$($os.Caption) $((Get-ItemProperty 'HKLM:\SOFTWARE\Microsoft\Windows NT\CurrentVersion' -ErrorAction SilentlyContinue).DisplayVersion) (build $($os.BuildNumber))" } else { 'Windows' })
    ethDesc = $(if ($script:Med.ContainsKey('ETH')) { "$($script:Med.ETH.name) · $($script:Med.ETH.desc) · $($script:Med.ETH.mac)" } else { 'not used' })
    wifiDesc = $(if ($script:Med.ContainsKey('WIFI')) { "$($script:Med.WIFI.name) · $($script:Med.WIFI.desc) · $($script:Med.WIFI.mac)" } else { 'not used' })
    ontIp = $OntIp; ont = [ordered]@{ model = $OntModel; firmware = $OntFirmware; serial = $OntSerial }
    ontAccess = 'off (no ONT SSH / GUI login in this test)'; tester = $Tester; startedAt = (NowMs); endedAt = 0; stoppedReason = ''
    t0Method = 'first link-up seen by the laptop after the power cut (Ethernet link or Wi-Fi association) = ONT detected ON'
    configText = (ConfigText); iterations = @()
}
$dir = Join-Path $OutDir ("{0}_{1}" -f ($DeviceName -replace '[^A-Za-z0-9]+', '-'), $runId)
New-Item -ItemType Directory -Force -Path $dir | Out-Null
foreach ($l in @('Microsoft-Windows-Dhcp-Client/Operational', 'Microsoft-Windows-Dhcpv6-Client/Operational')) { try { & wevtutil sl $l /e:true 2>$null | Out-Null } catch { } }
$pcap = $null
if ($doPcap) {
    $ad = @{}; foreach ($m in $MEDIA) { if ($script:Med.ContainsKey($m)) { $ad[$m] = @{ guid = $script:Med[$m].guid; Name = $script:Med[$m].name } } }
    $pcap = Start-PacketCapture $ad $dir $SnapLen
    if ($pcap -and -not $pcap.Ok) { Stop-PacketCapture $pcap; $pcap = $null; Say 'Wireshark dumpcap could not open the adapters (Npcap missing / not admin?) - no packet capture' 'Yellow' }
    elseif (-not $pcap) { Say 'Wireshark not found - no packet capture' 'Yellow' }
}

Say ''
Say "=== Test Case 4 · $runId · $Iterations boot-up(s) ===" 'Cyan'
Say "ONT    : $OntIp $OntModel $OntFirmware · no ONT login (power by the PDU script)"
Say "T0     : $($run.t0Method)"
Say "Config : $($run.configText)"
Say "Output : $dir"
if ($pcap) { Say "Pcap   : Wireshark on $(@($pcap.Media.Keys | ForEach-Object { $MNAME[$_] }) -join ' + ') -> $($pcap.Dir)" 'DarkCyan' }
Say 'Now start / keep running your PDU power script. Ctrl+C stops – results so far are kept.' 'DarkGray'

$its = New-Object Collections.ArrayList
$pending = 0
if (-not (MediaState (Primary)).up) { $pending = NowMs; Say "ONT looks DOWN right now – iteration 1 starts from now (times from the first power cut seen)." 'Yellow' }
try {
    for ($i = 1; $i -le $Iterations; $i++) {
        $it = New-Iteration $i
        Write-Host ("[{0}/{1}] waiting for ONT power loss " -f $i, $Iterations) -NoNewline -ForegroundColor White
        if (-not (Wait-OntDown $it $pending)) { $run.stoppedReason = "No ONT power loss within $WaitDownTimeoutSec s"; break }
        $pending = 0
        Write-Host ("→ lost {0} · watching boot-up…" -f (FmtT $it.lossAt)) -ForegroundColor White
        $next = Watch-Boot $it
        foreach ($r in $it.media.Values) {
            if (-not $r.v4At) { continue }
            $d = DhcpDetails $script:Med[$r.medium].ifIndex
            $r.leaseSec = $d.leaseSec; $r.leaseObtained = $d.leaseObtained; $r.v4Origin = $d.v4Origin; $r.v6Origin = $d.v6Origin
            if ($d.leaseObtained) { $r.leaseFresh = ($d.leaseObtained -ge $it.lossAt - 2000) }
            # Windows re-applies its cached lease the instant the link comes up (IPv4 visible at +0 s) and confirms it
            # with the ONT DHCP server afterwards. The real allocation is the DHCPACK time (Windows keeps whole seconds).
            if ($r.leaseFresh -and ($r.v4At - $r.upAt) -le 1000 -and $d.leaseObtained -gt $r.v4At) {
                $r.v4CachedAt = $r.v4At; $r.v4At = [long]$d.leaseObtained
                if ($it.ontReadyAt -eq $r.v4CachedAt) { $it.ontReadyAt = $r.v4At }
                $it.timeline += [pscustomobject]@{ t = $r.v4At; event = "$($MNAME[$r.medium]) DHCPACK from the ONT (IPv4 $($r.v4) confirmed)" }
                $it.timeline = @($it.timeline | Sort-Object t)
            }
        }
        if ($next) { $it.aborted = 'ONT lost again before the test finished'; $pending = $next }
        else {
            Pause-Ms ($SettleSec * 1000)
            Run-Pings $it
        }
        Evaluate $it
        if (@($it.media.Values | Where-Object { -not $_.passed }).Count) {
            Pause-Ms 1500
            $evs = Get-LowerEvents ($it.lossAt - 500) (NowMs)
            foreach ($r in @($it.media.Values | Where-Object { -not $_.passed })) { $d = Decode-Lower $evs $r.failStage $r.medium $r.adapter; $r.logCause = $d.cause; $r.logLines = @($d.lines) }
        }
        $it.endedAt = NowMs
        [void]$its.Add($it)
        Say ("      cuts {0} · ONT detected ON {1} ({2}, {3} s after the power loss){4}" -f $it.cuts.Count, (FmtT $it.t0), $it.t0Source, (N (Sec (Rel $it.t0 $it.lossAt))), $(if ($it.ontBootAt) { " · ONT kernel +$(N (Sec (Rel $it.ontBootAt $it.t0))) s" })) 'DarkGray'
        foreach ($r in $it.media.Values) {
            $t0 = $it.t0
            $s = "link $(N (Sec (Rel $r.upAt $t0)))s · v4 $(N (Sec (Rel $r.v4At $t0)))s · v6 $(N (Sec (Rel $r.v6At $t0)))s · inet4 $(N (Sec (Rel $r.inet4At $t0)))s · inet6 $(N (Sec (Rel $r.inet6At $t0)))s" +
                 $(if ($r.ping4) { " · ping4 $($r.ping4.received)/$($r.ping4.sent) $(N $r.ping4.avgMs)ms" }) + $(if ($r.ping6) { " · ping6 $($r.ping6.received)/$($r.ping6.sent) $(N $r.ping6.avgMs)ms" })
            if ($r.passed) { Say ("      {0,-8} {1} → PASS" -f $MNAME[$r.medium], $s) 'Green' }
            else { Say ("      {0,-8} {1} → FAIL {2}: {3}" -f $MNAME[$r.medium], $s, $STAGE[$r.failStage], $r.reason) 'Red'; if ($r.logCause) { Say "               lower layer: $($r.logCause)" 'Yellow' } }
            if (@($r.warnings).Count) { Say "               ⚠ $(@($r.warnings) -join '; ')" 'Yellow' }
        }
        try { $run.iterations = @($its); [IO.File]::WriteAllText((Join-Path $dir 'progress.csv'), (RunCsv $run), (New-Object Text.UTF8Encoding $true)) } catch { }
    }
    if (-not $run.stoppedReason) { $run.stoppedReason = 'Completed' }
} catch [System.Management.Automation.PipelineStoppedException] {
    $run.stoppedReason = 'Stopped by user'
} catch {
    $run.stoppedReason = "Error: $($_.Exception.Message)"
    Say "ERROR: $($_.Exception.Message)" 'Red'
} finally {
    Close-Pool
    if ($pcap) { Stop-PacketCapture $pcap }
    if (-not $run.stoppedReason) { $run.stoppedReason = 'Stopped by user (Ctrl+C)' }
    $run.endedAt = NowMs
    $run.iterations = @($its)
    $lines = @(Get-LowerEvents ($run.startedAt - 1000) (NowMs) | ForEach-Object { $_.line })
    $logText = "# Lower-layer events – $runId – $($run.deviceName)`r`n# Logs: $($LOWER_LOGS -join ', ')`r`n" + ($lines -join "`r`n") + "`r`n"
    $o = Save-Outputs $run $dir $logText
    Remove-Item (Join-Path $dir 'progress.csv') -ErrorAction SilentlyContinue
    $pa = $null
    if ($pcap -and $its.Count) { Say ''; Say "Wireshark capture saved: $(PcapSummaryText $pcap)" 'DarkCyan'; $pa = Invoke-PcapAnalysis $dir }
    Say ''
    $okN = @($its | Where-Object { $_.passed }).Count
    Say "=== Result: $($its.Count) boot-ups · $okN all-media PASS · $($its.Count - $okN) with failures ===" $(Ternary ($its.Count -eq $okN) 'Green' 'Yellow')
    foreach ($m in $MEDIA) {
        if (-not $script:Med.ContainsKey($m)) { continue }
        $parts = foreach ($k in $KPIS.Keys) { $c = KpiCount @($its) $m $k; "$k $($c.pass)/$($c.pass + $c.fail)" }
        Say "  $($MNAME[$m]): $($parts -join ' · ')"
    }
    Say "  Files: $($o.base).csv / .html$(if ($o.pdf) { ' / .pdf' }) / .log" 'Green'
    if ($pa) { Say "  Packet root cause: $($pa.Html)" 'Green' }
    if ($o.pdf -and [Environment]::UserInteractive) { try { Invoke-Item $o.pdf } catch { } }
    if ($pa -and [Environment]::UserInteractive) { try { Invoke-Item $pa.Html } catch { } }
}
