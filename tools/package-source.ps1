$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
. (Join-Path $PSScriptRoot 'hub-build-common.ps1')
$version = Get-HubVersion $root
$dist = Join-Path $root 'dist'
New-Item -ItemType Directory -Force -Path $dist | Out-Null
Add-Type -AssemblyName System.IO.Compression
Add-Type -AssemblyName System.IO.Compression.FileSystem
$output = Join-Path $dist ('VR-Mods-Hub-' + $version.Name + '-source.zip')
$files = @('README.md','BUILD.cmd','.gitignore','version.properties','settings.gradle','build.gradle','gradle.properties','app\build.gradle') | ForEach-Object { Get-Item -LiteralPath (Join-Path $root $_) }
foreach ($folder in @('app\src','app\libs','deps','third_party','docs','tests','tools')) {
    $files += Get-ChildItem -LiteralPath (Join-Path $root $folder) -File -Recurse
}
$stream = [IO.File]::Open($output,[IO.FileMode]::Create)
$zip = New-Object IO.Compression.ZipArchive($stream,[IO.Compression.ZipArchiveMode]::Create)
try {
    foreach ($file in $files) {
        $relative = $file.FullName.Substring($root.Length+1).Replace('\','/')
        if ($relative -match '(^|/)(\.local|work|dist|build|\.git)(/|$)' -or $relative -match '\.(keystore|jks|p12|pfx|pem|password)$') { throw "Unexpected private/build file: $relative" }
        [IO.Compression.ZipFileExtensions]::CreateEntryFromFile($zip,$file.FullName,('VR-Mods-Hub/'+$relative),[IO.Compression.CompressionLevel]::Optimal) | Out-Null
    }
} finally { $zip.Dispose(); $stream.Dispose() }
$digest = (Get-FileHash -LiteralPath $output -Algorithm SHA256).Hash.ToLowerInvariant()
[IO.File]::WriteAllText(($output + '.sha256'), ($digest + '  ' + [IO.Path]::GetFileName($output) + "`n"), [Text.UTF8Encoding]::new($false))
Write-Output "Source archive: $output ($($files.Count) files)"
