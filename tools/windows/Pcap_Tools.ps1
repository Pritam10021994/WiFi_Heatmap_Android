# Pcap_Tools.ps1 - Wireshark (dumpcap / tshark) helpers shared by Test 3 and Test 4. Dot-source it:  . "$PSScriptRoot\Pcap_Tools.ps1"
# Needs Wireshark 3.6+ with Npcap on the laptop (https://www.wireshark.org - tick "Install Npcap").
# Only captures what the laptop itself sends / receives. Nothing on the ONT is touched.

$PCAP_TOOLS_VERSION = '1.0.0'

function Find-Wireshark {
    $dirs = @()
    foreach ($k in @('HKLM:\SOFTWARE\Microsoft\Windows\CurrentVersion\App Paths\Wireshark.exe', 'HKLM:\SOFTWARE\WOW6432Node\Microsoft\Windows\CurrentVersion\App Paths\Wireshark.exe')) {
        try { $v = (Get-ItemProperty -Path $k -ErrorAction Stop).'(default)'; if ($v) { $dirs += (Split-Path ($v.Trim('"'))) } } catch { }
    }
    foreach ($b in @($env:ProgramFiles, ${env:ProgramFiles(x86)}, $env:ProgramW6432)) { if ($b) { $dirs += (Join-Path $b 'Wireshark') } }
    foreach ($d in ($dirs | Select-Object -Unique)) {
        $dc = Join-Path $d 'dumpcap.exe'
        if (Test-Path -LiteralPath $dc) {
            return [pscustomobject]@{ Dir = $d; Dumpcap = $dc; Tshark = (Join-Path $d 'tshark.exe'); Editcap = (Join-Path $d 'editcap.exe'); Mergecap = (Join-Path $d 'mergecap.exe'); Capinfos = (Join-Path $d 'capinfos.exe') }
        }
    }
    $t = Get-Command tshark -ErrorAction SilentlyContinue      # PATH (also Linux / macOS for offline analysis)
    if ($t) {
        $d = Split-Path $t.Source
        function W([string]$n) { $c = Get-Command $n -ErrorAction SilentlyContinue; if ($c) { $c.Source } else { Join-Path $d $n } }
        return [pscustomobject]@{ Dir = $d; Dumpcap = (W 'dumpcap'); Tshark = $t.Source; Editcap = (W 'editcap'); Mergecap = (W 'mergecap'); Capinfos = (W 'capinfos') }
    }
    $null
}

<#
  Starts one hidden supervisor per adapter.  $Adapters = @{ ETH = <Get-NetAdapter object or @{InterfaceGuid=..;Name=..}>; WIFI = ... }
  Returns a handle for Stop-PacketCapture, or $null when Wireshark / Npcap is missing.
#>
function Start-PacketCapture([hashtable]$Adapters, [string]$OutDir, [int]$SnapLen = 1024) {
    $ws = Find-Wireshark
    if (-not $ws -or -not (Test-Path -LiteralPath $ws.Dumpcap)) { return $null }
    $pdir = Join-Path $OutDir 'pcap'
    New-Item -ItemType Directory -Force -Path $pdir | Out-Null
    $stop = Join-Path $pdir '.stop'
    Remove-Item -LiteralPath $stop -ErrorAction SilentlyContinue
    $sup = Join-Path $PSScriptRoot 'Pcap_Supervisor.ps1'
    if (-not (Test-Path -LiteralPath $sup)) { throw "Pcap_Supervisor.ps1 is missing next to $($MyInvocation.ScriptName)" }
    $h = [pscustomobject]@{ Dir = $pdir; StopFile = $stop; Procs = @(); Media = @{}; Wireshark = $ws; StartedAt = [DateTimeOffset]::Now.ToUnixTimeMilliseconds(); SnapLen = $SnapLen }
    foreach ($m in $Adapters.Keys) {
        $a = $Adapters[$m]
        $guid = [string]$a.InterfaceGuid; if (-not $guid) { $guid = [string]$a.guid }
        if (-not $guid) { continue }
        if ($guid -notmatch '^\{') { $guid = "{$guid}" }
        $iface = "\Device\NPF_$guid"
        $prefix = Join-Path $pdir $m
        $argList = @('-NoProfile', '-ExecutionPolicy', 'Bypass', '-WindowStyle', 'Hidden', '-File', "`"$sup`"",
            '-Dumpcap', "`"$($ws.Dumpcap)`"", '-Iface', "`"$iface`"", '-Prefix', "`"$prefix`"", '-StopFile', "`"$stop`"", '-SnapLen', "$SnapLen")
        $p = Start-Process -FilePath 'powershell.exe' -ArgumentList $argList -WindowStyle Hidden -PassThru
        $h.Procs += $p
        $h.Media[$m] = [pscustomobject]@{ Iface = $iface; Prefix = $prefix; Name = [string]$a.Name }
    }
    # did dumpcap really start? (Npcap missing / no admin -> it fails at once)
    Start-Sleep -Milliseconds 2500
    $h | Add-Member -NotePropertyName Ok -NotePropertyValue (@(Get-ChildItem -LiteralPath $pdir -Filter '*.pcapng' -ErrorAction SilentlyContinue).Count -gt 0)
    $h
}

function Stop-PacketCapture($h) {
    if (-not $h) { return }
    try { New-Item -ItemType File -Force -Path $h.StopFile | Out-Null } catch { }
    foreach ($p in $h.Procs) { try { [void]$p.WaitForExit(8000) } catch { } }
    foreach ($p in $h.Procs) { try { if (-not $p.HasExited) { $p.Kill() } } catch { } }
    Get-Process dumpcap -ErrorAction SilentlyContinue | Where-Object { $_.Path -eq $h.Wireshark.Dumpcap -and $_.StartTime -ge [DateTimeOffset]::FromUnixTimeMilliseconds($h.StartedAt).LocalDateTime.AddSeconds(-5) } |
        ForEach-Object { try { $_.Kill() } catch { } }
    Remove-Item -LiteralPath $h.StopFile -ErrorAction SilentlyContinue
}

function PcapSummaryText($h) {
    if (-not $h) { return '' }
    $f = @(Get-ChildItem -LiteralPath $h.Dir -Filter '*.pcapng' -ErrorAction SilentlyContinue)
    '{0} file(s), {1:N1} MB in {2}' -f $f.Count, (($f | Measure-Object Length -Sum).Sum / 1MB), $h.Dir
}

<# Runs PCAP_RootCause.ps1 on a finished run folder (the one holding the test's .json and pcap\). Returns the report paths or $null. #>
function Invoke-PcapAnalysis([string]$RunDir, [switch]$All) {
    $an = Join-Path $PSScriptRoot 'PCAP_RootCause.ps1'
    if (-not (Test-Path -LiteralPath $an)) { return $null }
    try { & $an -RunDir $RunDir -All:$All -NoOpen } catch { Write-Host "Packet analysis failed: $($_.Exception.Message)" -ForegroundColor Red; $null }
}
