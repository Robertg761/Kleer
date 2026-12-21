# Keep the packaged image and upgrade identity. Lower only WiX cabinet compression.
param([string]$Version, [string]$Wix)
$ErrorActionPreference = 'Stop'
$env:PATH = "$Wix;$env:PATH"
$resourceDir = Join-Path $env:RUNNER_TEMP 'kleer-msi'
New-Item -Type Directory -Force $resourceDir, 'build/compose/binaries/main/msi' | Out-Null
$module = [IO.Compression.ZipFile]::OpenRead("$env:JAVA_HOME/jmods/jdk.jpackage.jmod")
try {
    $entry = $module.GetEntry('classes/jdk/jpackage/internal/resources/main.wxs')
    if (!$entry) { throw 'Missing JDK 17 WiX template' }
    $reader = [IO.StreamReader]::new($entry.Open())
    try { $template = $reader.ReadToEnd() } finally { $reader.Dispose() }
} finally { $module.Dispose() }
if (!$template.Contains('<Media Id="1"')) { throw 'Unexpected WiX template' }
$template.Replace('<Media Id="1"', '<Media CompressionLevel="low" Id="1"') |
    Set-Content "$resourceDir/main.wxs" -Encoding utf8NoBOM
$uuid = [regex]::Match((Get-Content build.gradle.kts -Raw), 'upgradeUuid = "([0-9a-f-]{36})"').Groups[1].Value
if (!$uuid) { throw 'Missing upgrade UUID' }
& "$env:JAVA_HOME/bin/jpackage.exe" --type msi --name Kleer --vendor Kleer --description 'Kleer media player' `
    --app-version $Version --app-image build/compose/binaries/main/app/Kleer --resource-dir $resourceDir `
    --win-dir-chooser --win-menu --win-shortcut --win-per-user-install --win-upgrade-uuid $uuid `
    --dest build/compose/binaries/main/msi
if ($LASTEXITCODE -ne 0) { throw 'jpackage failed' }
