<#
.SYNOPSIS
    Builds the signed release APK of the fork and publishes it as a GitHub release
    (for Obtainium updates).

.DESCRIPTION
    1. Reads appVersionName from build.gradle.kts (bump it and commit BEFORE running).
    2. Builds assembleRelease, signed with the keystore described in -SigningProps.
    3. Verifies the APK signature.
    4. Pushes the current branch, creates tag v<version> and a GitHub release with the APK.

.EXAMPLE
    pwsh fork/Publish-Release.ps1 -Notes "Thumbnail cache"
#>
param(
    [Parameter(Mandatory)] [string] $Notes,
    [string] $SigningProps = 'D:\Claude\Auth\CifsDocumentsProvider-release.props',
    [string] $JavaHome = 'C:\Program Files\Microsoft\jdk-21.0.13.103-hotspot',
    [string] $SdkDir = 'C:\Android\Sdk',
    [switch] $BuildOnly
)
$ErrorActionPreference = 'Stop'
$root = Split-Path $PSScriptRoot -Parent
Set-Location $root

if (-not (Test-Path $SigningProps)) { throw "Signing props not found: $SigningProps" }

$gradleText = Get-Content (Join-Path $root 'build.gradle.kts') -Raw
if ($gradleText -notmatch 'val appVersionName by extra \("([^"]+)"\)') { throw 'appVersionName not found' }
$version = $Matches[1]
$tag = "v$version"
Write-Host "Version: $version"

if (-not $BuildOnly) {
    $dirty = git status --porcelain
    if ($dirty) { throw "Working tree not clean - commit first:`n$dirty" }
    if (git tag --list $tag) { throw "Tag $tag already exists - bump appVersionName" }
}

$env:JAVA_HOME = $JavaHome
$env:ANDROID_HOME = $SdkDir
# stop running daemons, they may lock build output (clean fails otherwise)
& (Join-Path $root 'gradlew.bat') --stop | Out-Null
& (Join-Path $root 'gradlew.bat') clean assembleRelease --no-daemon "-PsigningProps=$SigningProps"
if ($LASTEXITCODE -ne 0) { throw 'Gradle build failed' }

$apk = Get-ChildItem (Join-Path $root 'app\build\outputs\apk\release') -Filter '*.apk' | Select-Object -First 1
if (-not $apk) { throw 'Release APK not found' }

$buildTools = Get-ChildItem (Join-Path $SdkDir 'build-tools') -Directory | Sort-Object Name -Descending | Select-Object -First 1
& (Join-Path $buildTools.FullName 'apksigner.bat') verify --print-certs $apk.FullName
if ($LASTEXITCODE -ne 0) { throw 'APK signature verification failed' }

$outDir = Join-Path $root 'publish'
New-Item -ItemType Directory -Force $outDir | Out-Null
$target = Join-Path $outDir ("CIFSDocumentsProvider-Cache-$version.apk")
Copy-Item $apk.FullName $target -Force
Write-Host "APK: $target"

if ($BuildOnly) { return }

$branch = git branch --show-current
git push origin $branch
if ($LASTEXITCODE -ne 0) { throw 'git push failed' }
git tag $tag
git push origin $tag
if ($LASTEXITCODE -ne 0) { throw 'git push tag failed' }

gh release create $tag $target --repo temak1238/cifs-documents-provider --title "$version" --notes $Notes
if ($LASTEXITCODE -ne 0) { throw 'gh release create failed' }
Write-Host "Released $tag"
