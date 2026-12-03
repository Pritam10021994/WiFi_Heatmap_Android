<#
.SYNOPSIS
    Test Case 4 for a Windows laptop: ONT boot-up cycle – LAN IP allocation, Internet-up time and ping on
    BOTH LAN media (Ethernet + Wi-Fi), plus the ONT's own view of its clients (Telnet/SSH CLI and web GUI).

.DESCRIPTION
    The ONT power is NOT controlled by this script – your PDU / APC power script does that (power cuts,
    2 s delays, power ON). This script only watches the laptop side and captures every boot:

      1. Wait for the ONT to go down    – Ethernet link loss (and Wi-Fi loss). Every further cut in the same
                                          cycle (flow chart: ON X s → cut → 2 s → ON …) is counted.
      2. ONT power-ON reference (T0)    – marker file written by the power script (exact), otherwise
                                          last power cut + -OffGapSec (2 s, as in the flow chart).
      3. Boot-up, per medium            – link up, IPv4 (DHCP) and global IPv6 (SLAAC / DHCPv6) with times
                                          from T0 and from link-up, gateway, DNS, DHCP lease (new / reused),
                                          ONT LAN reachable, Internet IPv4 / IPv6 (first reply from the
                                          ping targets) and Windows NCSI Internet status for IPv4 / IPv6.
      4. Ping                           – 10 x IPv4 (8.8.8.8) and 10 x IPv6 (2001:4860:4860::8888), 1000 ms
                                          gap, on each medium from its own source address, all in parallel.
      5. ONT view (optional)            – PuTTY-style auto-login over Telnet / SSH (plink) and web-GUI login:
                                          connected clients per LAN port / Wi-Fi band, port / client speed,
                                          client IP and allocation time, ONT uptime. Commands, pages and
                                          parsers come from ont_profile.json (read-only commands only).
      6. Failure root cause             – stage + reason + lower-layer cause from the Windows event logs.
    Outputs (results\<PC>_<RunId>\): per-iteration CSV (one row per medium), ONT clients CSV, HTML + PDF
    report with charts, raw ONT outputs, lower-layer .log, run JSON.

    Run as Administrator (event logs / NCSI). Easiest: double-click Run_Test4.bat and answer the questions.

.EXAMPLE
    .\ONT_Bootup_Test.ps1                                         # interactive – asks iterations first
.EXAMPLE
    .\ONT_Bootup_Test.ps1 -Iterations 10 -OntCli telnet -OntUser admin -OntGui -OntModel gnx46
.EXAMPLE
    .\ONT_Bootup_Test.ps1 -Iterations 250 -PowerOnMarker C:\pdu\ont_on.txt
.EXAMPLE
    .\ONT_Bootup_Test.ps1 -Demo                                   # sample report, touches nothing
#>
[CmdletBinding()]
param(
    [int]$Iterations = 0,                  # ONT boot-ups to capture (asked first when not given)
    # ---------------- media
    [string]$EthAdapter = '',              # Ethernet adapter name (auto); 'none' = skip Ethernet
    [string]$WifiAdapter = '',             # Wi-Fi adapter name (auto);   'none' = skip Wi-Fi
    [string]$OntIp = '',                   # ONT LAN IP (auto = current gateway, else 192.168.1.1)
    # ---------------- boot detection / timing
    [int]$OffGapSec = 2,                   # power-cut → power-ON delay of the power script (flow chart: 2 s)
    [string]$PowerOnMarker = '',           # file the power script writes/touches at the final power ON (exact T0)
    [int]$WaitDownTimeoutSec = 0,          # 0 = wait for the power script forever
    [int]$BootTimeoutSec = 300,            # from T0: limit for link + IPv4 + IPv6 + Internet on every medium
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
    # ---------------- ONT access (part 4)
    [ValidateSet('none', 'telnet', 'ssh')][string]$OntCli = 'none',
    [int]$CliPort = 0,                     # 0 = 23 / 22
    [switch]$OntGui,
    [ValidateSet('http', 'https')][string]$GuiScheme = 'http',
    [int]$GuiPort = 0,
    [string]$OntUser = '',
    [string]$OntPassword = '',             # prompted (hidden) when empty and CLI/GUI is on
    [string]$GuiUser = '',                 # default = OntUser
    [string]$GuiPassword = '',             # default = OntPassword
    [string]$OntProfile = '',              # profile name inside ont_profile.json (default = "active")
    [string]$ProfileFile = '',             # default = ont_profile.json next to this script
    [string]$Plink = '',                   # plink.exe path (auto: PuTTY folder / PATH)
    # ---------------- details / outputs
    [string]$OntModel = '',
    [string]$OntFirmware = '',
    [string]$OntSerial = '',
    [string]$Tester = $env:USERNAME,
    [string]$DeviceName = $env:COMPUTERNAME,
    [string]$OutDir = '',
    [switch]$NoPdf,
    [string]$Browser = '',
    [switch]$Demo
)

$ErrorActionPreference = 'Stop'
[Threading.Thread]::CurrentThread.CurrentCulture = [Globalization.CultureInfo]::InvariantCulture
$INV = [Globalization.CultureInfo]::InvariantCulture
$ScriptVersion = '1.0.0'
$IsWin = ($env:OS -eq 'Windows_NT')
if (-not $OutDir) { $OutDir = Join-Path $PSScriptRoot 'results' }
if (-not $ProfileFile) { $ProfileFile = Join-Path $PSScriptRoot 'ont_profile.json' }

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

# ===================================================================================== ONT access (part 4) – profile
$DEFAULT_PROFILE = @'
{
  "active": "generic-linux",
  "profiles": {
    "generic-linux": {
      "description": "Busybox / Linux ONT shell (most Broadcom / Realtek / Econet based ONTs). Unknown commands just print 'not found'.",
      "cli": {
        "postLogin": [],
        "commands": [
          "cat /proc/uptime",
          "date +%s",
          "cat /proc/net/arp",
          "ip -6 neigh show",
          "cat /tmp/dhcp.leases /var/dhcp.leases /var/lib/misc/dnsmasq.leases /tmp/dnsmasq.leases 2>/dev/null",
          "dumpleases 2>/dev/null",
          "brctl showmacs br0 2>/dev/null",
          "brctl showstp br0 2>/dev/null | grep -E '^[a-z].* \\([0-9]+\\)$'",
          "for i in /sys/class/net/*; do echo \"PORT ${i##*/} speed=$(cat $i/speed 2>/dev/null) state=$(cat $i/operstate 2>/dev/null)\"; done",
          "for w in wl0 wl1 wl0.1 wl1.1; do echo \"== $w\"; wl -i $w assoclist 2>/dev/null; done",
          "for w in wlan0 wlan1 ath0 ath1; do echo \"== $w\"; iw dev $w station dump 2>/dev/null; done"
        ]
      },
      "gui": {
        "loginPage": "/",
        "loginUrl": "",
        "loginBody": "",
        "passwordEncoding": "plain",
        "tokenRegex": "",
        "successRegex": "",
        "pages": [],
        "logoutUrl": ""
      },
      "portMap": { "eth0": "LAN1", "eth1": "LAN2", "eth2": "LAN3", "eth3": "LAN4", "wl0": "Wi-Fi 5 GHz", "wl1": "Wi-Fi 2.4 GHz", "wlan0": "Wi-Fi 2.4 GHz", "wlan1": "Wi-Fi 5 GHz" }
    },
    "custom": {
      "description": "Fill in for your ONT: CLI commands that list LAN hosts / DHCP leases / Wi-Fi stations / LAN port status, and the GUI pages that show the same.",
      "cli": { "postLogin": [ { "send": "", "expect": "" } ], "commands": [] },
      "gui": { "loginPage": "/", "loginUrl": "", "loginBody": "", "passwordEncoding": "plain", "tokenRegex": "", "successRegex": "", "pages": [], "logoutUrl": "" },
      "portMap": {}
    }
  }
}
'@

function Load-OntProfile {
    $txt = $DEFAULT_PROFILE
    if (Test-Path -LiteralPath $ProfileFile) { $txt = [IO.File]::ReadAllText($ProfileFile) }
    $all = $txt | ConvertFrom-Json
    $name = Ternary $OntProfile $OntProfile $all.active
    $p = $all.profiles.$name
    if (-not $p) { throw "ONT profile '$name' not found in $ProfileFile" }
    $p | Add-Member -NotePropertyName name -NotePropertyValue $name -Force
    $p
}

# Read-only guard: the boot test must never change or reboot the ONT.
$UNSAFE_CMD = '(?i)^\s*(reboot|reset|restore|factory|erase|rm\s|mtd|flash|format|shutdown|poweroff|halt|passwd|kill|killall|ifdown|ifconfig\s+\S+\s+down|set\s|del\s|delete|write|save|commit|nvram\s+(set|commit|unset)|uci\s+(set|commit|delete)|config\s)'
function Test-SafeCommand([string]$c) { -not ($c -match $UNSAFE_CMD) }

# ===================================================================================== Telnet client (PuTTY-like auto-login, IAC negotiation, --More-- paging)
function TelnetFilter([byte[]]$buf, [int]$n, $stream) {
    $sb = New-Object Text.StringBuilder; $reply = New-Object Collections.Generic.List[byte]
    $i = 0
    while ($i -lt $n) {
        $b = $buf[$i]
        if ($b -eq 255 -and $i + 1 -lt $n) {
            $cmd = $buf[$i + 1]
            if ($cmd -ge 251 -and $cmd -le 254 -and $i + 2 -lt $n) {
                $opt = $buf[$i + 2]
                switch ($cmd) {
                    253 { $reply.AddRange([byte[]]@(255, 252, $opt)) }                                                      # DO   → WONT
                    251 { if ($opt -eq 1 -or $opt -eq 3) { $reply.AddRange([byte[]]@(255, 253, $opt)) } else { $reply.AddRange([byte[]]@(255, 254, $opt)) } }  # WILL → DO echo/SGA, else DONT
                }
                $i += 3; continue
            }
            if ($cmd -eq 250) { $j = $i + 2; while ($j + 1 -lt $n -and -not ($buf[$j] -eq 255 -and $buf[$j + 1] -eq 240)) { $j++ }; $i = $j + 2; continue }
            if ($cmd -eq 255) { [void]$sb.Append([char]255); $i += 2; continue }
            $i += 2; continue
        }
        if ($b -ne 0) { [void]$sb.Append([char]$b) }
        $i++
    }
    if ($reply.Count -and $stream) { try { $stream.Write($reply.ToArray(), 0, $reply.Count); $stream.Flush() } catch { } }
    $sb.ToString()
}

