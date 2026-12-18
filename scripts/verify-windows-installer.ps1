# Native offline acceptance. Run as an interactive, disposable Windows x64 user.
[CmdletBinding()]
param(
    [Parameter(Mandatory)][string]$Installer,
    [Parameter(Mandatory)][ValidatePattern('^[a-fA-F0-9]{64}$')][string]$ExpectedSHA256,
    [switch]$RequireSignature
)
$ErrorActionPreference = 'Stop'
$exe = (Resolve-Path -LiteralPath $Installer).Path
if ((Get-FileHash -LiteralPath $exe -Algorithm SHA256).Hash -ne $ExpectedSHA256) {
    throw 'Package digest mismatch.'
}
if ($RequireSignature -and (Get-AuthenticodeSignature -LiteralPath $exe).Status -ne 'Valid') {
    throw 'Package signature is not valid.'
}
if (-not [Environment]::Is64BitOperatingSystem -or -not [Environment]::UserInteractive) {
    throw 'Use a Windows x64 desktop session.'
}
$base = Join-Path $env:LOCALAPPDATA 'Databuddy\Desktop'
$profileDir = Join-Path $env:APPDATA 'Databuddy\local-agent'
$runKey = 'HKCU:\Software\Microsoft\Windows\CurrentVersion\Run'
function Test-DesktopLogin {
    $values = Get-ItemProperty -LiteralPath $runKey -ErrorAction SilentlyContinue
    return [bool]$values.'Databuddy Assistant'
}
if ((Test-Path -LiteralPath $base) -or (Test-Path -LiteralPath $profileDir) -or (Test-DesktopLogin)) {
    throw 'Existing user state detected. Run only under a clean, disposable test account.'
}
$before = [Environment]::GetEnvironmentVariable('Path','User')
$paths = 'python\python.exe','chromium\chrome.exe','python\Lib\site-packages\playwright\driver\node.exe','runtime.pyz','local-agent.exe','Databuddy-Assistant.exe'
foreach ($iteration in 1,2) {
    $p = Start-Process -FilePath $exe -ArgumentList '/S' -Wait -PassThru
    if ($p.ExitCode -ne 0) { throw "Setup failed at iteration $iteration with exit $($p.ExitCode)" }
    foreach ($rel in $paths) {
        if (-not (Test-Path -LiteralPath (Join-Path "$base\app" $rel) -PathType Leaf)) { throw "Missing $rel" }
    }
    $index = Get-Content -Raw -LiteralPath "$base\app\runtime.json" | ConvertFrom-Json
    foreach ($entry in $index.PSObject.Properties) {
        if ((Get-FileHash -LiteralPath (Join-Path "$base\app" $entry.Name) -Algorithm SHA256).Hash -ne $entry.Value) {
            throw "Installed component digest mismatch: $($entry.Name)"
        }
    }
    & "$base\app\python\python.exe" -I -B "$base\app\check_runtime.py"
    if ($LASTEXITCODE -ne 0) { throw 'Embedded browser failed to open and operate an offline page.' }
    if ((Test-DesktopLogin) -or (Test-Path -LiteralPath "$profileDir\device.dat")) { throw 'Unapproved device or startup registration' }
}
if ($before -ne [Environment]::GetEnvironmentVariable('Path','User')) { throw 'Setup modified user PATH' }
Write-Output 'PASS offline install, repeat installation, embedded browser interaction, isolation and default-off startup.'
Write-Output 'Next: open Databuddy from Start, pair once, check login startup, then remove from Windows Settings.'
