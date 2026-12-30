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
# Match the installer's two fixed slots. Never execute an arbitrary pointer path.
function Get-ActiveApp([string]$Root) {
    $folder = Get-Item -LiteralPath $Root -Force
    if (-not $folder.PSIsContainer -or ($folder.Attributes -band [IO.FileAttributes]::ReparsePoint)) {
        throw 'Invalid desktop installation root.'
    }
    $name = 'app'
    $pointer = Join-Path $Root 'active-slot.txt'
    if (Test-Path -LiteralPath $pointer) {
        $item = Get-Item -LiteralPath $pointer -Force
        if ($item.PSIsContainer -or ($item.Attributes -band [IO.FileAttributes]::ReparsePoint) -or
                ($item.Length -ne 3 -and $item.Length -ne 5)) {
            throw 'Invalid desktop slot pointer.'
        }
        # An observer must not block an atomic slot replacement.
        $stream = [IO.File]::Open($pointer, [IO.FileMode]::Open, [IO.FileAccess]::Read,
                                  ([IO.FileShare]::ReadWrite -bor [IO.FileShare]::Delete))
        try {
            $raw = [byte[]]::new(6)
            $count = $stream.Read($raw, 0, $raw.Length)
            $name = [Text.Encoding]::ASCII.GetString($raw, 0, $count)
            if ($count -ne $stream.Length -or $name -cnotmatch '\A(app|app-b)\z') {
                throw 'Invalid desktop slot name.'
            }
        } finally { $stream.Dispose() }
    }
    $path = Join-Path $Root $name
    if (Test-Path -LiteralPath $path) {
        $item = Get-Item -LiteralPath $path -Force
        if (-not $item.PSIsContainer -or ($item.Attributes -band [IO.FileAttributes]::ReparsePoint)) {
            throw 'Invalid desktop runtime directory.'
        }
    }
    return $path
}
$helper = Join-Path $env:LOCALAPPDATA 'Databuddy\Assistant\Databuddy-Assistant.exe'
$marker = Join-Path $env:APPDATA 'Databuddy\local-agent\login.running'
$startup = 'HKCU:\Software\Microsoft\Windows\CurrentVersion\Run'
function Get-ActiveSnapshot {
    # A rollback can race the observer. Treat a missing or changing snapshot as not ready.
    try {
        $app = Get-ActiveApp $desktop
        $baseline = Join-Path $app 'installed.sha256'
        $stream = [IO.File]::Open($baseline, [IO.FileMode]::Open, [IO.FileAccess]::Read,
                                  ([IO.FileShare]::ReadWrite -bor [IO.FileShare]::Delete))
        try {
            $raw = [byte[]]::new(65)
            $count = $stream.Read($raw, 0, $raw.Length)
            $digest = [Text.Encoding]::ASCII.GetString($raw, 0, $count)
            if ($count -ne $stream.Length -or $digest -notmatch '\A[a-fA-F0-9]{64}\z') {
                throw 'Invalid installed release digest.'
            }
        } finally { $stream.Dispose() }
        if ((Get-ActiveApp $desktop) -ne $app) { return $null }
    } catch [IO.IOException] { return $null }
      catch [System.Management.Automation.ItemNotFoundException] { return $null }
    return [pscustomobject]@{ Path = $app; Digest = $digest }
}
function Get-DesktopFingerprint([string]$app) {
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
function Assert-DesktopRuntime([string]$app) {
    $handler = Get-Item -LiteralPath 'HKCU:\Software\Classes\databuddy-assistant\shell\open\command'
    if ($handler.GetValue('') -ne ('"' + $app + '\local-agent.exe" open-link "%1"')) {
        throw 'The assistant URI handler does not target the active desktop runtime.'
    }
    foreach ($file in 'chromium\chrome.exe','python\python.exe','python\Lib\site-packages\googleapiclient\__init__.py') {
        if (-not (Test-Path -LiteralPath (Join-Path $app $file) -PathType Leaf)) {
            throw "Incomplete desktop runtime, missing $file"
        }
    }
}
$old = Get-ActiveSnapshot
if (-not $old) { throw 'Cannot read the current release. Start the observer before updating.' }
Assert-DesktopRuntime $old.Path
if ($old.Digest -eq $ExpectedSHA256) { throw 'Already installed. Use a newer approved target.' }
$oldWorker = Get-DesktopWorker
$oldStart = $oldWorker.StartTime
$oldFingerprint = Get-DesktopFingerprint $old.Path
$oldStartup = Get-DesktopStartup
$watch = [Diagnostics.Stopwatch]::StartNew()
Write-Output 'Publish the test package and check for updates. Do NOT confirm until instructed.'
$announced = $false
while ($watch.Elapsed.TotalMinutes -lt $TimeoutMinutes) {
    if (-not $announced) {
        $current = Get-ActiveSnapshot
        if ($oldWorker.HasExited -or -not $current -or $current.Path -ne $old.Path -or
                $current.Digest -ne $old.Digest) {
            throw 'The worker stopped or changed before consent.'
        }
        if ($watch.Elapsed.TotalSeconds -ge $ObserveBeforeConsentSeconds) {
            Write-Output 'Verify no download occurred. With a test task still active, confirm this update once now.'
            $announced = $true
        }
    }
    if ($oldWorker.HasExited -and (Test-Path -LiteralPath $marker)) {
        $candidate = Get-ActiveSnapshot
        if ($candidate -and $candidate.Digest -eq $ExpectedSHA256) {
            Start-Sleep -Seconds 20
            $ready = Get-ActiveSnapshot
            if (-not $ready -or $ready.Path -ne $candidate.Path -or $ready.Digest -ne $ExpectedSHA256) {
                throw 'The release was rolled back or changed during startup.'
            }
            $app = $ready.Path
            $newWorker = Get-DesktopWorker
            Assert-DesktopRuntime $app
            if ($newWorker.StartTime -le $oldStart -or
                (Get-DesktopStartup) -ne $oldStartup -or
                (Get-DesktopFingerprint $app) -ne $oldFingerprint) {
                throw 'Health, device or startup changed unexpectedly.'
            }
            if ((Get-FileHash -LiteralPath $helper).Hash -ne (Get-FileHash -LiteralPath "$app\Databuddy-Assistant.exe").Hash -or
                (Get-AuthenticodeSignature -LiteralPath $helper).Status -ne 'Valid') {
                throw 'Invalid or unexpected login helper.'
            }
            $final = Get-ActiveSnapshot
            if (-not $final -or $final.Path -ne $app -or $final.Digest -ne $ExpectedSHA256 -or $newWorker.HasExited) {
                throw 'The worker or runtime changed during verification.'
            }
            Write-Output 'PASS target installed, worker restarted, embedded runtime, device fingerprint and login entry preserved.'
            exit 0
        }
    }
    Start-Sleep -Seconds 2
}
throw 'Timed out. Check the approved channel, signer, confirmation and installer preflight.'
