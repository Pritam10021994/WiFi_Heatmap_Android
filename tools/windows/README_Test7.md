# Test 7 — Wi-Fi Security Validation (Windows)

A **defensive QA check** of the lab ONT's Wi-Fi security. It is **not** a password cracker: it never
searches for an unknown key. It runs only against the one SSID you name, and it verifies the ONT
behaves correctly when it is given wrong keys.

## What it checks

1. **Encryption mode** of the SSID from the radio — WPA2 / WPA3 / mixed / WPA / WEP / open — and the
   PMF (802.11w) state (inferred on Windows, which does not expose it directly).
2. **Wrong-password rejection.** A defined list of deliberately-wrong passwords is tried; each one must
   be *rejected* with the correct signature (4-way-handshake / SAE failure vs association reject).
   A wrong password that *connects* is a **critical** failure.
3. **Control.** The one known-good password you type must connect — this proves the setup works.
4. **Anti-brute-force.** Whether the ONT rate-limits / locks out after repeated failed attempts.

It then prints a **PASS / FAIL / WARN** verdict and writes an HTML report + `run.json`.

## Run it

Double-click **`Run_WiFi_Security_Test.bat`** (it elevates to Administrator — adding/removing WLAN
profiles and connecting needs admin). It will ask for:

- the **lab SSID** (exact Wi-Fi name), and
- the **known-good control password** (typed hidden; press Enter or type `-` to skip the control).

Or from an elevated PowerShell:

```powershell
.\WiFi_Security_Test.ps1 -Ssid "QA_LAB_ONT_5G"
.\WiFi_Security_Test.ps1 -Ssid "QA_LAB_ONT_5G" -RequirePmf -AttemptTimeoutSec 30
.\WiFi_Security_Test.ps1 -Demo        # sample report, touches no Wi-Fi
```

Key options: `-WrongPasswords a,b,c` (override the decoy list), `-Bssid` (lock to one AP),
`-ControlPassword` (pass it non-interactively; `-` skips), `-GapSeconds`, `-Adapter`, `-OutDir`, `-NoHtml`.

## Safety / privacy

- **Pinned to one SSID.** With no SSID it refuses to run — it never iterates passwords against a
  network it was not told to test.
- **The control password is never stored.** It lives only in memory for the run. The temporary WLAN
  profile (which holds the passphrase) is deleted immediately after each attempt, and the `run.json`
  and HTML report contain only labels and signatures — never a password.
- Run it only against a network you are authorised to test (your QA lab ONT).

## Notes

- **WPA3-SAE-only SSIDs:** Windows 10 may not accept a WPA3-SAE profile. If the control fails to
  connect on a WPA3-only SSID, use Windows 11 or a WPA2/mixed SSID for the control leg. Wrong-password
  rejection still works because a bad key is refused before the association completes.
- Shares the same PASS/FAIL logic as the Android app's **Test 7** (`protocol/WifiSecurity.kt`).
