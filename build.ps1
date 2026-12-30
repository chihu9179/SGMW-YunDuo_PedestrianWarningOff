# Windows 版编译脚本（不需要 Gradle），流程与 build.sh 相同：
# javac -> d8 -> aapt2 -> zipalign -> apksigner
# 用法：先设置 JAVA_HOME（JDK 17）和 ANDROID_HOME（Android SDK，含 platforms;android-33、build-tools;34.0.0），
# 然后执行  powershell -ExecutionPolicy Bypass -File .\build.ps1
param(
    [string]$JavaHome = $env:JAVA_HOME,
    [string]$AndroidHome = $env:ANDROID_HOME,
    [string]$BuildToolsVersion = "34.0.0",
    [string]$Platform = "android-33"
)

$ErrorActionPreference = "Stop"
$here = Split-Path -Parent $MyInvocation.MyCommand.Path

if (-not $JavaHome) { throw "请先设置 JAVA_HOME（JDK 17）" }
if (-not $AndroidHome) { throw "请先设置 ANDROID_HOME（Android SDK）" }

$javaBin = Join-Path $JavaHome "bin"
$env:JAVA_HOME = $JavaHome
$env:PATH = "$javaBin;$env:PATH"

$bt = Join-Path $AndroidHome "build-tools\$BuildToolsVersion"
$androidJar = Join-Path $AndroidHome "platforms\$Platform\android.jar"
$out = Join-Path $here "build"
$keystore = Join-Path $here "release.keystore"
$apk = Join-Path $here "YunduoPedestrianWarningOff.apk"

if (-not (Test-Path $androidJar)) { throw "找不到 $androidJar" }
if (-not (Test-Path (Join-Path $bt "d8.bat"))) { throw "找不到 $bt\d8.bat" }

if (Test-Path $out) { Remove-Item -Recurse -Force $out }
New-Item -ItemType Directory -Force -Path (Join-Path $out "classes"), (Join-Path $out "dex") | Out-Null

$sources = Get-ChildItem (Join-Path $here "src") -Recurse -Filter *.java | ForEach-Object { $_.FullName }
& (Join-Path $javaBin "javac.exe") -source 11 -target 11 -encoding UTF-8 -Xlint:-options `
    -classpath $androidJar -d (Join-Path $out "classes") @sources
if ($LASTEXITCODE -ne 0) { throw "javac 失败" }

$classes = Get-ChildItem (Join-Path $out "classes") -Recurse -Filter *.class | ForEach-Object { $_.FullName }
& (Join-Path $bt "d8.bat") --min-api 28 --lib $androidJar --output (Join-Path $out "dex") @classes
if ($LASTEXITCODE -ne 0) { throw "d8 失败" }

& (Join-Path $bt "aapt2.exe") link -o (Join-Path $out "unsigned.apk") -I $androidJar `
    --manifest (Join-Path $here "AndroidManifest.xml")
if ($LASTEXITCODE -ne 0) { throw "aapt2 link 失败" }

Add-Type -AssemblyName System.IO.Compression.FileSystem
$zip = [System.IO.Compression.ZipFile]::Open((Join-Path $out "unsigned.apk"), "Update")
[System.IO.Compression.ZipFileExtensions]::CreateEntryFromFile(
    $zip, (Join-Path $out "dex\classes.dex"), "classes.dex", "Optimal") | Out-Null
$zip.Dispose()

& (Join-Path $bt "zipalign.exe") -f -p 4 (Join-Path $out "unsigned.apk") (Join-Path $out "aligned.apk")
if ($LASTEXITCODE -ne 0) { throw "zipalign 失败" }

if (-not (Test-Path $keystore)) {
    & (Join-Path $javaBin "keytool.exe") -genkeypair -keystore $keystore -alias pwoff -keyalg RSA -keysize 2048 `
        -validity 36500 -storepass pwoffpass -keypass pwoffpass -dname "CN=YunduoPedestrianWarningOff"
    if ($LASTEXITCODE -ne 0) { throw "keytool 失败" }
}

& (Join-Path $bt "apksigner.bat") sign --ks $keystore --ks-key-alias pwoff `
    --ks-pass pass:pwoffpass --key-pass pass:pwoffpass `
    --v1-signing-enabled false --v2-signing-enabled true --v3-signing-enabled true `
    --out $apk (Join-Path $out "aligned.apk")
if ($LASTEXITCODE -ne 0) { throw "apksigner 失败" }

Write-Host "Built $apk"
