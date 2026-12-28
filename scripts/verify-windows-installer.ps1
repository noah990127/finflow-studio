# Native offline acceptance. Run as an interactive, disposable Windows x64 user.
[CmdletBinding()]
param(
    [Parameter(Mandatory)][string]$Installer,
    [Parameter(Mandatory)][ValidatePattern('^[a-fA-F0-9]{64}$')][string]$ExpectedSHA256,
    [switch]$RequireSignature,
    [ValidatePattern('^[a-fA-F0-9]{64}$')][string]$EnterprisePolicySHA256
)
$ErrorActionPreference = 'Stop'
$exe = (Resolve-Path -LiteralPath $Installer).Path
function Assert-Installer([string]$Path, [string]$Digest) {
    if ((Split-Path -Leaf $Path) -cne 'databuddy-local-agent-windows-amd64.exe') {
        throw 'Keep the original installer filename.'
    }
    if ((Get-FileHash -LiteralPath $Path -Algorithm SHA256).Hash -ne $Digest) {
        throw 'Package digest mismatch.'
    }
    if ($RequireSignature -and (Get-AuthenticodeSignature -LiteralPath $Path).Status -ne 'Valid') {
        throw 'Package signature is not valid.'
    }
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
$runtime = 'python/python.exe','python/python313.zip','python/python313.dll','python/python313._pth',
           'python/Lib/site-packages/playwright/driver/node.exe','runtime.pyz',
           'chromium/chrome.exe','chromium/chrome.dll','chromium/chrome_elf.dll'
foreach ($iteration in 1..2) {
    Assert-Installer $exe $ExpectedSHA256
    $p = Start-Process -FilePath $exe -ArgumentList '/S' -Wait -PassThru
    if ($p.ExitCode -ne 0) { throw "Setup failed at iteration $iteration with exit $($p.ExitCode)" }
    foreach ($rel in 'local-agent.exe','Databuddy-Assistant.exe','python\Lib\site-packages\googleapiclient\__init__.py') {
        if (-not (Test-Path -LiteralPath (Join-Path "$base\app" $rel) -PathType Leaf)) { throw "Missing $rel" }
    }
    $index = Get-Content -Raw -LiteralPath "$base\app\runtime.json" | ConvertFrom-Json
    foreach ($rel in $runtime) {
        if ($rel -notin $index.PSObject.Properties.Name) { throw "Missing runtime digest for $rel" }
    }
    foreach ($entry in $index.PSObject.Properties) {
        if ((Get-FileHash -LiteralPath (Join-Path "$base\app" $entry.Name) -Algorithm SHA256).Hash -ne $entry.Value) {
            throw "Installed component digest mismatch: $($entry.Name)"
        }
    }
    $company = Join-Path "$base\app" 'enterprise'
    if ($EnterprisePolicySHA256) {
        $handler = Get-Item -LiteralPath 'HKCU:\Software\Classes\databuddy-assistant\shell\open\command'
        if ($handler.GetValue('') -ne ('"' + $base + '\app\local-agent.exe" open-link "%1"')) {
            throw 'Unexpected local assistant URI handler.'
        }
        $installed = Get-Content -Raw -LiteralPath "$base\app\installed.sha256"
        if ($installed -ne $ExpectedSHA256) {
            throw 'Auto-update baseline does not match the signed installer.'
        }
        & "$base\app\local-agent.exe" check-update $exe
        if ($LASTEXITCODE -ne 0) { throw 'Enterprise update stamp, signer or trust chain mismatch.' }
        $policy = Join-Path $company 'policy.json'
        if ((Get-FileHash -LiteralPath $policy -Algorithm SHA256).Hash -ne $EnterprisePolicySHA256) {
            throw 'Private desktop policy mismatch.'
        }
        $settings = Get-Content -Raw -LiteralPath $policy | ConvertFrom-Json
        if ($settings.protocol -ne 'welink-cli/v1' -or -not $settings.files.'adapter.exe') {
            throw 'Missing enterprise adapter or incompatible protocol.'
        }
        $entries = @($settings.files.PSObject.Properties)
        if (@(Get-ChildItem -LiteralPath $company -Force).Count -ne (1 + $entries.Count)) {
            throw 'Unexpected enterprise artifacts.'
        }
        foreach ($entry in $entries) {
            if ($entry.Name -notin 'adapter.exe','welink.exe','root.pem') { throw 'Unexpected component' }
            $item = Join-Path $company $entry.Name
            if ((Get-FileHash -LiteralPath $item -Algorithm SHA256).Hash -ne $entry.Value) {
                throw 'Private component digest mismatch.'
            }
            if ($entry.Name.EndsWith('.exe') -and (Get-AuthenticodeSignature -LiteralPath $item).Status -ne 'Valid') {
                throw 'Untrusted enterprise component.'
            }
        }
    } elseif (Test-Path -LiteralPath $company) {
        throw 'Provide -EnterprisePolicySHA256 from the approved build receipt.'
    }
    if ($RequireSignature) {
        foreach ($helper in 'local-agent.exe','Databuddy-Assistant.exe') {
            if ((Get-AuthenticodeSignature -LiteralPath "$base\app\$helper").Status -ne 'Valid') {
                throw "Invalid signature for $helper"
            }
        }
    }
    & "$base\app\python\python.exe" -I -B "$base\app\check_runtime.py"
    if ($LASTEXITCODE -ne 0) { throw 'Desktop browser failed to open and operate an offline page.' }
    if ((Test-DesktopLogin) -or (Test-Path -LiteralPath "$profileDir\device.dat")) { throw 'Unapproved device or startup registration' }
    Write-Output "PASS iteration $iteration $(Split-Path -Leaf $exe)"
}
if ($before -ne [Environment]::GetEnvironmentVariable('Path','User')) { throw 'Setup modified user PATH' }
Write-Output 'PASS offline install, repeat installation, desktop browser interaction, isolation and default-off startup.'
Write-Output 'Next: open Databuddy from Start, pair once, check login startup, then remove from Windows Settings.'