function Telnet-Read($t, [int]$waitMs) {
    $end = (NowMs) + $waitMs; $sb = New-Object Text.StringBuilder
    $buf = New-Object byte[] 8192
    while ((NowMs) -lt $end) {
        if ($t.stream.DataAvailable) {
            $n = $t.stream.Read($buf, 0, $buf.Length)
            if ($n -le 0) { $t.closed = $true; break }
            [void]$sb.Append((TelnetFilter $buf $n $t.stream))
        } else {
            if ($sb.Length -gt 0) { break }
            Start-Sleep -Milliseconds 40
        }
    }
    $sb.ToString()
}

function Telnet-Expect($t, [string]$regex, [int]$timeoutMs) {
    $end = (NowMs) + $timeoutMs; $acc = ''
    while ((NowMs) -lt $end -and -not $t.closed) {
        $chunk = Telnet-Read $t 300
        if ($chunk) {
            $acc += $chunk
            if ($chunk -match '(?i)--\s*more\s*--|press any key|<space>') { Telnet-Send $t ' ' $false }
            if ($acc -match $regex) { return @{ ok = $true; text = $acc } }
        }
    }
    @{ ok = $false; text = $acc }
}

function Telnet-Send($t, [string]$s, [bool]$newline = $true) {
    $b = [Text.Encoding]::ASCII.GetBytes($s + $(if ($newline) { "`r`n" } else { '' }))
    $t.stream.Write($b, 0, $b.Length); $t.stream.Flush()
}

$PROMPT_RX = '(?m)[\w@:/~\.\-\[\]\(\) ]{0,60}[>#\$%]\s*$'
function Invoke-TelnetSession([string]$hostName, [int]$port, [string]$user, [string]$pass, $profile, [string[]]$commands) {
    $log = New-Object Text.StringBuilder
    $res = @{ ok = $false; text = ''; error = ''; prompt = '' }
    $c = New-Object Net.Sockets.TcpClient
    try {
        $iar = $c.BeginConnect($hostName, $port, $null, $null)
        if (-not $iar.AsyncWaitHandle.WaitOne(6000)) { throw "telnet $($hostName):$port – connect timeout" }
        $c.EndConnect($iar)
        $t = @{ stream = $c.GetStream(); closed = $false }
        $first = Telnet-Expect $t '(?i)(login|user\s*name|username|user)\s*:\s*$|password\s*:\s*$|[>#\$%]\s*$' 10000
        [void]$log.Append($first.text)
        if (-not $first.ok) { throw 'no login prompt from the ONT within 10 s' }
        if ($first.text -match '(?i)(login|user\s*name|username|user)\s*:\s*$') {
            Telnet-Send $t $user
            $pw = Telnet-Expect $t '(?i)password\s*:\s*$' 8000; [void]$log.Append($pw.text)
            if (-not $pw.ok) { throw 'no password prompt after the user name' }
            Telnet-Send $t $pass
        } elseif ($first.text -match '(?i)password\s*:\s*$') { Telnet-Send $t $pass }
        $sh = Telnet-Expect $t ('(?i)(incorrect|invalid|fail|denied|error)[^\r\n]*$|(?i)(login|user\s*name|username)\s*:\s*$|' + $PROMPT_RX) 10000
        [void]$log.Append(($sh.text -replace [regex]::Escape($pass), '********'))
        if (-not $sh.ok) { throw 'no shell prompt after login' }
        if ($sh.text -match '(?i)(incorrect|invalid|failed|denied)' -or $sh.text -match '(?i)(login|user\s*name|username)\s*:\s*$') { throw 'ONT rejected the user name / password' }
        foreach ($st in @($profile.cli.postLogin)) {
            if (-not $st -or -not $st.send) { continue }
            if (-not (Test-SafeCommand $st.send)) { [void]$log.Append("`r`n[skipped unsafe postLogin '$($st.send)']`r`n"); continue }
            Telnet-Send $t $st.send
            $want = $(if ($st.expect) { [string]$st.expect } else { $PROMPT_RX })
            $x = Telnet-Expect $t ('(?i)password\s*:\s*$|' + $want) 8000; [void]$log.Append($x.text)
            if ($x.ok -and $x.text -match '(?i)password\s*:\s*$' -and $pass) { Telnet-Send $t $(if ($st.password) { [string]$st.password } else { $pass }); $x = Telnet-Expect $t $want 8000; [void]$log.Append($x.text) }
        }
        $lastText = $sh.text
        foreach ($x in @($log.ToString())) { $lastText = $x }
        Telnet-Send $t ''
        $pr = Telnet-Expect $t $PROMPT_RX 2500
        if ($pr.ok) { $lastText = $pr.text }
        $promptLine = (($lastText -split "`r?`n") | Where-Object { $_.Trim() } | Select-Object -Last 1)
        $promptLine = Ternary ($promptLine -and $promptLine.Trim() -match '[>#\$%]$' -and $promptLine.Trim().Length -le 60) $promptLine.Trim() ''
        $res.prompt = $promptLine
        $pRx = Ternary $promptLine ('(?m)' + [regex]::Escape($promptLine) + '\s*$') $PROMPT_RX
        foreach ($cmd in $commands) {
            if (-not (Test-SafeCommand $cmd)) { [void]$log.Append("`r`n### $cmd`r`n[skipped – not a read-only command]`r`n"); continue }
            [void]$log.Append("`r`n### $cmd`r`n")
            Telnet-Send $t $cmd
            $o = Telnet-Expect $t $pRx 20000
            $body = $o.text
            $lines = @($body -split "`r?`n")
            if ($lines.Count -and $lines[0].Trim().EndsWith($cmd.Trim())) { $lines = $lines[1..($lines.Count - 1)] }    # drop the echo
            [void]$log.Append(($lines -join "`r`n"))
            if (-not $o.ok) { [void]$log.Append("`r`n[no prompt after 20 s]") }
        }
        try { Telnet-Send $t 'exit' } catch { }
        $res.ok = $true
    } catch { $res.error = $_.Exception.Message; [void]$log.Append("`r`n[ERROR] $($res.error)") }
    finally { try { $c.Close() } catch { } }
    $res.text = $log.ToString()
    $res
}

# ===================================================================================== SSH via plink (PuTTY command line)
function Find-Plink {
    if ($Plink) { return $Plink }
    foreach ($p in @("$env:ProgramFiles\PuTTY\plink.exe", "${env:ProgramFiles(x86)}\PuTTY\plink.exe", (Join-Path $PSScriptRoot 'plink.exe'))) { if ($p -and (Test-Path $p)) { return $p } }
    $c = Get-Command plink.exe -ErrorAction SilentlyContinue; if ($c) { return $c.Source }
    ''
}

function Run-Proc([string]$exe, [string]$argLine, [string]$stdin, [int]$timeoutMs) {
    $psi = New-Object Diagnostics.ProcessStartInfo $exe, $argLine
    $psi.UseShellExecute = $false; $psi.RedirectStandardInput = $true; $psi.RedirectStandardOutput = $true; $psi.RedirectStandardError = $true; $psi.CreateNoWindow = $true
    $p = [Diagnostics.Process]::Start($psi)
    $so = $p.StandardOutput.ReadToEndAsync(); $se = $p.StandardError.ReadToEndAsync()
    if ($stdin) { $p.StandardInput.Write($stdin) }
    $p.StandardInput.Close()
    if (-not $p.WaitForExit($timeoutMs)) { try { $p.Kill() } catch { } }
    @{ out = $so.Result; err = $se.Result; code = $(try { $p.ExitCode } catch { -1 }) }
}

