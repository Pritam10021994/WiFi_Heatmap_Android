<#
  Keeps one Wireshark dumpcap capture running on ONE adapter until a stop file appears.
  Started hidden by Pcap_Tools.ps1 (Start-PacketCapture) - you never run this yourself.

  Why a supervisor: Test 3 disables the Wi-Fi adapter every iteration and the ONT power cut takes the
  Ethernet link down in Test 4. dumpcap exits when its adapter disappears, so this loop restarts it
  (every 250 ms while the adapter is gone) as a new segment file. Nothing on the ONT is touched.
#>
param(
    [Parameter(Mandatory = $true)][string]$Dumpcap,
    [Parameter(Mandatory = $true)][string]$Iface,        # \Device\NPF_{GUID}
    [Parameter(Mandatory = $true)][string]$Prefix,       # ...\pcap\ETH  -> ETH_s001_00001_<time>.pcapng
    [Parameter(Mandatory = $true)][string]$StopFile,
    [int]$SnapLen = 1024,
    [int]$FileSizeMB = 200
)
$ErrorActionPreference = 'Continue'
$log = "$Prefix`_capture_log.txt"
function L([string]$s) { try { Add-Content -LiteralPath $log -Value ("{0}  {1}" -f (Get-Date).ToString('yyyy-MM-dd HH:mm:ss.fff'), $s) } catch { } }
L "supervisor start pid=$PID iface=$Iface snaplen=$SnapLen"

$seg = 0; $failStreak = 0; $p = $null
$err = "$Prefix`_dumpcap_err.txt"
while (-not (Test-Path -LiteralPath $StopFile)) {
    $seg++
    $file = '{0}_s{1:000}.pcapng' -f $Prefix, $seg
    $args = @('-i', "`"$Iface`"", '-w', "`"$file`"", '-b', "filesize:$($FileSizeMB * 1024)", '-q', '-n')
    if ($SnapLen -gt 0) { $args += @('-s', "$SnapLen") }
    $started = Get-Date
    try { $p = Start-Process -FilePath $Dumpcap -ArgumentList $args -NoNewWindow -PassThru -RedirectStandardError $err }
    catch { L "cannot start dumpcap: $($_.Exception.Message)"; Start-Sleep -Seconds 2; continue }
    while (-not $p.HasExited -and -not (Test-Path -LiteralPath $StopFile)) { [void]$p.WaitForExit(250) }
    if (-not $p.HasExited) {
        # stop requested: dumpcap flushes about every 0.5 s, give it a moment before ending it
        Start-Sleep -Milliseconds 1200
        try { $p.Kill(); [void]$p.WaitForExit(3000) } catch { }
        L "segment $seg stopped by test end (ran $([int]((Get-Date) - $started).TotalSeconds) s)"
        break
    }
    $ran = ((Get-Date) - $started).TotalSeconds
    if ($ran -lt 2) {
        $seg--                              # adapter not there yet (disabled / link down) - retry, same segment number
        $failStreak++
        if ($failStreak -eq 1) { $e = ''; try { $e = (Get-Content -LiteralPath $err -Raw -ErrorAction SilentlyContinue).Trim() } catch { }; L "dumpcap could not open the adapter (exit $($p.ExitCode)) - retrying every 250 ms. $e" }
        Start-Sleep -Milliseconds 250
    } else {
        if ($failStreak -gt 0) { L "capture had resumed after the adapter came back" }
        L "segment $seg ended after $([int]$ran) s (exit $($p.ExitCode): adapter disabled / link lost) - restarting"
        $failStreak = 0
    }
    if ($failStreak -gt 0 -and $ran -lt 2 -and ($failStreak % 240) -eq 0) { L "adapter still unavailable after $([int]($failStreak / 4)) s" }
}
L 'supervisor end'
