[CmdletBinding()]
param([Parameter(Mandatory)][string]$Apk)
$ErrorActionPreference = 'Stop'
$project = (Get-Item -LiteralPath (Split-Path $PSScriptRoot -Parent)).FullName
$store = Join-Path $project '.artifacts'
$sdk = $env:ANDROID_HOME
if (!$sdk) { $sdk = $env:ANDROID_SDK_ROOT }
if (!$sdk) { $sdk = Join-Path $env:LOCALAPPDATA 'Android/Sdk' }
$tools = Get-ChildItem -Directory -LiteralPath (Join-Path $sdk 'build-tools') |
    Where-Object { $_.Name -match '^\d+\.\d+\.\d+$' } |
    Sort-Object { [version]$_.Name } -Descending | Select-Object -First 1
if (!$tools) { throw 'Android SDK build-tools missing' }

function Get-ApkPackage([string]$Path) {
    $badging = & (Join-Path $tools.FullName 'aapt.exe') dump badging $Path
    if ($LASTEXITCODE -ne 0) { throw "Cannot read APK metadata: $Path" }
    $line = $badging | Where-Object { $_ -like 'package: *' } | Select-Object -First 1
    if ($line -notmatch "^package: name='([^']+)' versionCode='(\d+)'") { throw "Invalid APK metadata: $Path" }
    [pscustomobject]@{ Id = $Matches[1]; Code = [long]$Matches[2] }
}

function Assert-StorePath([string]$Path) {
    $full = [IO.Path]::GetFullPath($Path)
    if ($full -ne $store -and !$full.StartsWith($store + [IO.Path]::DirectorySeparatorChar, [StringComparison]::OrdinalIgnoreCase)) {
        throw "Outside APK store: $Path"
    }
    for ($p = $full; $p; $p = [IO.Path]::GetDirectoryName($p)) {
        if ([IO.File]::Exists($p) -or [IO.Directory]::Exists($p)) {
            if ([IO.File]::GetAttributes($p) -band [IO.FileAttributes]::ReparsePoint) { throw "Redirected APK store path: $p" }
        }
    }
}

$inputFile = Get-Item -LiteralPath $Apk
if ($inputFile.PSIsContainer -or $inputFile.Extension -ne '.apk') { throw 'Supply the accepted APK file' }
Assert-StorePath $store
[void][IO.Directory]::CreateDirectory($store)
$lockPath = Join-Path $store '.accept-apk.lock'
Assert-StorePath $lockPath
$lock = [IO.File]::Open($lockPath, 'OpenOrCreate', 'ReadWrite', 'None')
try {
    $hash = (Get-FileHash -LiteralPath $inputFile.FullName).Hash
    & (Join-Path $tools.FullName 'apksigner.bat') verify --print-certs $inputFile.FullName
    if ($LASTEXITCODE -ne 0) { throw 'APK signature verification failed' }
    $accepted = Get-ApkPackage $inputFile.FullName
    if ($accepted.Id -ne 'com.cmts.mobile') { throw "Unexpected application: $($accepted.Id)" }
    $obsolete = @()
    $current = $null
    foreach ($scope in 'release','verification') {
        $directory = Join-Path $store $scope
        Assert-StorePath $directory
        if (!(Test-Path -LiteralPath $directory)) { continue }
        $pending = [Collections.Generic.Stack[IO.DirectoryInfo]]::new()
        $pending.Push((Get-Item -LiteralPath $directory))
        while ($pending.Count) {
            foreach ($item in $pending.Pop().EnumerateFileSystemInfos()) {
                if ($item.Attributes -band [IO.FileAttributes]::ReparsePoint) { throw "Redirected entry: $($item.FullName)" }
                if ($item -is [IO.DirectoryInfo]) { $pending.Push($item); continue }
                if ($item.Extension -ne '.apk') { continue }
                $package = Get-ApkPackage $item.FullName
                if ($package.Id -ne $accepted.Id) { continue }
                if ($package.Code -gt $accepted.Code) { throw "Newer APK exists: $($item.FullName)" }
                if (!$current -and (Get-FileHash -LiteralPath $item.FullName).Hash -eq $hash) {
                    $current = $item.FullName
                } else { $obsolete += $item.FullName }
            }
        }
    }
    if (!$current) {
        $release = Join-Path $store 'release'
        Assert-StorePath $release
        [void][IO.Directory]::CreateDirectory($release)
        $current = Join-Path $release "cmts-$($accepted.Code)-$hash.apk"
        $temp = Join-Path $release ('.incoming-' + [guid]::NewGuid().ToString('N'))
        try {
            [IO.File]::Copy($inputFile.FullName, $temp)
            if ((Get-FileHash -LiteralPath $temp).Hash -ne $hash) { throw 'Accepted APK changed during publication' }
            [IO.File]::Move($temp, $current)
        } finally {
            if ([IO.File]::Exists($temp)) { [IO.File]::Delete($temp) }
        }
    }
    if ((Get-FileHash -LiteralPath $current).Hash -ne $hash) { throw 'Stored APK digest mismatch' }
    foreach ($path in $obsolete) {
        Assert-StorePath $path
        Remove-Item -LiteralPath $path -Force
    }
    Write-Output "Accepted $current (SHA-256 $hash); retired $($obsolete.Count) APK(s)."
} finally { $lock.Dispose() }
