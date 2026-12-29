# Import verified macOS artifacts produced by the pinned Spark fork.
# Download and validate by default. Only -Install updates the checked-in files.
[CmdletBinding()]
param(
    [Parameter(Mandatory)][long]$RunId,
    [ValidateSet('both', 'arm64', 'x86_64')][string]$Architecture = 'both',
    [switch]$Install
)

$ErrorActionPreference = 'Stop'
$repo = 'Sweetzonzi/Libbulletjme'
$revision = (Get-Content -Raw -LiteralPath "$PSScriptRoot/libbulletjme.commit").Trim()
if ($revision -cnotmatch '^[0-9a-f]{40}$' -or $RunId -le 0) { throw 'Invalid revision or run ID' }
$result = & gh api "repos/$repo/actions/runs/$RunId"
if ($LASTEXITCODE) { throw 'Cannot read the workflow run' }
$run = $result | ConvertFrom-Json
if ($run.head_repository.full_name -cne $repo -or $run.head_branch -cne 'spark/23.2.0' -or
    $run.path -cne '.github/workflows/spark-macos.yml' -or $run.head_sha -cne $revision -or
    $run.event -cne 'push') {
    throw "Expected a macOS run on $repo at $revision"
}
$jobs = & gh api "repos/$repo/actions/runs/$RunId/jobs"
if ($LASTEXITCODE) { throw 'Cannot read the macOS jobs' }
$jobs = ($jobs | ConvertFrom-Json).jobs
$cpus = [ordered]@{ arm64 = 0x0100000c; x86_64 = 0x01000007 }
$targets = if ($Architecture -eq 'both') { $cpus.Keys } else { $Architecture.ToLowerInvariant() }

$spark = (Resolve-Path -LiteralPath "$PSScriptRoot/../..").Path
$out = "$spark/build/bullet-dp/macos-$RunId-$([guid]::NewGuid().ToString('N'))"

$manifest = "$PSScriptRoot/bullet-dp.sha256"
$lines = @(Get-Content -LiteralPath $manifest)
$libraries = @{}
foreach ($arch in $targets) {
    $successful = @($jobs | Where-Object {
        $_.name -ceq "DpRelease ($arch)" -and $_.head_sha -ceq $revision -and $_.conclusion -ceq 'success'
    })
    if ($successful.Count -ne 1) { throw "Expected one successful $arch build at $revision" }
    $dir = "$out/bullet-dp-macos-$arch"
    & gh run download $RunId --repo $repo --name "bullet-dp-macos-$arch" --dir $dir
    if ($LASTEXITCODE) { throw "Cannot download $arch artifact" }
    $lib = "$dir/libbulletjme.dylib"
    $hash = (Get-FileHash -LiteralPath $lib -Algorithm SHA256).Hash.ToLowerInvariant()
    if ((Get-Content -LiteralPath "$dir/revision" -Raw).Trim() -cne $revision -or
        (Get-Content -LiteralPath "$dir/sha256" -Raw).Trim() -cne "$hash  libbulletjme.dylib") {
        throw "Artifact metadata mismatch for $arch"
    }
    # Thin, little-endian mach_header_64 with filetype MH_DYLIB.
    $bytes = [IO.File]::ReadAllBytes($lib)
    if ($bytes.Length -lt 32 -or [BitConverter]::ToInt32($bytes, 0) -ne 0xfeedfacf -or
        [BitConverter]::ToInt32($bytes, 4) -ne $cpus[$arch] -or [BitConverter]::ToInt32($bytes, 12) -ne 6) {
        throw "Expected a macOS $arch Mach-O dynamic library"
    }
    $relative = "natives/bullet_dp/macos/$arch/libbulletjme.dylib"
    $pattern = '^[a-f0-9]{64}  ' + [regex]::Escape($relative) + '$'
    if (@($lines -cmatch $pattern).Count -ne 1) { throw "Invalid $arch checksum entry" }
    $lines = $lines -creplace $pattern, "$hash  $relative"
    $libraries[$relative] = $lib
    Write-Output "$hash  $lib"
}

if ($Install) {
    foreach ($relative in $libraries.Keys) {
        Copy-Item -LiteralPath $libraries[$relative] -Destination "$spark/src/main/resources/$relative" -Force
    }
    [IO.File]::WriteAllText($manifest, ($lines -join "`n") + "`n", [Text.UTF8Encoding]::new($false))
}