function Invoke-SshSession([string]$hostName, [int]$port, [string]$user, [string]$pass, $profile, [string[]]$commands) {
    $res = @{ ok = $false; text = ''; error = '' }
    $pl = Find-Plink
    if (-not $pl) { $res.error = 'plink.exe not found – install PuTTY or pass -Plink <path>'; $res.text = "[ERROR] $($res.error)"; return $res }
    $safe = @($commands | Where-Object { Test-SafeCommand $_ })
    $script = ''
    foreach ($st in @($profile.cli.postLogin)) { if ($st -and $st.send -and (Test-SafeCommand $st.send)) { $script += "$($st.send)`n" } }
    foreach ($cmd in $safe) { $script += "echo '### $($cmd -replace "'", '')'`n$cmd`n" }
    $script += "exit`n"
    $a = "-ssh -P $port -l `"$user`" -pw `"$pass`" $hostName"
    $r = Run-Proc $pl "-batch $a" $script 60000
    if (($r.err + $r.out) -match '(?i)host key is not cached|POTENTIAL SECURITY BREACH|Cannot confirm a host key') {
        # first contact: accept and cache the ONT host key once (PuTTY asks 'Store key in cache?')
        $null = Run-Proc $pl "$a exit" "y`n" 20000
        $r = Run-Proc $pl "-batch $a" $script 60000
    }
    $res.text = ($r.out + $(if ($r.err) { "`r`n[stderr] " + $r.err } else { '' })) -replace [regex]::Escape($pass), '********'
    if ($r.err -match '(?i)access denied|authentication failed|password') { $res.error = 'ONT rejected the SSH user name / password' }
    elseif ($r.code -ne 0 -and -not $r.out) { $res.error = "plink exit $($r.code): $(OneLine $r.err 160)" }
    else { $res.ok = $true }
    $res
}

# ===================================================================================== web GUI login (generic form / profile driven)
function Enc-Password([string]$p, [string]$how, [string]$token) {
    switch ($how) {
        'base64' { return [Convert]::ToBase64String([Text.Encoding]::UTF8.GetBytes($p)) }
        'md5' { $h = [Security.Cryptography.MD5]::Create() }
        'sha256' { $h = [Security.Cryptography.SHA256]::Create() }
        'sha256-token' { $h = [Security.Cryptography.SHA256]::Create(); $p = $token + $p }
        default { return $p }
    }
    (($h.ComputeHash([Text.Encoding]::UTF8.GetBytes($p)) | ForEach-Object { $_.ToString('x2') }) -join '')
}

function Web([string]$url, [string]$method, $session, [string]$body, [string]$referer) {
    $a = @{ Uri = $url; Method = $method; WebSession = $session; UseBasicParsing = $true; TimeoutSec = 20; MaximumRedirection = 5; ErrorAction = 'Stop' }
    if ($body) { $a.Body = $body; $a.ContentType = 'application/x-www-form-urlencoded' }
    if ($referer) { $a.Headers = @{ Referer = $referer } }
    if ($PSVersionTable.PSVersion.Major -ge 7) { $a.SkipCertificateCheck = $true; $a.SkipHttpErrorCheck = $true }
    try { $r = Invoke-WebRequest @a; return @{ status = [int]$r.StatusCode; text = [string]$r.Content } }
    catch {
        $resp = $_.Exception.Response
        if ($resp) { $txt = ''; try { $sr = New-Object IO.StreamReader($resp.GetResponseStream()); $txt = $sr.ReadToEnd() } catch { }; return @{ status = [int]$resp.StatusCode; text = $txt } }
        throw
    }
}

function Invoke-GuiSession([string]$base, [string]$user, [string]$pass, $profile) {
    $res = @{ ok = $false; error = ''; pages = @() }
    if ($PSVersionTable.PSVersion.Major -lt 7) {
        [Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12 -bor [Net.SecurityProtocolType]::Tls11 -bor [Net.SecurityProtocolType]::Tls
        [Net.ServicePointManager]::ServerCertificateValidationCallback = { $true }
    }
    $g = $profile.gui
    $ws = New-Object Microsoft.PowerShell.Commands.WebRequestSession
    try {
        $lp = Web ($base + $(Ternary $g.loginPage $g.loginPage '/')) 'GET' $ws '' ''
        $res.pages += @{ name = 'login_page'; text = $lp.text }
        $token = ''
        if ($g.tokenRegex) { $m = [regex]::Match($lp.text, [string]$g.tokenRegex); if ($m.Success) { $token = $m.Groups[$m.Groups.Count - 1].Value } }
        $pw = Enc-Password $pass ([string]$g.passwordEncoding) $token
        $E = { param($s) [Uri]::EscapeDataString([string]$s) }
        $url = [string]$g.loginUrl; $body = [string]$g.loginBody
        if (-not $body) {
            # auto: the first <form> holding a password field
            $fm = [regex]::Match($lp.text, '(?is)<form[^>]*>.*?</form>')
            foreach ($f in [regex]::Matches($lp.text, '(?is)<form[^>]*>.*?</form>')) { if ($f.Value -match '(?i)type\s*=\s*["'']?password') { $fm = $f; break } }
            if (-not $fm.Success) { throw 'no login form found on the GUI login page – set gui.loginUrl / gui.loginBody in ont_profile.json' }
            if (-not $url) { $am = [regex]::Match($fm.Value, '(?i)<form[^>]*action\s*=\s*["'']([^"'']*)'); $url = Ternary $am.Success $am.Groups[1].Value $g.loginPage }
            $pairs = @()
            foreach ($in in [regex]::Matches($fm.Value, '(?is)<input[^>]*>')) {
                $nm = [regex]::Match($in.Value, '(?i)name\s*=\s*["'']?([^"''\s>]+)'); if (-not $nm.Success) { continue }
                $ty = [regex]::Match($in.Value, '(?i)type\s*=\s*["'']?([^"''\s>]+)'); $type = Ternary $ty.Success $ty.Groups[1].Value.ToLower() 'text'
                $va = [regex]::Match($in.Value, '(?i)value\s*=\s*["'']([^"'']*)'); $val = Ternary $va.Success $va.Groups[1].Value ''
                $n = $nm.Groups[1].Value
                if ($type -eq 'password') { $val = $pw }
                elseif ($type -in @('hidden', 'submit')) { }
                elseif ($type -in @('button', 'checkbox', 'radio', 'reset', 'image', 'file')) { continue }
                elseif ($n -match '(?i)user|login|name|account|usr') { $val = $user }
                $pairs += "$(& $E $n)=$(& $E $val)"
            }
            $body = $pairs -join '&'
        } else {
            $body = $body.Replace('{user}', (& $E $user)).Replace('{pass}', (& $E $pw)).Replace('{token}', (& $E $token))
        }
        if ($url -notmatch '^https?://') { $url = $base + '/' + $url.TrimStart('/') }
        $lr = Web $url 'POST' $ws $body ($base + '/')
        $res.pages += @{ name = 'login_response'; text = $lr.text }
        $okLogin = if ($g.successRegex) { $lr.text -match [string]$g.successRegex } else { $lr.status -lt 400 -and $lr.text -notmatch '(?i)type\s*=\s*["'']?password' -and $lr.text -notmatch '(?i)(incorrect|invalid|wrong)\s+(user|password|account)|login failed' }
        if (-not $okLogin) { throw "GUI login failed (HTTP $($lr.status)) – check user / password or set gui.loginUrl, loginBody, passwordEncoding in ont_profile.json" }
        foreach ($pg in @($g.pages)) {
            if (-not $pg) { continue }
            if ($pg -match '(?i)reboot|reset|restore|factory|upgrade|logout|delete|apply|commit') { $res.pages += @{ name = "skipped:$pg"; text = '[skipped – page name looks like an action, not a status page]' }; continue }
            try { $r = Web ($base + '/' + ([string]$pg).TrimStart('/')) 'GET' $ws '' ($base + '/'); $res.pages += @{ name = [string]$pg; text = $r.text } }
            catch { $res.pages += @{ name = [string]$pg; text = "[ERROR] $($_.Exception.Message)" } }
        }
        if ($g.logoutUrl) { try { $null = Web ($base + '/' + ([string]$g.logoutUrl).TrimStart('/')) 'GET' $ws '' '' } catch { } }
        $res.ok = $true
    } catch { $res.error = $_.Exception.Message }
    $res
}

# ===================================================================================== ONT client parser (CLI text, HTML, JS arrays, JSON → one record per MAC)
$RX_MAC = '(?i)\b([0-9a-f]{2}(?:[:-][0-9a-f]{2}){5})\b'
$RX_V4 = '\b((?:25[0-5]|2[0-4]\d|1?\d?\d)(?:\.(?:25[0-5]|2[0-4]\d|1?\d?\d)){3})\b'
$RX_PORT = '(?i)\b(LAN\s?\d|ETH\s?\d|SSID\s?\d{1,2}|(?:2\.4|5|6)\s?G(?:Hz)?|wl\d(?:\.\d)?|ath\d{1,2}|ra\d|rai\d|wlan\d(?:-\d)?|eth\d(?:\.\d+)?|Wi-?Fi|Wireless|Ethernet|Wired)\b'
$RX_DT = '\b(\d{4}[-/]\d{2}[-/]\d{2}[ T]\d{2}:\d{2}:\d{2})\b'

function Norm-Mac([string]$m) { ($m -replace '-', ':').ToLower() }
function MediaOfPort([string]$p) {
    if (-not $p) { return '' }
    if ($p -match '(?i)wl|ath|ra\d|rai|wlan|ssid|wi-?fi|wireless|G(Hz)?$') { return 'Wi-Fi' }
    if ($p -match '(?i)lan|eth|wired|ethernet') { return 'Ethernet' }
    ''
}
function DurSec([string]$s) {
    $m = [regex]::Match($s, '(?i)(\d+)\s*(?:day|d)s?\s*,?\s*(\d{1,2}):(\d{2}):(\d{2})')
    if ($m.Success) { return [long]$m.Groups[1].Value * 86400 + [long]$m.Groups[2].Value * 3600 + [long]$m.Groups[3].Value * 60 + [long]$m.Groups[4].Value }
    $m = [regex]::Match($s, '(?i)(?:(\d+)\s*h(?:ours?|rs?)?\s*)?(?:(\d+)\s*m(?:in(?:utes?)?)?\s*)?(\d+)\s*s(?:ec(?:onds?)?)?\b')
    if ($m.Success -and $m.Value.Trim()) { return [long]("0" + $m.Groups[1].Value) * 3600 + [long]("0" + $m.Groups[2].Value) * 60 + [long]$m.Groups[3].Value }
    $m = [regex]::Match($s, '(?<![\d:.])(\d{1,3}):(\d{2}):(\d{2})(?![\d:])')
    if ($m.Success) { return [long]$m.Groups[1].Value * 3600 + [long]$m.Groups[2].Value * 60 + [long]$m.Groups[3].Value }
    $null
}

<# Flattens HTML / JS / JSON into one logical record per line. #>
function Flatten-Text([string]$t) {
    $x = $t -replace '(?i)</tr>|</li>|<br\s*/?>|</p>|</div>', "`n"
    $x = $x -replace '\}\s*,\s*\{', "}`n{" -replace '\)\s*,\s*new\s', ")`nnew " -replace '\)\s*;', ");`n" -replace '\\n', "`n"
    $x = $x -replace '(?i)</t[dh]>', ' | ' -replace '<[^>]+>', ' '
    $x = [Net.WebUtility]::HtmlDecode($x)
    $x = [regex]::Replace($x, '\\x([0-9a-fA-F]{2})', [Text.RegularExpressions.MatchEvaluator] { param($mm) [string][char][Convert]::ToInt32($mm.Groups[1].Value, 16) })
    $x -replace '[ \t]+', ' '
}

function Parse-OntText([string]$text, [string]$source, [string]$ontIp, $portMap, [long]$queryAt) {
    $recs = @{}; $ports = @{}; $bridge = @{}; $uptime = $null; $ontEpoch = $null
    $section = ''; $header = ''
    $um = [regex]::Match($text, '(?m)^\s*(\d+(?:\.\d+)?)\s+\d+(?:\.\d+)?\s*$')                            # /proc/uptime
    if ($um.Success) { $uptime = [double]$um.Groups[1].Value }
    else { $um = [regex]::Match($text, '(?i)\bup\s+(?:(\d+)\s*days?,\s*)?(\d{1,2}):(\d{2})|\bup\s+(\d+)\s*min'); if ($um.Success) { $uptime = Ternary $um.Groups[4].Success ([double]$um.Groups[4].Value * 60) ([double]("0" + $um.Groups[1].Value) * 86400 + [double]$um.Groups[2].Value * 3600 + [double]$um.Groups[3].Value * 60) } }
    $em = [regex]::Match($text, '(?m)^\s*(1[5-9]\d{8}|[2-3]\d{9})\s*$'); if ($em.Success) { $ontEpoch = [long]$em.Groups[1].Value }   # date +%s
    foreach ($raw in ((Flatten-Text $text) -split "`r?`n")) {
        $l = $raw.Trim(); if (-not $l) { continue }
        if ($l -match '^([A-Za-z][\w.\-]*)\s+\((\d+)\)$') { $bridge[$matches[2]] = $matches[1]; continue }                       # brctl showstp: "eth0 (2)"
        if ($l -match '^###\s*(.+)$') { $section = $matches[1]; $header = ''; continue }
        if ($l -match '^==\s*(\S+)') { $section = $matches[1]; continue }
        if ($l -match '^PORT\s+(\S+)\s+speed=(-?\d*)\s+state=(\S*)') {                                     # port status helper line
            $pn = $matches[1]; if ($pn -match '^(lo|sit|ip6|gre|bond|dummy|teql|tunl|imq|ifb)') { continue }
            $ports[$pn] = [pscustomobject]@{ port = $pn; label = $(if ($portMap -and $portMap.$pn) { $portMap.$pn } else { $pn }); speedMbps = $(if ($matches[2] -and [int]$matches[2] -gt 0) { [int]$matches[2] } else { $null }); state = $matches[3]; source = $source }
            continue
        }
        $mm = [regex]::Matches($l, $RX_MAC)
        if ($mm.Count -eq 0) { if ($l -match '[A-Za-z]{3,}' -and $l.Length -lt 200 -and $l -notmatch '(?i)--\s*more|press any key|[>#\$%]\s*$') { $header = $l }; continue }
        $mac = Norm-Mac $mm[0].Groups[1].Value
        if ($mac -eq '00:00:00:00:00:00' -or $mac -eq 'ff:ff:ff:ff:ff:ff') { continue }
        $ctx = "$section $header"
        $r = $recs[$mac]
        if (-not $r) { $r = [ordered]@{ mac = $mac; ipv4 = ''; ipv6 = @(); host = ''; port = ''; media = ''; speed = ''; rssi = ''; leaseRemainSec = $null; leaseExpiresAt = $null; onlineSec = $null; stamp = ''; sources = @(); raw = @() }; $recs[$mac] = $r }
        if ($r.sources -notcontains $source) { $r.sources += $source }
        if ($r.raw.Count -lt 4) { $r.raw += (OneLine $l 220) }
        foreach ($v in [regex]::Matches($l, $RX_V4)) { $ip = $v.Groups[1].Value; if ($ip -ne $ontIp -and $ip -notlike '255.*' -and $ip -ne '0.0.0.0' -and $ip -notlike '*.255' -and -not $r.ipv4) { $r.ipv4 = $ip } }
        foreach ($tok in ($l -split '[\s,;|"''()\[\]{}=]+')) {
            if ($tok -match ':' -and $tok -notmatch $RX_MAC -and ($tok.Split(':').Count -ge 3)) { $a = $null; if ([Net.IPAddress]::TryParse($tok, [ref]$a) -and [string]$a.AddressFamily -eq 'InterNetworkV6' -and (V6Kind $tok) -ne 'OTHER' -and $r.ipv6 -notcontains $tok) { $r.ipv6 += $tok } }
        }
        $pt = [regex]::Match($l, $RX_PORT)
        if (-not $pt.Success -and $section) { $pt = [regex]::Match($section, $RX_PORT) }
        if ($pt.Success -and (-not $r.port -or $r.port -like 'bridge port*')) { $raw = $pt.Groups[1].Value; $r.port = $(if ($portMap -and $portMap.$raw) { $portMap.$raw } else { $raw }); $r.media = MediaOfPort $r.port }
        if ($l -match '^\s*(\d+)\s+' + $RX_MAC + '\s+(yes|no)\s+([\d.]+)' -and -not $r.port) { $r.port = "bridge port $($matches[1])" }    # brctl showmacs
        if (-not $r.media) { $r.media = MediaOfPort $r.port; if (-not $r.media -and $ctx -match '(?i)wl|wlan|station|assoc|wireless|ssid') { $r.media = 'Wi-Fi' } }
        $sp = [regex]::Match($l, '(?i)\b(\d+(?:\.\d+)?)\s*(Mbps|Mbit/s|Mb/s|Gbps|Gbit/s)\b'); if (-not $sp.Success) { $sp = [regex]::Match($l, '(?i)\b(10|100|1000|2500|10000)\s*M?\s*/?\s*(Full|Half)\b') }
        if ($sp.Success -and -not $r.speed) { $r.speed = $sp.Value }
        $rs = [regex]::Match($l, '(-\d{2,3})\s*dBm'); if ($rs.Success) { $r.rssi = $rs.Groups[1].Value }
        $dt = [regex]::Match($l, $RX_DT); if ($dt.Success) { $r.stamp = $dt.Groups[1].Value }
        $ep = [regex]::Match($l, '^\s*(1[5-9]\d{8}|[2-3]\d{9})\s+' + $RX_MAC); if ($ep.Success) { $r.leaseExpiresAt = [long]$ep.Groups[1].Value }          # dnsmasq leases
        $ds = DurSec ($l -replace $RX_MAC, '' -replace $RX_V4, '' -replace $RX_DT, '')
        if ($null -ne $ds) {
            if ("$ctx $l" -match '(?i)lease|expir|remain') { $r.leaseRemainSec = $ds } elseif ("$ctx $l" -match '(?i)online|connect|uptime|duration|assoc|inactive|time') { if ("$ctx $l" -notmatch '(?i)inactive') { $r.onlineSec = $ds } }
        }
        $hm = [regex]::Match($l, '(?i)(?:host\s*name|hostname|device\s*name)\s*[:=]\s*"?([\w.\-]+)'); if ($hm.Success) { $r.host = $hm.Groups[1].Value }
        elseif ($ep.Success) { $f = $l -split '\s+'; if ($f.Count -ge 4 -and $f[3] -ne '*') { $r.host = $f[3] } }
    }
    foreach ($r in $recs.Values) {
        if ($r.port -match '^bridge port (\d+)$' -and $bridge[$matches[1]]) { $if = $bridge[$matches[1]]; $r.port = $(if ($portMap -and $portMap.$if) { $portMap.$if } else { $if }); $r.media = MediaOfPort $if }
    }
    [pscustomobject]@{ clients = @($recs.Values | ForEach-Object { [pscustomobject]$_ }); ports = @($ports.Values); uptimeSec = $uptime; ontEpoch = $ontEpoch; queryAt = $queryAt }
}

<# Merges CLI + GUI views; derives each client's IP allocation time. #>
function Merge-OntViews($views, [long]$leaseSec, [long]$t0) {
    $by = @{}; $ports = @(); $uptime = $null; $clockOffset = $null; $q = 0
    foreach ($v in @($views)) {
        if ($null -ne $v.uptimeSec -and $null -eq $uptime) { $uptime = $v.uptimeSec; $q = $v.queryAt }
        if ($null -ne $v.ontEpoch -and $null -eq $clockOffset) { $clockOffset = $v.ontEpoch * 1000 - $v.queryAt }       # ONT clock − laptop clock (ms)
        $ports += @($v.ports)
        foreach ($c in @($v.clients)) {
            $k = $c.mac
            if (-not $by.ContainsKey($k)) { $by[$k] = $c | Select-Object *; $by[$k] | Add-Member -NotePropertyName queryAt -NotePropertyValue $v.queryAt -Force; continue }
            $e = $by[$k]
            foreach ($f in @('ipv4', 'host', 'port', 'media', 'speed', 'rssi', 'stamp')) { if (-not $e.$f -and $c.$f) { $e.$f = $c.$f } }
            foreach ($f in @('leaseRemainSec', 'leaseExpiresAt', 'onlineSec')) { if ($null -eq $e.$f -and $null -ne $c.$f) { $e.$f = $c.$f } }
            $e.ipv6 = @(@($e.ipv6) + @($c.ipv6) | Select-Object -Unique)
            $e.sources = @(@($e.sources) + @($c.sources) | Select-Object -Unique)
            $e.raw = @(@($e.raw) + @($c.raw) | Select-Object -First 6)
        }
    }
    $bootAt = $null; if ($null -ne $uptime) { $bootAt = [long]($q - $uptime * 1000) }
    foreach ($e in $by.Values) {
        $alloc = $null; $how = ''
        if ($null -ne $e.leaseExpiresAt -and $leaseSec -gt 0 -and $null -ne $clockOffset) { $alloc = $e.leaseExpiresAt * 1000 - $clockOffset - $leaseSec * 1000; $how = 'lease expiry − lease time' }
        elseif ($null -ne $e.leaseRemainSec -and $leaseSec -gt 0 -and $e.leaseRemainSec -le $leaseSec) { $alloc = $e.queryAt - ($leaseSec - $e.leaseRemainSec) * 1000; $how = 'lease time − remaining' }
        elseif ($null -ne $e.onlineSec) { $alloc = $e.queryAt - $e.onlineSec * 1000; $how = 'ONT online time' }
        elseif ($e.stamp -and $null -ne $clockOffset) { try { $alloc = [DateTimeOffset]::new([datetime]::Parse($e.stamp.Replace('/', '-'), $INV)).ToUnixTimeMilliseconds() - $clockOffset; $how = 'ONT timestamp' } catch { } }
        $e | Add-Member -NotePropertyName allocatedAt -NotePropertyValue $alloc -Force
        $e | Add-Member -NotePropertyName allocHow -NotePropertyValue $how -Force
        $e | Add-Member -NotePropertyName allocAfterOnMs -NotePropertyValue $(if ($null -ne $alloc -and $t0) { [long]($alloc - $t0) } else { $null }) -Force
    }
    [pscustomobject]@{ clients = @($by.Values | Sort-Object { $_.media }, { $_.port }, { $_.ipv4 }); ports = @($ports | Sort-Object port -Unique); uptimeSec = $uptime; ontBootAt = $bootAt; clockOffsetMs = $clockOffset }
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
        v4 = ''; v4At = 0; apipaAt = 0; gw4 = ''; dns4 = ''; dhcp = ''; leaseSec = 0; leaseObtained = 0; leaseFresh = $null; v4Origin = ''
        v6 = ''; v6At = 0; v6Origin = ''; gw6 = ''; dns6 = ''
        gwReplyAt = 0; inet4At = 0; inet6At = 0; ncsi4At = 0; ncsi6At = 0; ncsiText = ''
        ping4 = $null; ping6 = $null; ontSees = ''
        kpi = [ordered]@{}; passed = $false; failStage = 'NONE'; reason = ''; warnings = @(); logCause = ''; logLines = @()
    }
}
function Reset-Medium($r) {
    foreach ($f in @('upAt', 'v4At', 'apipaAt', 'v6At', 'gwReplyAt', 'inet4At', 'inet6At', 'ncsi4At', 'ncsi6At', 'speedMbps')) { $r.$f = 0 }
    $r.v4 = ''; $r.v6 = ''; $r.ssid = ''; $r.bssid = ''; $r.band = ''; $r.channel = 0; $r.rssi = 0; $r.rxMbps = 0
}
function Rel($at, $ref) { if ($at -gt 0 -and $ref -gt 0) { [long]($at - $ref) } else { $null } }
function TL($it, [string]$ev) { $it.timeline += [pscustomobject]@{ t = (NowMs); event = $ev } }

function Read-Marker {
    if (-not $PowerOnMarker -or -not (Test-Path -LiteralPath $PowerOnMarker)) { return 0 }
    try {
        $fi = Get-Item -LiteralPath $PowerOnMarker
        $txt = ''; if ($fi.Length -lt 200) { $txt = ([IO.File]::ReadAllText($fi.FullName)).Trim() }
        $d = [datetime]::MinValue
        if ($txt -match '^\d{13}$') { return [long]$txt }
        if ($txt -match '^\d{10}(\.\d+)?$') { return [long]([double]$txt * 1000) }
        if ($txt -and [datetime]::TryParse($txt, $INV, [Globalization.DateTimeStyles]::AssumeLocal, [ref]$d)) { return [DateTimeOffset]::new($d).ToUnixTimeMilliseconds() }
        return [DateTimeOffset]::new($fi.LastWriteTime).ToUnixTimeMilliseconds()
    } catch { 0 }
}

function New-Iteration([int]$i) {
    $md = [ordered]@{}; foreach ($m in $MEDIA) { if ($script:Med.ContainsKey($m)) { $md[$m] = New-MediumResult $m } }
    [pscustomobject][ordered]@{
        index = $i; watchFrom = (NowMs); lossAt = 0; cuts = @(); lastCutAt = 0; t0 = 0; t0Source = ''; markerAt = 0
        ontReadyAt = 0; bootDoneAt = 0; endedAt = 0; media = $md; timeline = @(); ont = $null; ontErrors = @(); ontRawFiles = @()
        ontBootAt = 0; ontUptimeSec = $null; passed = $false; summary = ''; aborted = ''
    }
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
        $mk = Read-Marker
        if ($mk -gt ($it.lossAt - 1000) -and $mk -le $now + 1000 -and -not $it.ontReadyAt) { $it.markerAt = $mk }
        if ($it.markerAt) { $it.t0 = $it.markerAt; $it.t0Source = 'marker file from the power script (exact)' }
        else { $it.t0 = $it.lastCutAt + $OffGapSec * 1000L; $it.t0Source = "last power cut seen + $OffGapSec s (estimate)" }
        foreach ($m in @($it.media.Keys)) {
            $r = $it.media[$m]; $st = MediaState $m
            if (-not $st.up) {
                if (-not $r.sawDown) { $r.sawDown = $true; $r.downAt = $now }
                if ($r.upAt) {
                    if ($it.ontReadyAt -and $m -eq $p) { TL $it "$($MNAME[$m]) link down again after the ONT was up → next power cycle"; foreach ($kk in @($probes.Keys)) { $null = Receive-PingSeries $probes[$kk] }; $it.bootDoneAt = $now; return $now }
                    if ($it.ontReadyAt) { $r.flaps++ }
                    if ($m -eq $p) { $it.cuts += $now; $it.lastCutAt = $now; $it.markerAt = 0; TL $it "power cut #$($it.cuts.Count) ($($MNAME[$m]) link down again)" }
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
                if ($n.v4 -and -not $r.ncsi4At) { $r.ncsi4At = $now; TL $it "$($MNAME[$m]) NCSI IPv4 Internet" }
                if ($n.v6 -and -not $r.ncsi6At) { $r.ncsi6At = $now; TL $it "$($MNAME[$m]) NCSI IPv6 Internet" }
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
        if ($it.t0 -and $now - $it.t0 -gt $BootTimeoutSec * 1000L) { TL $it "boot timeout ($BootTimeoutSec s from ONT ON)"; break }
        Pause-Ms 250
    }
    foreach ($k in @($probes.Keys)) { $null = Receive-PingSeries $probes[$k] }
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

<# Phase 4 – the ONT's own view (CLI and/or GUI). #>
function Query-Ont($it, [string]$rawDir) {
    if ($OntCli -eq 'none' -and -not $OntGui) { return }
    $views = @(); $ip = $script:OntAddr
    $leaseSec = [long](MaxOf @($it.media.Values | ForEach-Object { $_.leaseSec }))
    $tag = 'iter{0:000}' -f $it.index
    if ($OntCli -ne 'none') {
        $q = NowMs
        $port = Ternary ($CliPort -gt 0) $CliPort (Ternary ($OntCli -eq 'ssh') 22 23)
        $cmds = @($script:Prof.cli.commands | Where-Object { $_ })
        $cr = if ($OntCli -eq 'ssh') { Invoke-SshSession $ip $port $OntUser $OntPassword $script:Prof $cmds } else { Invoke-TelnetSession $ip $port $OntUser $OntPassword $script:Prof $cmds }
        $f = Join-Path $rawDir "$($tag)_$($OntCli).txt"; [IO.File]::WriteAllText($f, $cr.text, (New-Object Text.UTF8Encoding $false)); $it.ontRawFiles += (Split-Path $f -Leaf)
        if ($cr.ok) { $views += Parse-OntText $cr.text $OntCli.ToUpper() $ip $script:Prof.portMap $q; TL $it "ONT $($OntCli.ToUpper()) query done" } else { $it.ontErrors += "$($OntCli.ToUpper()): $($cr.error)"; TL $it "ONT $($OntCli.ToUpper()) query failed – $($cr.error)" }
    }
    if ($OntGui) {
        $q = NowMs
        $base = "$($GuiScheme)://$ip$(if ($GuiPort -gt 0) { ":$GuiPort" })"
        $gr = Invoke-GuiSession $base $script:GuiUserEff $script:GuiPassEff $script:Prof
        $k = 0
        foreach ($pg in $gr.pages) {
            $k++; $nm = ($pg.name -replace '[^A-Za-z0-9_.-]+', '_'); if ($nm.Length -gt 40) { $nm = $nm.Substring($nm.Length - 40) }
            $f = Join-Path $rawDir ("{0}_gui{1:00}_{2}.html" -f $tag, $k, $nm); [IO.File]::WriteAllText($f, [string]$pg.text, (New-Object Text.UTF8Encoding $false)); $it.ontRawFiles += (Split-Path $f -Leaf)
            if ($pg.name -notlike 'login_*' -and $pg.name -notlike 'skipped:*') { $views += Parse-OntText ([string]$pg.text) 'GUI' $ip $script:Prof.portMap $q }
        }
        if ($gr.ok) { TL $it "ONT GUI login ok – $(@($script:Prof.gui.pages).Count) page(s) read" } else { $it.ontErrors += "GUI: $($gr.error)"; TL $it "ONT GUI failed – $($gr.error)" }
    }
    if ($views.Count) {
        $it.ont = Merge-OntViews $views $leaseSec $it.t0
        if ($it.ont.ontBootAt) { $it.ontBootAt = $it.ont.ontBootAt; $it.ontUptimeSec = $it.ont.uptimeSec }
    }
}

<# Verdict per medium. Every KPI is judged on its own (pass / fail / not reached). #>
function Evaluate($it) {
    $t0 = $it.t0
    foreach ($r in $it.media.Values) {
        $M = $MNAME[$r.medium]; $k = [ordered]@{}
        $lim = Ternary $it.aborted "before the ONT went down again ($(N (Sec ($it.bootDoneAt - $t0))) s after ONT ON – next power cycle)" "within $BootTimeoutSec s of ONT ON"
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
        if ($r.apipaAt -and $r.v4At) { $w += "APIPA first, DHCP address after $(N (Sec ($r.v4At - $r.apipaAt))) s" }
        if ($null -ne $r.leaseFresh -and -not $r.leaseFresh) { $w += 'Windows kept the previous DHCP lease (no new DHCPACK after the boot)' }
        if ($OntIp -and $r.gw4 -and $r.gw4 -ne $OntIp) { $w += "IPv4 gateway $($r.gw4) is not the ONT $OntIp" }
        if ($r.v4At -and $OntIp -and -not (SameSubnet24 $r.v4 $OntIp)) { $w += "IPv4 $($r.v4) not in the ONT LAN subnet" }
        if ($r.inet4At -and -not $r.ncsi4At) { $w += 'Windows NCSI never showed IPv4 Internet although pings worked' }
        if ($r.v4At -and $r.flaps -gt 0) { $w += "link dropped $($r.flaps)x during boot" }
        if ($it.ont -and $r.v4At) {
            $c = @($it.ont.clients | Where-Object { $_.mac -eq $r.mac }) | Select-Object -First 1
            if ($c) {
                $r.ontSees = (@($c.port, $c.ipv4, $(if ($c.speed) { $c.speed }), $(if ($null -ne $c.allocAfterOnMs) { "alloc +$(N (Sec $c.allocAfterOnMs)) s" })) | Where-Object { $_ }) -join ' · '
                if ($c.ipv4 -and $c.ipv4 -ne $r.v4) { $w += "ONT lists this laptop with $($c.ipv4), laptop has $($r.v4)" }
                if ($c.media -and $c.media -ne $M) { $w += "ONT shows this $M client on $($c.media)" }
            } else { $r.ontSees = 'not listed by the ONT'; $w += 'ONT client list does not show this adapter' }
        }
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

$CLIENT_HEADERS = @('Run ID', 'Iteration', 'MAC', 'IPv4', 'IPv6', 'Host name', 'ONT port / media', 'Media', 'Speed', 'RSSI', 'Lease remaining (s)', 'Online (s)',
    'IP allocated at', 'Allocated (s after ONT ON)', 'Derived from', 'Test laptop adapter', 'Seen by', 'Raw')
function ClientsCsv($run) {
    $sb = New-Object Text.StringBuilder
    [void]$sb.Append((CsvLine $CLIENT_HEADERS)).Append("`r`n")
    foreach ($it in $run.iterations) {
        if (-not $it.ont) { continue }
        foreach ($c in $it.ont.clients) {
            $mine = (@($it.media.Values | Where-Object { $_.mac -eq $c.mac } | ForEach-Object { $MNAME[$_.medium] }) -join ' ')
            [void]$sb.Append((CsvLine @($run.runId, $it.index, $c.mac, $c.ipv4, (@($c.ipv6) -join ' '), $c.host, $c.port, $c.media, $c.speed, $c.rssi, $c.leaseRemainSec, $c.onlineSec,
                        (FmtT $c.allocatedAt), (Sec $c.allocAfterOnMs), $c.allocHow, $mine, (@($c.sources) -join '+'), (@($c.raw) -join ' || ')))).Append("`r`n")
        }
        foreach ($p in $it.ont.ports) { [void]$sb.Append((CsvLine @($run.runId, $it.index, '', '', '', '', "$($p.label) ($($p.port))", (MediaOfPort $p.port), (Ternary $p.speedMbps "$($p.speedMbps) Mbps" ''), '', '', '', '', '', "port status: $($p.state)", '', $p.source, ''))).Append("`r`n") }
    }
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
    A "<div class='small'>T0 = ONT power-ON: $(HtmlEnc $run.t0Method).$(if ($kern.Count) { " ONT kernel start (from ONT uptime over CLI) was $((Stat3 $kern)[1]) s after T0 on average." })</div>"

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

    $withOnt = @($its | Where-Object { $_.ont })
    A '<h2>ONT view – connected clients (CLI / GUI)</h2>'
    if ($withOnt.Count -eq 0) {
        A "<div class='small'>$(Ternary ($run.ontAccess -eq 'off') 'ONT access was not enabled for this run (use -OntCli telnet|ssh and/or -OntGui).' ("No client data parsed. $(HtmlEnc ((@($its | ForEach-Object { $_.ontErrors }) | Select-Object -Unique -First 3) -join ' · ')) – check the raw outputs in the ont_raw folder and ont_profile.json."))</div>"
    } else {
        $last = $withOnt[-1]
        A "<div class='small'>Last query: iteration $($last.index)$(if ($last.ontUptimeSec) { " · ONT uptime $(N (R1 $last.ontUptimeSec)) s" }) · sources: $(HtmlEnc ((@($last.ont.clients | ForEach-Object { $_.sources }) | Select-Object -Unique) -join ', '))</div>"
        A '<table class="it"><tr><th>MAC</th><th>IPv4</th><th>IPv6</th><th>Port / media</th><th>Speed / RSSI</th><th>IP allocated</th><th>After ONT ON</th><th>Client</th></tr>'
        foreach ($c in $last.ont.clients) {
            $mine = (@($last.media.Values | Where-Object { $_.mac -eq $c.mac } | ForEach-Object { "test laptop ($($MNAME[$_.medium]))" }) -join ' ')
            A "<tr><td class='mono'>$($c.mac)</td><td>$(HtmlEnc $c.ipv4)</td><td class='mono'>$(HtmlEnc ((@($c.ipv6) | Select-Object -First 2) -join ' '))</td><td>$(HtmlEnc ((@($c.port, $c.media) | Where-Object { $_ } | Select-Object -Unique) -join ' · '))</td><td>$(HtmlEnc ((@($c.speed, $(if ($c.rssi) { "$($c.rssi) dBm" })) | Where-Object { $_ }) -join ' · '))</td><td>$(HtmlEnc (FmtT $c.allocatedAt))<div class='small'>$(HtmlEnc $c.allocHow)</div></td><td class='n'>$(N (Sec $c.allocAfterOnMs))</td><td>$(HtmlEnc ((@($c.host, $mine) | Where-Object { $_ }) -join ' · '))</td></tr>"
        }
        A '</table>'
        if (@($last.ont.ports).Count) {
            A '<table class="it"><tr><th>ONT port</th><th>Interface</th><th>State</th><th>Speed</th></tr>'
            foreach ($p in $last.ont.ports) { A "<tr><td>$(HtmlEnc $p.label)</td><td class='mono'>$(HtmlEnc $p.port)</td><td>$(HtmlEnc $p.state)</td><td class='n'>$(if ($p.speedMbps) { "$($p.speedMbps) Mbps" } else { '-' })</td></tr>" }
            A '</table>'
        }
        $agg = @{}
        foreach ($it in $withOnt) { foreach ($c in $it.ont.clients) { if (-not $agg[$c.mac]) { $agg[$c.mac] = @{ n = 0; ips = @(); ports = @(); alloc = @() } }; $a = $agg[$c.mac]; $a.n++; if ($c.ipv4 -and $a.ips -notcontains $c.ipv4) { $a.ips += $c.ipv4 }; if ($c.port -and $a.ports -notcontains $c.port) { $a.ports += $c.port }; if ($null -ne $c.allocAfterOnMs) { $a.alloc += (Sec $c.allocAfterOnMs) } } }
        if ($withOnt.Count -gt 1) {
            A "<table class='it'><tr><th>MAC (all $($withOnt.Count) queries)</th><th>Seen</th><th>IPv4 seen</th><th>Ports</th><th>Allocated after ONT ON min / avg / max (s)</th></tr>"
            foreach ($k in ($agg.Keys | Sort-Object)) { $a = $agg[$k]; $s = Stat3 $a.alloc; A "<tr><td class='mono'>$k</td><td class='n'>$($a.n)/$($withOnt.Count)</td><td>$(HtmlEnc ($a.ips -join ', '))</td><td>$(HtmlEnc ($a.ports -join ', '))</td><td class='n'>$($s[0]) / $($s[1]) / $($s[2])</td></tr>" }
            A '</table>'
        }
    }

    A '<h2>Setup and agenda</h2><table class="kv">'
    foreach ($kv in @(@('Laptop', "$($run.deviceName) · $($run.deviceModel) · $($run.os)"), @('Ethernet adapter', $run.ethDesc), @('Wi-Fi adapter', $run.wifiDesc), @('ONT', "$($run.ont.model) $($run.ont.firmware) $($run.ont.serial) · LAN IP $($run.ontIp)"),
            @('ONT power', 'External PDU / APC power script (flow chart: ON X s → cut → 2 s → ON … → final power-ON → boot-up). Not controlled by this script.'),
            @('ONT power-ON (T0)', $run.t0Method), @('ONT access', $run.ontAccess), @('Configuration', $run.configText), @('Tester', $run.tester), @('Tool', "ONT_Bootup_Test.ps1 v$ScriptVersion"))) { A "<tr><td>$($kv[0])</td><td>$(HtmlEnc $kv[1])</td></tr>" }
    A '</table><ol>'
    A '<li>Wait for the ONT power loss (Ethernet link down; Wi-Fi loss). Further cuts in the same cycle are counted.</li>'
    A '<li>From ONT power-ON: per medium, time to link-up / Wi-Fi association, IPv4 (DHCP – APIPA does not count), global IPv6 (SLAAC / DHCPv6), ONT LAN reply, Internet IPv4 / IPv6 (first ping reply) and Windows NCSI Internet.</li>'
    A "<li>$PingCount pings to $(HtmlEnc $Ipv4Target) and $PingCount to $(HtmlEnc $Ipv6Target), $PingIntervalMs ms gap, from each medium's own address (all in parallel).</li>"
    A '<li>ONT view over Telnet / SSH and web GUI (if enabled): connected clients per port / band, speed, client IP and allocation time; raw outputs kept in ont_raw.</li>'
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
    [IO.File]::WriteAllText("$($base)_ONT_clients.csv", (ClientsCsv $run), $bom)
    [IO.File]::WriteAllText("$base.html", (ReportHtml $run), $plain)
    [IO.File]::WriteAllText("$base.json", ($run | ConvertTo-Json -Depth 9), $plain)
    if ($logText) { [IO.File]::WriteAllText("$base.log", $logText, $plain) }
    $pdf = ''
    if (-not $NoPdf) { if (Write-Pdf "$base.html" "$base.pdf") { $pdf = "$base.pdf" } }
    [pscustomobject]@{ base = $base; pdf = $pdf }
}

# ===================================================================================== demo (sample report, nothing is touched)
$DEMO_CLI = @'
### cat /proc/uptime
{UPTIME} 151.20
### date +%s
{EPOCH}
### cat /proc/net/arp
IP address       HW type     Flags       HW address            Mask     Device
192.168.1.23     0x1         0x2         3c:22:fb:aa:bb:01     *        br0
192.168.1.20     0x1         0x2         3c:22:fb:aa:bb:02     *        br0
192.168.1.31     0x1         0x2         a8:6b:ad:10:20:30     *        br0
### cat /tmp/dhcp.leases /var/dhcp.leases /var/lib/misc/dnsmasq.leases /tmp/dnsmasq.leases 2>/dev/null
{EXP1} 3c:22:fb:aa:bb:01 192.168.1.23 DEMO-LAPTOP 01:3c:22:fb:aa:bb:01
{EXP2} 3c:22:fb:aa:bb:02 192.168.1.20 DEMO-LAPTOP 01:3c:22:fb:aa:bb:02
{EXP3} a8:6b:ad:10:20:30 192.168.1.31 Galaxy-S23 *
### brctl showmacs br0 2>/dev/null
port no mac addr                is local?       ageing timer
  2     3c:22:fb:aa:bb:01       no                 0.42
  5     3c:22:fb:aa:bb:02       no                 0.10
  6     a8:6b:ad:10:20:30       no                 3.81
### brctl showstp br0
eth0 (2)
wl0 (5)
wl1 (6)
### PORT helper
PORT eth0 speed=1000 state=up
PORT eth1 speed=-1 state=down
PORT eth2 speed=-1 state=down
PORT eth3 speed=-1 state=down
PORT wl0 speed= state=up
PORT wl1 speed= state=up
### for w in wl0 wl1 wl0.1 wl1.1; do ...
== wl0
assoclist 3c:22:fb:aa:bb:02
== wl1
assoclist a8:6b:ad:10:20:30
'@

function Demo-Run {
    $rnd = New-Object Random 11
    $script:Med = @{ ETH = @{ name = 'Ethernet'; mac = '3c:22:fb:aa:bb:01'; ifIndex = 7 }; WIFI = @{ name = 'Wi-Fi'; mac = '3c:22:fb:aa:bb:02'; ifIndex = 12 } }
    $script:OntAddr = '192.168.1.1'
    $prof = ($DEFAULT_PROFILE | ConvertFrom-Json).profiles.'generic-linux'
    $t = (NowMs) - 3600000
    $its = @()
    for ($i = 1; $i -le 10; $i++) {
        $it = New-Iteration $i
        $it.lossAt = $t; $it.cuts = @($t, ($t + 9000)); $it.lastCutAt = $t + 9000; $it.t0 = $t + 11000 + 4000; $it.markerAt = $it.t0; $it.t0Source = 'marker file from the power script (exact)'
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
        # ONT view – parsed by the real parser from a typical busybox CLI capture
        $q = $t0 + 215000; $up = [math]::Round(($q - $t0 - 9000) / 1000.0, 2); $ep = [long]($q / 1000)
        $txt = $DEMO_CLI.Replace('{UPTIME}', $up.ToString($INV)).Replace('{EPOCH}', "$ep").Replace('{EXP1}', "$([long](($e.v4At)/1000) + 86400)").Replace('{EXP2}', "$([long](($w.v4At)/1000) + 86400)").Replace('{EXP3}', "$([long](($t0 + 71000)/1000) + 86400)")
        if ($i -eq 4) { $txt = $txt -replace '(?m)^.*3c:22:fb:aa:bb:02.*$\r?\n?', '' }
        $v = Parse-OntText $txt 'TELNET' '192.168.1.1' $prof.portMap $q
        $it.ont = Merge-OntViews @($v) 86400 $t0; $it.ontBootAt = $it.ont.ontBootAt; $it.ontUptimeSec = $it.ont.uptimeSec
        $it.timeline = @([pscustomobject]@{ t = $it.lossAt; event = 'ONT power loss – Ethernet link down' }, [pscustomobject]@{ t = $it.lastCutAt; event = 'power cut #2' }, [pscustomobject]@{ t = $e.upAt; event = 'Ethernet link up 1000 Mbps' }, [pscustomobject]@{ t = $e.v4At; event = 'Ethernet IPv4 192.168.1.23' })
        Evaluate $it
        $it.endedAt = $t0 + 230000; $its += $it
        $t = $t0 + 330000
    }
    [pscustomobject][ordered]@{
        runId = 'BOOT-DEMO-' + (Get-Date).ToString('yyyyMMdd-HHmm'); deviceName = 'DEMO-LAPTOP'; deviceModel = 'Dell Latitude 5440 (demo)'; os = 'Windows 11 Pro 23H2 (build 22631)'
        ethDesc = 'Ethernet · Intel(R) Ethernet Connection I219-LM · 3c:22:fb:aa:bb:01'; wifiDesc = 'Wi-Fi · Intel(R) Wi-Fi 6E AX211 160MHz · 3c:22:fb:aa:bb:02'; ontIp = '192.168.1.1'
        ont = [ordered]@{ model = $(Ternary $OntModel $OntModel 'gnx46 (demo)'); firmware = $(Ternary $OntFirmware $OntFirmware 'demo-fw'); serial = $OntSerial }
        ontAccess = 'Telnet (profile generic-linux)'; tester = 'Pritam'; startedAt = $its[0].lossAt - 5000; endedAt = $its[-1].endedAt; stoppedReason = 'Completed'
        t0Method = 'marker file written by the power script at the final power-ON (exact)'; configText = (ConfigText); iterations = $its
    }
}

function ConfigText {
    "$(Ternary $Iterations $Iterations '?') boot-ups · boot timeout $BootTimeoutSec s · off gap $OffGapSec s · settle $SettleSec s · ping $PingCount × v4 $Ipv4Target + v6 $Ipv6Target, gap $PingIntervalMs ms, timeout $PingTimeoutMs ms$(if ($PacketSize) { ", $PacketSize B" })$(Ternary $Ipv6Optional ' · IPv6 optional' '')$(Ternary $WifiKick ' · Wi-Fi kick' '')"
}

# ===================================================================================== main
if ($Demo) {
    if (-not $Iterations) { $Iterations = 10 }
    Say 'DEMO – synthetic 10-boot run (nothing is touched)' 'Cyan'
    $run = Demo-Run
    $o = Save-Outputs $run (Join-Path $OutDir ('DEMO_' + $run.runId)) "demo log`n"
    Say "Saved: $($o.base).csv / _ONT_clients.csv / .html$(if ($o.pdf) { ' / .pdf' })" 'Green'
    return
}

if (-not $IsWin) { throw 'This script runs on Windows (use -Demo elsewhere).' }
$principal = New-Object Security.Principal.WindowsPrincipal([Security.Principal.WindowsIdentity]::GetCurrent())
if (-not $principal.IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)) { Say 'Note: not running as Administrator – Windows event-log root causes may be incomplete (use Run_Test4.bat).' 'Yellow' }
function Ask([string]$q, $def) { $a = Read-Host "$q [$def]"; if ([string]::IsNullOrWhiteSpace($a)) { $def } else { $a.Trim() } }
function AskSecret([string]$q) { $s = Read-Host $q -AsSecureString; [Runtime.InteropServices.Marshal]::PtrToStringAuto([Runtime.InteropServices.Marshal]::SecureStringToBSTR($s)) }

Say '=== Test Case 4 – ONT boot-up cycle (Windows) ===' 'Cyan'
Say 'The ONT power cycles come from your PDU power script – this window only watches and measures.' 'DarkGray'
while ($Iterations -le 0) {
    $a = Read-Host 'How many ONT boot-ups (iterations) should be captured?'
    [int]$n = 0; if ([int]::TryParse(($a + '').Trim(), [ref]$n) -and $n -gt 0) { $Iterations = $n } else { Say '  please type a number greater than 0' 'Yellow' }
}
$interactive = ($PSBoundParameters.Keys | Where-Object { $_ -ne 'Iterations' }).Count -eq 0 -and [Environment]::UserInteractive

Find-Adapters
if ($script:Med.Count -eq 0) { throw 'No Ethernet or Wi-Fi adapter found (use -EthAdapter / -WifiAdapter).' }
foreach ($m in $MEDIA) { if ($script:Med.ContainsKey($m)) { $st = MediaState $m; Say ("  {0,-8}: {1} · {2} · {3}" -f $MNAME[$m], $script:Med[$m].name, $script:Med[$m].desc, $(if ($st.up) { "up · $($st.v4) gw $($st.gw4)" } else { 'DOWN' })) } }
if (-not $OntIp) { foreach ($m in $MEDIA) { if (-not $OntIp -and $script:Med.ContainsKey($m)) { $OntIp = (MediaState $m).gw4 } } }
if (-not $OntIp) { $OntIp = '192.168.1.1' }

if ($interactive) {
    $OntIp = Ask 'ONT LAN IP' $OntIp
    $Ipv6Optional = ((Ask 'Is IPv6 mandatory? y/n' 'y') -match '^[nN]')
    $mk = Ask 'Power-ON marker file written by the power script (Enter = none)' ''
    if ($mk) { $PowerOnMarker = $mk }
    $OntModel = Ask 'ONT model' $OntModel; $OntFirmware = Ask 'ONT firmware' $OntFirmware; $OntSerial = Ask 'ONT serial (optional)' $OntSerial
    $OntCli = (Ask 'ONT CLI auto-login: none / telnet / ssh' 'telnet').ToLower(); if ($OntCli -notin @('none', 'telnet', 'ssh')) { $OntCli = 'none' }
    $OntGui = [switch]((Ask 'ONT web GUI auto-login y/n' 'y') -match '^[yY]')
    if ($OntGui) { $GuiScheme = (Ask 'GUI http / https' $GuiScheme).ToLower() }
    $Tester = Ask 'Tester' $Tester
}
$script:OntAddr = $OntIp
if ($OntCli -ne 'none' -or $OntGui) {
    if (-not $OntUser) { $OntUser = Read-Host 'ONT login user' }
    if (-not $OntPassword) { $OntPassword = AskSecret 'ONT login password (hidden)' }
    $script:GuiUserEff = Ternary $GuiUser $GuiUser $OntUser
    $script:GuiPassEff = Ternary $GuiPassword $GuiPassword $OntPassword
    if (-not (Test-Path -LiteralPath $ProfileFile)) { try { [IO.File]::WriteAllText($ProfileFile, $DEFAULT_PROFILE, (New-Object Text.UTF8Encoding $false)); Say "  created $ProfileFile (edit commands / GUI pages for your ONT)" 'DarkCyan' } catch { } }
    $script:Prof = Load-OntProfile
}
$script:WifiProfile = ''
if ($script:Med.ContainsKey('WIFI')) {
    $w0 = Get-WlanInfo $script:Med['WIFI'].name; $script:WifiProfile = $w0.profile
    if ($w0.profile) { $pf = (netsh wlan show profile name="$($w0.profile)" 2>$null) -join "`n"; if ($pf -and $pf -notmatch '(?im)Connection mode\s*:\s*Connect automatically') { Say "WARNING: Wi-Fi profile '$($w0.profile)' is not 'Connect automatically' – Wi-Fi will not come back after the boot." 'Yellow' } }
}

$cs = $null; $os = $null
try { $cs = Get-CimInstance Win32_ComputerSystem; $os = Get-CimInstance Win32_OperatingSystem } catch { }
$runId = 'BOOT-' + (Get-Date).ToString('yyyyMMdd-HHmmss')
$accessText = (@($(if ($OntCli -ne 'none') { "$($OntCli.ToUpper()) ${OntUser}@${OntIp}" }), $(if ($OntGui) { "web GUI ${GuiScheme}://${OntIp}" })) | Where-Object { $_ }) -join ' + '
if ($accessText -and $script:Prof) { $accessText += " (profile $($script:Prof.name))" }
$run = [pscustomobject][ordered]@{
    runId = $runId; deviceName = $DeviceName; deviceModel = $(if ($cs) { "$($cs.Manufacturer) $($cs.Model)".Trim() } else { 'Windows PC' })
    os = $(if ($os) { "$($os.Caption) $((Get-ItemProperty 'HKLM:\SOFTWARE\Microsoft\Windows NT\CurrentVersion' -ErrorAction SilentlyContinue).DisplayVersion) (build $($os.BuildNumber))" } else { 'Windows' })
    ethDesc = $(if ($script:Med.ContainsKey('ETH')) { "$($script:Med.ETH.name) · $($script:Med.ETH.desc) · $($script:Med.ETH.mac)" } else { 'not used' })
    wifiDesc = $(if ($script:Med.ContainsKey('WIFI')) { "$($script:Med.WIFI.name) · $($script:Med.WIFI.desc) · $($script:Med.WIFI.mac)" } else { 'not used' })
    ontIp = $OntIp; ont = [ordered]@{ model = $OntModel; firmware = $OntFirmware; serial = $OntSerial }
    ontAccess = $(Ternary $accessText $accessText 'off'); tester = $Tester; startedAt = (NowMs); endedAt = 0; stoppedReason = ''
    t0Method = $(Ternary $PowerOnMarker "marker file $PowerOnMarker written by the power script at the final power-ON (exact); fallback: last power cut seen + $OffGapSec s" "last power cut seen by the laptop + $OffGapSec s (estimate – add -PowerOnMarker for the exact time)")
    configText = (ConfigText); iterations = @()
}
$dir = Join-Path $OutDir ("{0}_{1}" -f ($DeviceName -replace '[^A-Za-z0-9]+', '-'), $runId)
$rawDir = Join-Path $dir 'ont_raw'
New-Item -ItemType Directory -Force -Path $rawDir | Out-Null
foreach ($l in @('Microsoft-Windows-Dhcp-Client/Operational', 'Microsoft-Windows-Dhcpv6-Client/Operational')) { try { & wevtutil sl $l /e:true 2>$null | Out-Null } catch { } }

Say ''
Say "=== Test Case 4 · $runId · $Iterations boot-up(s) ===" 'Cyan'
Say "ONT    : $OntIp $OntModel $OntFirmware · access: $($run.ontAccess)"
Say "T0     : $($run.t0Method)"
Say "Config : $($run.configText)"
Say "Output : $dir"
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
        }
        if ($next) { $it.aborted = 'ONT lost again before the test finished'; $pending = $next }
        else {
            Pause-Ms ($SettleSec * 1000)
            Run-Pings $it
            try { Query-Ont $it $rawDir } catch { $it.ontErrors += $_.Exception.Message }
        }
        Evaluate $it
        if (@($it.media.Values | Where-Object { -not $_.passed }).Count) {
            Pause-Ms 1500
            $evs = Get-LowerEvents ($it.lossAt - 500) (NowMs)
            foreach ($r in @($it.media.Values | Where-Object { -not $_.passed })) { $d = Decode-Lower $evs $r.failStage $r.medium $r.adapter; $r.logCause = $d.cause; $r.logLines = @($d.lines) }
        }
        $it.endedAt = NowMs
        [void]$its.Add($it)
        Say ("      cuts {0} · T0 {1} ({2}){3}" -f $it.cuts.Count, (FmtT $it.t0), $(Ternary $it.markerAt 'marker' 'estimate'), $(if ($it.ontBootAt) { " · ONT kernel +$(N (Sec (Rel $it.ontBootAt $it.t0))) s" })) 'DarkGray'
        foreach ($r in $it.media.Values) {
            $t0 = $it.t0
            $s = "link $(N (Sec (Rel $r.upAt $t0)))s · v4 $(N (Sec (Rel $r.v4At $t0)))s · v6 $(N (Sec (Rel $r.v6At $t0)))s · inet4 $(N (Sec (Rel $r.inet4At $t0)))s · inet6 $(N (Sec (Rel $r.inet6At $t0)))s" +
                 $(if ($r.ping4) { " · ping4 $($r.ping4.received)/$($r.ping4.sent) $(N $r.ping4.avgMs)ms" }) + $(if ($r.ping6) { " · ping6 $($r.ping6.received)/$($r.ping6.sent) $(N $r.ping6.avgMs)ms" })
            if ($r.passed) { Say ("      {0,-8} {1} → PASS" -f $MNAME[$r.medium], $s) 'Green' }
            else { Say ("      {0,-8} {1} → FAIL {2}: {3}" -f $MNAME[$r.medium], $s, $STAGE[$r.failStage], $r.reason) 'Red'; if ($r.logCause) { Say "               lower layer: $($r.logCause)" 'Yellow' } }
            if (@($r.warnings).Count) { Say "               ⚠ $(@($r.warnings) -join '; ')" 'Yellow' }
        }
        if ($it.ont) { Say ("      ONT: {0} client(s) · {1}" -f @($it.ont.clients).Count, ((@($it.ont.clients | ForEach-Object { "$($_.ipv4) $($_.port)".Trim() }) | Select-Object -First 6) -join ' | ')) 'DarkCyan' }
        foreach ($e in $it.ontErrors) { Say "      ONT access: $e" 'Yellow' }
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
    if (-not $run.stoppedReason) { $run.stoppedReason = 'Stopped by user (Ctrl+C)' }
    $run.endedAt = NowMs
    $run.iterations = @($its)
    $lines = @(Get-LowerEvents ($run.startedAt - 1000) (NowMs) | ForEach-Object { $_.line })
    $logText = "# Lower-layer events – $runId – $($run.deviceName)`r`n# Logs: $($LOWER_LOGS -join ', ')`r`n" + ($lines -join "`r`n") + "`r`n"
    $o = Save-Outputs $run $dir $logText
    Remove-Item (Join-Path $dir 'progress.csv') -ErrorAction SilentlyContinue
    Say ''
    $okN = @($its | Where-Object { $_.passed }).Count
    Say "=== Result: $($its.Count) boot-ups · $okN all-media PASS · $($its.Count - $okN) with failures ===" $(Ternary ($its.Count -eq $okN) 'Green' 'Yellow')
    foreach ($m in $MEDIA) {
        if (-not $script:Med.ContainsKey($m)) { continue }
        $parts = foreach ($k in $KPIS.Keys) { $c = KpiCount @($its) $m $k; "$k $($c.pass)/$($c.pass + $c.fail)" }
        Say "  $($MNAME[$m]): $($parts -join ' · ')"
    }
    Say "  Files: $($o.base).csv / _ONT_clients.csv / .html$(if ($o.pdf) { ' / .pdf' }) / .log · raw ONT outputs in ont_raw\" 'Green'
    if ($o.pdf -and [Environment]::UserInteractive) { try { Invoke-Item $o.pdf } catch { } }
}
