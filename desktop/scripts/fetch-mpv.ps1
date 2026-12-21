$ErrorActionPreference = 'Stop'
$work = Join-Path (Split-Path -Parent $PSScriptRoot) 'build/native'
New-Item -ItemType Directory -Force -Path $work | Out-Null
# libmpv: shinchiro's build as published on SourceForge (dated files there are kept).
$mpvUrl = 'https://downloads.sourceforge.net/project/mpv-player-windows/libmpv/mpv-dev-x86_64-20261108-git-55d3feb45c.7z'
$mpvSha256 = '7c147cb7ceaba717414e782ef4398de728f679db6e86daaa8aeb175670cb7994'
$archive = Join-Path $work 'mpv-dev.7z'
# .NET rather than Get-FileHash: Windows PowerShell started from a PowerShell 7 session may not load that module.
function Get-Sha256([string]$path) {
    $sha = [System.Security.Cryptography.SHA256]::Create()
    $stream = [System.IO.File]::OpenRead($path)
    try { ([System.BitConverter]::ToString($sha.ComputeHash($stream)) -replace '-', '').ToLower() } finally { $stream.Dispose() }
}
if (-not (Test-Path $archive) -or (Get-Sha256 $archive) -ne $mpvSha256) {
    $ProgressPreference = 'SilentlyContinue'
    for ($attempt = 1; $attempt -le 3; $attempt++) {
        try {
            Invoke-WebRequest -UseBasicParsing -UserAgent 'Wget' -TimeoutSec 75 -Uri $mpvUrl -OutFile "$archive.part"
            break
        } catch {
            if ($attempt -eq 3) { throw }
            Write-Warning "libmpv download interrupted, retrying ($attempt/3)"
            Start-Sleep -Seconds 2
        }
    }
    if ((Get-Sha256 "$archive.part") -ne $mpvSha256) { throw "libmpv download hash mismatch" }
    Move-Item -Force "$archive.part" $archive
}
$actual = Get-Sha256 $archive
if ($actual -ne $mpvSha256) { throw "libmpv archive hash $actual, expected $mpvSha256" }
