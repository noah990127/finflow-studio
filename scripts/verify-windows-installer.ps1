# Native offline acceptance. Run as an interactive, disposable Windows x64 user.
# -ExerciseLocks also tests a delayed release, a persistent lock and competing setup.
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
function Get-InstalledState {
    $parts = foreach ($name in 'local-agent.exe','Databuddy-Assistant.exe','runtime.json','databuddy.desktop','installed.sha256') {
        $file = Join-Path "$base\app" $name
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
    $app = Join-Path $base 'app'
    $status = Join-Path $base 'setup-status.txt'
    $identity = [DatabuddyInstallProbe]::Identity($app)
    $state = Get-InstalledState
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
            $code = 22
            $result = 'FILES_BUSY'
        } else {
            # Release only after backup creation, including on slow disks.
            Start-Sleep -Seconds 2
            if ($primary.HasExited) { throw 'Installer did not wait for a temporary lock.' }
            $handle.Dispose()
            $code = 0
            $result = 'INSTALLED'
        }
        if (-not $primary.WaitForExit(120000)) { throw 'Locked installation did not finish in time.' }
        $phase = [IO.File]::ReadAllText($status).Trim()
        if ($primary.ExitCode -ne $code -or $phase -cne $result) {
            throw "Expected $code/$result, observed $($primary.ExitCode)/$phase"
        }
    } finally {
        $handle.Dispose()
        foreach ($child in $duplicate,$primary) {
            if ($child) {
                try { [void]$child.WaitForExit(120000) } finally { $child.Dispose() }
            }
        }
    }
    # A matching version or hash alone cannot prove a same-version swap occurred.
    $unchanged = [DatabuddyInstallProbe]::Identity($app) -ceq $identity
    if ($unchanged -ne $Persistent.IsPresent) { throw 'Unexpected runtime directory identity after setup.' }
    if ((Get-InstalledState) -cne $state) { throw 'Installed files or update baseline changed.' }
    Write-Output "PASS locked install $code/$result, original runtime retained=$unchanged"
}
$before = [Environment]::GetEnvironmentVariable('Path','User')
$runtime = 'python/python.exe','python/python313.zip','python/python313.dll','python/python313._pth',
           'python/Lib/site-packages/playwright/driver/node.exe','runtime.pyz',
           'chromium/chrome.exe','chromium/chrome.dll','chromium/chrome_elf.dll'
$iterations = if ($ExerciseLocks) { 3 } else { 2 }
foreach ($iteration in 1..$iterations) {
    Assert-Installer $exe $ExpectedSHA256
    if ($ExerciseLocks -and $iteration -gt 1) {
        Invoke-LockedReinstall -Persistent:($iteration -eq 3)
    } else {
        $p = Start-Process -FilePath $exe -ArgumentList '/S' -Wait -PassThru
        if ($p.ExitCode -ne 0) { throw "Setup failed at iteration $iteration with exit $($p.ExitCode)" }
    }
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
            throw 'Update baseline does not match the signed installer.'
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
