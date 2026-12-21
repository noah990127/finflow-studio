# Native offline acceptance. Run as an interactive, disposable Windows x64 user.
[CmdletBinding()]
param(
    [Parameter(Mandatory)][string]$Installer,
    [Parameter(Mandatory)][ValidatePattern('^[a-fA-F0-9]{64}$')][string]$ExpectedSHA256,
    [switch]$RequireSignature,
    [ValidatePattern('^[a-fA-F0-9]{64}$')][string]$EnterprisePolicySHA256,
    [string]$OtherInstaller,
    [ValidatePattern('^[a-fA-F0-9]{64}$')][string]$OtherSHA256
)
$ErrorActionPreference = 'Stop'
$exe = (Resolve-Path -LiteralPath $Installer).Path
function Assert-Installer([string]$Path, [string]$Digest) {
    if ((Split-Path -Leaf $Path) -notmatch '^databuddy-local-agent-windows-amd64(-lite)?\.exe$') {
        throw 'Keep the original installer filename.'
    }
    if ((Get-FileHash -LiteralPath $Path -Algorithm SHA256).Hash -ne $Digest) {
        throw 'Package digest mismatch.'
    }
    if ($RequireSignature -and (Get-AuthenticodeSignature -LiteralPath $Path).Status -ne 'Valid') {
        throw 'Package signature is not valid.'
    }
}
Assert-Installer $exe $ExpectedSHA256
$sequence = @($exe,$exe)
if ($OtherInstaller -or $OtherSHA256) {
    if (-not $OtherInstaller -or -not $OtherSHA256) { throw 'Provide both the other installer and digest.' }
    $other = (Resolve-Path -LiteralPath $OtherInstaller).Path
    Assert-Installer $other $OtherSHA256
    if ((Split-Path -Leaf $exe) -eq (Split-Path -Leaf $other)) { throw 'Supply both editions.' }
    $sequence += @($other,$other,$exe)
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
$paths = 'python\python.exe','python\Lib\site-packages\playwright\driver\node.exe','runtime.pyz','local-agent.exe','Databuddy-Assistant.exe'
$iteration = 0
foreach ($package in $sequence) {
    $iteration++
    $lite = $package.EndsWith('-lite.exe')
    $p = Start-Process -FilePath $package -ArgumentList '/S' -Wait -PassThru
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
    $company = Join-Path "$base\app" 'enterprise'
    if ($EnterprisePolicySHA256) {
        $handler = Get-Item -LiteralPath 'HKCU:\Software\Classes\databuddy-assistant\shell\open\command'
        if ($handler.GetValue('') -ne ('"' + $base + '\app\local-agent.exe" open-link "%1"')) {
            throw 'Unexpected local assistant URI handler.'
        }
        $installed = Get-Content -Raw -LiteralPath "$base\app\installed.sha256"
        if ($installed -ne (Get-FileHash -LiteralPath $package -Algorithm SHA256).Hash) {
            throw 'Auto-update baseline does not match the signed installer.'
        }
        & "$base\app\local-agent.exe" check-update $package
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
    $browser = Join-Path "$base\app" 'chromium\chrome.exe'
    $libraries = Join-Path "$base\app" 'python\Lib\site-packages'
    $options = @()
    if ($lite) {
        if ((Test-Path "$base\app\chromium") -or (Test-Path "$libraries\googleapiclient")) {
            throw 'Lite contains full-only components.'
        }
        $options += '--lite'
    } elseif (-not (Test-Path $browser) -or -not (Test-Path "$libraries\googleapiclient")) {
        throw 'Full runtime is incomplete.'
    }
    if ($RequireSignature) {
        foreach ($helper in 'local-agent.exe','Databuddy-Assistant.exe') {
            if ((Get-AuthenticodeSignature -LiteralPath "$base\app\$helper").Status -ne 'Valid') {
                throw "Invalid signature for $helper"
            }
        }
    }
    & "$base\app\python\python.exe" -I -B "$base\app\check_runtime.py" @options
    if ($LASTEXITCODE -ne 0) { throw 'Desktop browser failed to open and operate an offline page.' }
    if ((Test-DesktopLogin) -or (Test-Path -LiteralPath "$profileDir\device.dat")) { throw 'Unapproved device or startup registration' }
    Write-Output "PASS iteration $iteration $(Split-Path -Leaf $package)"
}
if ($before -ne [Environment]::GetEnvironmentVariable('Path','User')) { throw 'Setup modified user PATH' }
Write-Output 'PASS offline install, repeat installation, desktop browser interaction, isolation and default-off startup.'
Write-Output 'Next: open Databuddy from Start, pair once, check login startup, then remove from Windows Settings.'
