# Compile the pinned DP fork. Only -Install writes into the mod's resources.
param([switch]$Install, [string]$Libbulletjme = $env:LBJ_ROOT)
$ErrorActionPreference = 'Stop'
if (!$Libbulletjme) { $Libbulletjme = Join-Path $PSScriptRoot '../../../Libbulletjme' }
$revision = (Get-Content -Raw -LiteralPath "$PSScriptRoot/libbulletjme.commit").Trim()
if ($revision -cnotmatch '^[0-9a-f]{40}$') { throw 'Invalid Libbulletjme revision' }
$spark = (Resolve-Path "$PSScriptRoot/../..").Path
$out = "$spark/build/bullet-dp/windows-$revision"
$src = "$out/src-tree"
New-Item -ItemType Directory -Force -Path $src | Out-Null
& git -C $Libbulletjme archive --format=tar "--output=$out/source.tar" $revision src/main/java src/main/native buildSrc/src/main/java
if ($LASTEXITCODE) { throw 'Fetch spark/23.2.0 from Sweetzonzi/Libbulletjme or set LBJ_ROOT' }
& tar.exe -xf "$out/source.tar" -C $src
if ($LASTEXITCODE) { throw 'Extract failed' }
& "$PSScriptRoot/build-libbulletjme-dp.bat" $src $out
if ($LASTEXITCODE) { throw 'Native compilation failed' }
& "$env:JAVA_HOME/bin/javac.exe" -encoding UTF-8 -cp "$out/classes" -d "$out/classes" "$PSScriptRoot/NearContactRepro.java" "$PSScriptRoot/RotaryGraphRepro.java"
if ($LASTEXITCODE) { throw 'Probe compilation failed' }
foreach ($probe in @('NearContactRepro', 'RotaryGraphRepro')) {
    & "$env:JAVA_HOME/bin/java.exe" -ea -cp "$out/classes" "-Dmm.native=$out/bulletjme.dll" $probe --verify
    if ($LASTEXITCODE) { throw "Failed probe $probe" }
}
if ($Install) {
    $relative = 'natives/bullet_dp/windows/x86_64/bulletjme.dll'
    $hash = (Get-FileHash -LiteralPath "$out/bulletjme.dll" -Algorithm SHA256).Hash.ToLowerInvariant()
    $file = "$PSScriptRoot/bullet-dp.sha256"
    $pattern = '^[a-f0-9]{64}  ' + [regex]::Escape($relative) + '$'
    $lines = @(Get-Content -LiteralPath $file)
    if (@($lines -cmatch $pattern).Count -ne 1) { throw 'Invalid Windows checksum entry' }
    Copy-Item -LiteralPath "$out/bulletjme.dll" -Destination "$spark/src/main/resources/$relative" -Force
    $lines = $lines -creplace $pattern, "$hash  $relative"
    [IO.File]::WriteAllText($file, ($lines -join "`n") + "`n", [Text.UTF8Encoding]::new($false))
}
