# Read-only observer. Run as the paired test user, before an approved release.
# Never reads device.dat, starts an installer or stops an agent.
[CmdletBinding()]
param(
    [Parameter(Mandatory)][ValidatePattern('^[a-fA-F0-9]{64}$')][string]$ExpectedSHA256,
    [ValidateRange(1,1440)][int]$TimeoutMinutes = 420,
    [ValidateRange(0,86400)][int]$BusySeconds = 0
)
$ErrorActionPreference = 'Stop'
$desktop = Join-Path $env:LOCALAPPDATA 'Databuddy\Desktop'
$app = Join-Path $desktop 'app'
$helper = Join-Path $env:LOCALAPPDATA 'Databuddy\Assistant\Databuddy-Assistant.exe'
$marker = Join-Path $env:APPDATA 'Databuddy\local-agent\login.running'
$baseline = Join-Path $app 'installed.sha256'
$startup = 'HKCU:\Software\Microsoft\Windows\CurrentVersion\Run'
function Get-DesktopFingerprint {
    $output = & "$app\local-agent.exe" status
    if ($LASTEXITCODE -ne 0 -or -not (($output -join "`n") -match '(?m)^[^\r\n]*? ([A-F0-9]{12})\r?$')) {
        throw 'Cannot verify the paired device fingerprint.'
    }
    return $Matches[1]
}
function Get-DesktopWorker {
    $workerId = [int](Get-Content -Raw -LiteralPath $marker)
    $worker = Get-Process -Id $workerId
    if ($worker.Path -ne $helper) { throw 'Unexpected login worker.' }
    return $worker
}
function Get-DesktopStartup {
    return (Get-ItemProperty -LiteralPath $startup -Name 'Databuddy Assistant').'Databuddy Assistant'
}
function Assert-DesktopRuntime {
    foreach ($file in 'chromium\chrome.exe','python\python.exe','python\Lib\site-packages\googleapiclient\__init__.py') {
        if (-not (Test-Path -LiteralPath (Join-Path $app $file) -PathType Leaf)) {
            throw "Incomplete desktop runtime, missing $file"
        }
    }
}
Assert-DesktopRuntime
$oldHash = Get-Content -Raw -LiteralPath $baseline
if ($oldHash -eq $ExpectedSHA256) { throw 'Already installed. Use a newer approved target.' }
$oldWorker = Get-DesktopWorker
$oldStart = $oldWorker.StartTime
$oldFingerprint = Get-DesktopFingerprint
$oldStartup = Get-DesktopStartup
$watch = [Diagnostics.Stopwatch]::StartNew()
Write-Output 'Observing the paired worker. Release the approved package on the test channel.'
while ($watch.Elapsed.TotalMinutes -lt $TimeoutMinutes) {
    if ($watch.Elapsed.TotalSeconds -lt $BusySeconds -and $oldWorker.HasExited) {
        throw 'The previous worker stopped during the protected workload.'
    }
    if ($oldWorker.HasExited -and (Test-Path -LiteralPath $marker) -and (Test-Path -LiteralPath $baseline)) {
        if ((Get-Content -Raw -LiteralPath $baseline) -eq $ExpectedSHA256) {
            Start-Sleep -Seconds 20
            $newWorker = Get-DesktopWorker
            Assert-DesktopRuntime
            if ($newWorker.StartTime -le $oldStart -or
                (Get-Content -Raw -LiteralPath $baseline) -ne $ExpectedSHA256 -or
                (Get-DesktopStartup) -ne $oldStartup -or
                (Get-DesktopFingerprint) -ne $oldFingerprint) {
                throw 'Health, device or startup changed unexpectedly.'
            }
            if ((Get-FileHash -LiteralPath $helper).Hash -ne (Get-FileHash -LiteralPath "$app\Databuddy-Assistant.exe").Hash -or
                (Get-AuthenticodeSignature -LiteralPath $helper).Status -ne 'Valid') {
                throw 'Invalid or unexpected login helper.'
            }
            Write-Output 'PASS target installed, worker restarted, embedded runtime, device fingerprint and login entry preserved.'
            exit 0
        }
    }
    Start-Sleep -Seconds 2
}
throw 'Timed out. Check the approved channel, signer, desktop workload and installer preflight.'
