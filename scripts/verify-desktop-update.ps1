# Read-only observer. Run as the paired test user, before an approved release.
# Never reads device.dat, starts an installer or stops an agent.
[CmdletBinding()]
param(
    [Parameter(Mandatory)][ValidatePattern('^[a-fA-F0-9]{64}$')][string]$ExpectedSHA256,
    [ValidateRange(1,1440)][int]$TimeoutMinutes = 420,
    [Alias('BusySeconds')][ValidateRange(0,86400)][int]$ObserveBeforeConsentSeconds = 90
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
Write-Output 'Publish the test package and check for updates. Do NOT confirm until instructed.'
$announced = $false
while ($watch.Elapsed.TotalMinutes -lt $TimeoutMinutes) {
    if (-not $announced) {
        if ($oldWorker.HasExited -or -not (Test-Path -LiteralPath $baseline) -or
                (Get-Content -Raw -LiteralPath $baseline) -ne $oldHash) {
            throw 'The worker stopped or changed before consent.'
        }
        if ($watch.Elapsed.TotalSeconds -ge $ObserveBeforeConsentSeconds) {
            Write-Output 'Verify no download occurred. With a test task still active, confirm this update once now.'
            $announced = $true
        }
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
throw 'Timed out. Check the approved channel, signer, confirmation and installer preflight.'
