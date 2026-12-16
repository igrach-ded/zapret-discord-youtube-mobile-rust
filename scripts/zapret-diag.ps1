# Zapret diagnostics — one command, no args, prints a combined log + path at the end.
# Usage:  .\zapret-diag.ps1
$ErrorActionPreference = 'SilentlyContinue'

# ---- find adb (prefer user's platform-tools, fall back to PATH) ----
$ADB = "C:\Users\user\Downloads\platform-tools\adb.exe"
if (-not (Test-Path $ADB)) { $ADB = "adb" }
if (-not (Test-Path $ADB) -and $ADB -eq "adb") {
  Write-Warning "adb not found at default path; is adb on PATH?"
}

$pkg  = 'ru.flowseal.zapret_mobile'
$cache = "/data/user/0/$pkg/cache"

$ts = Get-Date -Format 'yyyyMMdd-HHmmss'
$scriptDir = if ($PSScriptRoot) { $PSScriptRoot } else { (Get-Location).Path }
$out = Join-Path $scriptDir "zapret-diag-$ts.log"
$sep = "=" * 70

function W($line = "") {
  Add-Content $out $line
  Write-Host $line
}

W "Zapret diagnostics — $(Get-Date -Format 'yyyy-MM-dd HH:mm:ss')"
W $sep

W ""
W "--- adb devices ---"
& $ADB devices | ForEach-Object { W $_ }
$dev = (& $ADB devices | Select-String "\tdevice$").Line
if (-not $dev) {
  W ""
  W "NO DEVICE READY. Check: USB cable, adb driver, authorization prompt on the phone."
  W "Log saved to: $out"
  exit 1
}
W "Device: $dev"

W ""
W "--- installed package ---"
& $ADB shell pm list packages $pkg | ForEach-Object { W $_ }
W ""
W "--- package path ---"
& $ADB shell pm path $pkg | ForEach-Object { W $_ }

W ""
W "--- Private DNS settings ---"
W "private_dns_mode   = $(& $ADB shell settings get global private_dns_mode)"
W "private_dns_server = $(& $ADB shell settings get global private_dns_server)"

W ""
W "--- nslookup www.youtube.com ---"
& $ADB shell nslookup www.youtube.com | ForEach-Object { W $_ }

W ""
W "--- nslookup s.youtube.com ---"
& $ADB shell nslookup s.youtube.com | ForEach-Object { W $_ }

W ""
W "--- bypass logcat (ZapretVpnService / Engine / HevTunnel / MainActivity) ---"
W "(last 120 lines)"
$logcat = & $ADB logcat -v time -d -t 120 -s ZapretVpnService Engine HevTunnel MainActivity
if (-not $logcat) { W "(logcat returned nothing — bypass may not have started, or log buffer empty)" }
else { $logcat | ForEach-Object { W $_ } }

W ""
W "--- cache/ contents (run-as) ---"
$ls = & $ADB shell run-as $pkg ls -la "$cache"
if ($LASTEXITCODE -eq 0) { $ls | ForEach-Object { W $_ } } else { W "run-as unavailable or failed (debug build required)." }

W ""
W "--- engine.log (run-as) ---"
$engine = & $ADB shell run-as $pkg cat "$cache/engine.log"
if ($LASTEXITCODE -eq 0) { $engine | ForEach-Object { W $_ } } else { W "run-as failed — engine.log not dumped. Use logcat fallback above." }

W ""
W "--- hev.log ---"
$hev = & $ADB shell run-as $pkg cat "$cache/hev.log"
if ($LASTEXITCODE -eq 0) {
  # keep tail short so the file stays readable
  $hev | Select-Object -Last 80 | ForEach-Object { W $_ }
} else { W "run-as failed — hev.log not dumped." }

W ""
W $sep
W "Done. Full log saved to:"
W $out
W ""
W "Next: in the app, stop the bypass (if running), then start it again."
W "Then re-run:  .\\zapret-diag.ps1"
