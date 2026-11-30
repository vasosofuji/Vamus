# Ship an update: build the signed APK and publish it as a GitHub release.
#
#   1. Bump versionName in app/build.gradle (versionCode follows automatically).
#   2. Run:  .\release.ps1 -Notes "What changed"
#
# The publish-update workflow then rewrites update.json, and installed apps
# offer the update next time they are opened.
param(
    [string]$Notes = ""
)
$ErrorActionPreference = 'Stop'
Set-Location $PSScriptRoot

$match = Select-String -Path app/build.gradle -Pattern 'versionName "(\d+\.\d+\.\d+)"'
if (-not $match) { throw 'versionName "x.y.z" not found in app/build.gradle' }
$version = $match.Matches[0].Groups[1].Value
$tag = "v$version"

gh release view $tag *> $null
if ($LASTEXITCODE -eq 0) { throw "Release $tag already exists. Bump versionName first." }

# This Gradle version can't run on the default JDK 25; use the installed JDK 17.
$jdk17 = 'C:\Program Files\Microsoft\jdk-17.0.19.10-hotspot'
if (Test-Path $jdk17) { $env:JAVA_HOME = $jdk17 }

& .\gradlew.bat :app:assembleRelease
if ($LASTEXITCODE -ne 0) { throw 'Gradle build failed' }

# The build dir is relocated off the project tree (see build.gradle).
$built = 'C:/Users/matej/.vamus_build/app/outputs/apk/release/app-release.apk'
$apk = "vamus-$version.apk"
Copy-Item $built $apk -Force

if ($Notes) {
    gh release create $tag $apk --title "Vamus $version" --notes $Notes
} else {
    gh release create $tag $apk --title "Vamus $version" --generate-notes
}
if ($LASTEXITCODE -ne 0) { throw 'gh release create failed' }
Write-Host "Published $tag. update.json will follow in a minute (Actions tab)."
