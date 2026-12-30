# Native offline acceptance. Run as an interactive, disposable Windows x64 user.
# -ExerciseLocks tests a delayed release, persistent locks in both directions and competing setup.
[CmdletBinding()]
param(
    [Parameter(Mandatory)][string]$Installer,
    [Parameter(Mandatory)][ValidatePattern('^[a-fA-F0-9]{64}$')][string]$ExpectedSHA256,
    [switch]$RequireSignature,
    [ValidatePattern('^[a-fA-F0-9]{64}$')][string]$EnterprisePolicySHA256,
    [switch]$ExerciseLocks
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
if ([Environment]::OSVersion.Platform -ne [PlatformID]::Win32NT -or
    -not [Environment]::Is64BitOperatingSystem -or -not [Environment]::UserInteractive) {
    throw 'Use a Windows x64 desktop session.'
}
$base = Join-Path $env:LOCALAPPDATA 'Databuddy\Desktop'
$profileDir = Join-Path $env:APPDATA 'Databuddy\local-agent'
$runKey = 'HKCU:\Software\Microsoft\Windows\CurrentVersion\Run'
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
function Test-DesktopLogin {
    $values = Get-ItemProperty -LiteralPath $runKey -ErrorAction SilentlyContinue
    return [bool]$values.'Databuddy Assistant'
}
if ((Test-Path -LiteralPath $base) -or (Test-Path -LiteralPath $profileDir) -or (Test-DesktopLogin)) {
    throw 'Existing user state detected. Run only under a clean, disposable test account.'
}
if ($ExerciseLocks -and -not ('DatabuddyInstallProbe' -as [type])) {
    # Hold the directory being renamed. A locked descendant alone is insufficient.
    Add-Type -TypeDefinition @'
using System;
using System.ComponentModel;
using System.Runtime.InteropServices;
using Microsoft.Win32.SafeHandles;

public static class DatabuddyInstallProbe {
    [DllImport("kernel32.dll", CharSet=CharSet.Unicode, SetLastError=true, ExactSpelling=true)]
    static extern SafeFileHandle CreateFileW(string path, uint access, uint share, IntPtr security,
        uint disposition, uint flags, IntPtr template);
    [StructLayout(LayoutKind.Sequential)]
    struct FileId { public ulong Volume, Low, High; }
    [DllImport("kernel32.dll", SetLastError=true, ExactSpelling=true)]
    static extern bool GetFileInformationByHandleEx(SafeFileHandle file, int kind, out FileId id, uint size);

    public static SafeFileHandle Hold(string path) {
        // FILE_LIST_DIRECTORY | FILE_READ_ATTRIBUTES, SHARE_READ | SHARE_WRITE (no SHARE_DELETE),
        // OPEN_EXISTING, FILE_FLAG_BACKUP_SEMANTICS for a directory.
        SafeFileHandle file = CreateFileW(path, 0x81, 3, IntPtr.Zero, 3, 0x02000000, IntPtr.Zero);
        if (file.IsInvalid) throw new Win32Exception(Marshal.GetLastWin32Error());
        return file;
    }
    public static string Identity(string path) {
        using (SafeFileHandle file = Hold(path)) {
            FileId id;
            if (!GetFileInformationByHandleEx(file, 18, out id, 24)) // FileIdInfo
                throw new Win32Exception(Marshal.GetLastWin32Error());
            return String.Format("{0:X16}:{1:X16}:{2:X16}", id.Volume, id.Low, id.High);
        }
    }
}
'@
}
function Get-InstalledState([string]$RuntimeDir) {
    $files = @('local-agent.exe','Databuddy-Assistant.exe','runtime.json','databuddy.desktop','installed.sha256') + $runtime
    if ($EnterprisePolicySHA256) {
        $files += 'enterprise\policy.json'
        $files += 'enterprise\adapter.exe'
    }
    $parts = foreach ($name in $files) {
        $file = Join-Path $RuntimeDir $name
        if (Test-Path -LiteralPath $file -PathType Leaf) { (Get-FileHash -LiteralPath $file).Hash }
        elseif ($name -eq 'installed.sha256' -and -not $EnterprisePolicySHA256) { 'absent' }
        else { throw "Missing installed component $name" }
    }
    return $parts -join ':'
}
function Start-TestInstaller {
    $info = [Diagnostics.ProcessStartInfo]::new($exe,'/S')
    $info.UseShellExecute = $false
    $info.WorkingDirectory = Split-Path -Parent $exe
    return [Diagnostics.Process]::Start($info)
}
function Invoke-LockedReinstall([switch]$Persistent) {
    $app = Get-ActiveApp $base
    $status = Join-Path $base 'setup-status.txt'
    $identity = [DatabuddyInstallProbe]::Identity($app)
    $state = Get-InstalledState $app
    if (Get-ChildItem -LiteralPath $base -Directory -Force -Filter '.previous-*') {
        throw 'Unexpected recovery directory before test.'
    }
    $primary = $duplicate = $null
    $handle = [DatabuddyInstallProbe]::Hold($app)
    try {
        $primary = Start-TestInstaller
        $watch = [Diagnostics.Stopwatch]::StartNew()
        while ($true) {
            if ($primary.HasExited) { throw "Setup exited before swap, exit $($primary.ExitCode)" }
            if ($watch.Elapsed.TotalMinutes -gt 10) { throw 'Setup did not reach the swap.' }
            if ($Persistent -and -not $duplicate -and (Get-ChildItem -LiteralPath $base -Directory -Force -Filter 'ns*.tmp')) {
                # Launch while the first installer holds the mutex and is still staging.
                $duplicate = Start-TestInstaller
            }
            # Do not hold the installer's status file open while it is being replaced.
            if (Get-ChildItem -LiteralPath $base -Directory -Force -Filter '.previous-*') {
                try { $phase = [IO.File]::ReadAllText($status).Trim() }
                catch [IO.IOException] { $phase = '' }
                if ($phase -ceq 'INSTALLING') { break }
            }
            Start-Sleep -Milliseconds 100
        }
        if ($Persistent) {
            if (-not $duplicate -or -not $duplicate.WaitForExit(30000) -or $duplicate.ExitCode -ne 20) {
                throw 'A simultaneous installer was not rejected with exit 20.'
            }
        } else {
            # Release only after backup creation, including on slow disks.
            Start-Sleep -Seconds 2
            if ($primary.HasExited) { throw 'Installer did not wait for a temporary lock.' }
            $handle.Dispose()
        }
        if (-not $primary.WaitForExit(120000)) { throw 'Locked installation did not finish in time.' }
        $phase = [IO.File]::ReadAllText($status).Trim()
        if ($primary.ExitCode -ne 0 -or $phase -cne 'INSTALLED') {
            throw "Expected 0/INSTALLED, observed $($primary.ExitCode)/$phase"
        }
        # A matching digest alone cannot prove a same-version swap occurred.
        $active = Get-ActiveApp $base
        if ([DatabuddyInstallProbe]::Identity($active) -ceq $identity) {
            throw 'Setup left the previous directory active.'
        }
        if ($Persistent) {
            if ($handle.IsClosed -or $handle.IsInvalid -or $active -eq $app -or
                    [DatabuddyInstallProbe]::Identity($app) -cne $identity -or
                    (Get-InstalledState $app) -cne $state) {
                throw 'The alternate slot was not activated safely under a persistent lock.'
            }
        } elseif ($active -ne $app) {
            throw 'A transient lock should allow a normal directory swap after release.'
        }
        if ((Get-InstalledState $active) -cne $state) { throw 'Installed files or update baseline changed.' }
        Write-Output "PASS locked install 0/INSTALLED, alternate runtime=$($Persistent.IsPresent)"
    } finally {
        $handle.Dispose()
        foreach ($child in $duplicate,$primary) {
            if ($child) {
                try { [void]$child.WaitForExit(120000) } finally { $child.Dispose() }
            }
        }
    }
}
$before = [Environment]::GetEnvironmentVariable('Path','User')
$runtime = 'python/python.exe','python/python313.zip','python/python313.dll','python/python313._pth',
           'python/Lib/site-packages/playwright/driver/node.exe','runtime.pyz',
           'chromium/chrome.exe','chromium/chrome.dll','chromium/chrome_elf.dll'
# Test switching back after the previous slot's original lock has been released.
$iterations = if ($ExerciseLocks) { 4 } else { 2 }
foreach ($iteration in 1..$iterations) {
    Assert-Installer $exe $ExpectedSHA256
    if ($ExerciseLocks -and $iteration -gt 1) {
        Invoke-LockedReinstall -Persistent:($iteration -ge 3)
    } else {
        $p = Start-Process -FilePath $exe -ArgumentList '/S' -Wait -PassThru
        if ($p.ExitCode -ne 0) { throw "Setup failed at iteration $iteration with exit $($p.ExitCode)" }
    }
    $app = Get-ActiveApp $base
    $expectedSlot = if ($ExerciseLocks -and $iteration -eq 3) { 'app-b' } else { 'app' }
    if ($app -ne (Join-Path $base $expectedSlot)) { throw "Unexpected active slot at iteration $iteration." }
    $uninstall = Get-Item -LiteralPath 'HKCU:\Software\Microsoft\Windows\CurrentVersion\Uninstall\DatabuddyDesktop'
    if ($uninstall.GetValue('DisplayIcon') -ne "$app\local-agent.exe") {
        throw 'Uninstall registration refers to the wrong runtime.'
    }
    foreach ($rel in 'local-agent.exe','Databuddy-Assistant.exe','python\Lib\site-packages\googleapiclient\__init__.py') {
        if (-not (Test-Path -LiteralPath (Join-Path $app $rel) -PathType Leaf)) { throw "Missing $rel" }
    }
    $index = Get-Content -Raw -LiteralPath "$app\runtime.json" | ConvertFrom-Json
    foreach ($rel in $runtime) {
        if ($rel -notin $index.PSObject.Properties.Name) { throw "Missing runtime digest for $rel" }
    }
    foreach ($entry in $index.PSObject.Properties) {
        if ((Get-FileHash -LiteralPath (Join-Path $app $entry.Name) -Algorithm SHA256).Hash -ne $entry.Value) {
            throw "Installed component digest mismatch: $($entry.Name)"
        }
    }
    $company = Join-Path $app 'enterprise'
    if ($EnterprisePolicySHA256) {
        $handler = Get-Item -LiteralPath 'HKCU:\Software\Classes\databuddy-assistant\shell\open\command'
        if ($handler.GetValue('') -ne ('"' + $app + '\local-agent.exe" open-link "%1"')) {
            throw 'Unexpected local assistant URI handler.'
        }
        $installed = Get-Content -Raw -LiteralPath "$app\installed.sha256"
        if ($installed -ne $ExpectedSHA256) {
            throw 'Update baseline does not match the signed installer.'
        }
        & "$app\local-agent.exe" check-update $exe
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
    } elseif (Test-Path -LiteralPath 'HKCU:\Software\Classes\databuddy-assistant') {
        throw 'An unconfigured desktop must not have an active URI handler.'
    }
    if ($RequireSignature) {
        foreach ($helper in 'local-agent.exe','Databuddy-Assistant.exe') {
            if ((Get-AuthenticodeSignature -LiteralPath "$app\$helper").Status -ne 'Valid') {
                throw "Invalid signature for $helper"
            }
        }
    }
    & "$app\python\python.exe" -I -B "$app\check_runtime.py"
    if ($LASTEXITCODE -ne 0) { throw 'Desktop browser failed to open and operate an offline page.' }
    if ((Test-DesktopLogin) -or (Test-Path -LiteralPath "$profileDir\device.dat")) { throw 'Unapproved device or startup registration' }
    if ((Get-ActiveApp $base) -ne $app) { throw 'Active slot changed during verification.' }
    Write-Output "PASS iteration $iteration $(Split-Path -Leaf $exe)"
}
if ($before -ne [Environment]::GetEnvironmentVariable('Path','User')) { throw 'Setup modified user PATH' }
Write-Output 'PASS offline install, repeat installation, desktop browser interaction, isolation and default-off startup.'
Write-Output 'Next: open Databuddy from Start, pair once, check login startup, then remove from Windows Settings.'
