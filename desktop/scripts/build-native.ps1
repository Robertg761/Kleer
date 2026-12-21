# Windows counterpart of build-native.sh: builds Kleer's native libraries for x86_64 Windows into
# desktop\build\appResources\windows-x64 and adds libmpv:
#   stremio_core_kotlin.dll  the pinned Stremio core and its JNI bridge (vendor\stremio-core-kotlin)
#   kleer_piececopy.dll      the torrent piece-copy JNI helper (playback\src\main\cpp\piece_copy.c)
#   libmpv-2.dll             a pinned shinchiro libmpv build, checked against its SHA-256
# Needs the MSVC build tools in the environment (Developer PowerShell, or ilammy/msvc-dev-cmd in CI), JAVA_HOME at a
# JDK 17, rustup with toolchain 1.85.1, Strawberry Perl and NASM (OpenSSL is built from source), and 7-Zip.
$ErrorActionPreference = 'Stop'
$desktop = Split-Path -Parent $PSScriptRoot
$root = Split-Path -Parent $desktop
$out = Join-Path $desktop 'build\appResources\windows-x64'
$work = Join-Path $desktop 'build\native'
New-Item -ItemType Directory -Force -Path $out, $work | Out-Null

function Invoke-Checked([string]$exe, [string[]]$arguments) {
    & $exe @arguments
    if ($LASTEXITCODE -ne 0) { throw "$exe failed with exit code $LASTEXITCODE" }
}

if (-not $env:RUSTUP_TOOLCHAIN) { $env:RUSTUP_TOOLCHAIN = '1.85.1' }
if (-not $env:CARGO_TARGET_DIR) { $env:CARGO_TARGET_DIR = Join-Path $root 'vendor\stremio-core-kotlin\target' }
if (-not $env:CARGO_PROFILE_RELEASE_LTO) { $env:CARGO_PROFILE_RELEASE_LTO = 'false' }
if (-not $env:CARGO_PROFILE_RELEASE_DEBUG) { $env:CARGO_PROFILE_RELEASE_DEBUG = '0' }
$target = 'x86_64-pc-windows-msvc'

# The bridge logs through Android's liblog; on the desktop those calls go to a no-op.
$stub = Join-Path $work 'android-log-stub.obj'
Invoke-Checked 'cl.exe' @('/nologo', '/c', '/O2', (Join-Path $desktop 'native\android-log-stub.c'), "/Fo$stub")
$env:CARGO_TARGET_X86_64_PC_WINDOWS_MSVC_RUSTFLAGS = "-C link-arg=$stub -C target-feature=+crt-static"
# KLEER_CORE_CACHE (release workflow): the library already built from exactly these Rust sources, keyed by their hash.
$cached = if ($env:KLEER_CORE_CACHE) { Join-Path $env:KLEER_CORE_CACHE 'stremio_core_kotlin.dll' } else { $null }
if ($cached -and (Test-Path $cached)) {
    Write-Output 'Stremio core from the build cache'
    Copy-Item -Force $cached $out
} else {
    Invoke-Checked 'cargo' @('build', '--locked', '--manifest-path', (Join-Path $root 'vendor\stremio-core-kotlin\Cargo.toml'),
        '-p', 'stremio-core-kotlin', '--release', '--target', $target)
    Copy-Item -Force (Join-Path $env:CARGO_TARGET_DIR "$target\release\stremio_core_kotlin.dll") $out
    if ($cached) {
        New-Item -ItemType Directory -Force -Path $env:KLEER_CORE_CACHE | Out-Null
        Copy-Item -Force (Join-Path $out 'stremio_core_kotlin.dll') $cached
    }
}

if ($env:KLEER_CORE_ONLY -eq "1") { return }
$javaHome = $env:JAVA_HOME
if (-not $javaHome) { throw 'JAVA_HOME must point at a JDK 17' }
Invoke-Checked 'cl.exe' @('/nologo', '/LD', '/O2', '/MT', "/I$javaHome\include", "/I$javaHome\include\win32",
    (Join-Path $root 'playback\src\main\cpp\piece_copy.c'), "/Fo$work\", "/Fe$out\kleer_piececopy.dll")
Remove-Item -Force -ErrorAction SilentlyContinue (Join-Path $out 'kleer_piececopy.lib'), (Join-Path $out 'kleer_piececopy.exp')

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
    Invoke-WebRequest -UseBasicParsing -UserAgent 'Wget' -Uri $mpvUrl -OutFile $archive
}
$actual = Get-Sha256 $archive
if ($actual -ne $mpvSha256) { throw "libmpv archive hash $actual, expected $mpvSha256" }
Invoke-Checked '7z' @('e', '-y', "-o$out", $archive, 'libmpv-2.dll')
Write-Output "Native libraries in $out"
