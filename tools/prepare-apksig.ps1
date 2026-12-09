param([string]$Sdk='C:\Dev\android-toolchain\sdk')
$ErrorActionPreference='Stop'
$root=Split-Path -Parent $PSScriptRoot
Add-Type -AssemblyName System.IO.Compression
Add-Type -AssemblyName System.IO.Compression.FileSystem
$source=[IO.Compression.ZipFile]::OpenRead((Join-Path $Sdk 'build-tools\35.0.0\lib\apksigner.jar'))
$path=Join-Path $root 'app\libs\apksig-35.0.0.jar'
$stream=[IO.File]::Open($path,[IO.FileMode]::Create)
$target=New-Object IO.Compression.ZipArchive($stream,[IO.Compression.ZipArchiveMode]::Create)
try {
    foreach($entry in $source.Entries) {
        if($entry.FullName.StartsWith('com/android/apksig/') -and $entry.Name) {
            $copy=$target.CreateEntry($entry.FullName);$input=$entry.Open();$output=$copy.Open()
            try{$input.CopyTo($output)}finally{$input.Dispose();$output.Dispose()}
        }
    }
}finally{$source.Dispose();$target.Dispose();$stream.Dispose()}
Write-Output 'Prepared Android apksig library only; desktop CLI and duplicate Conscrypt classes excluded.'
