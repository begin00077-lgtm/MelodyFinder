# MelodyFinder build (offline: kotlinc -> d8 -> aapt2 -> zipalign -> apksigner)
# usage: powershell -NoProfile -ExecutionPolicy Bypass -File build.ps1
$ErrorActionPreference = 'Continue'
function Check($code, $msg) { if ($code -ne 0) { throw $msg } }
$root = 'F:\DeepSeekHarness\default-workspace'
$proj = "$root\melodyfinder"
$tools = "$root\tools"
$jdk = "$tools\jdk"
$bt  = "$tools\build-tools\android-14"
$jar = "$tools\platform\android-34\android.jar"
$lib = "$proj\build\libs"
$out = "$proj\build\out"

$env:JAVA_HOME = $jdk
$env:PATH = "$jdk\bin;$env:PATH"
$env:TMP = "$root\tmp"; $env:TEMP = $env:TMP
$env:JAVA_TOOL_OPTIONS = "-Duser.language=en -Duser.country=US"

New-Item -ItemType Directory -Force -Path $out,"$out\gen","$out\classes","$out\dex" | Out-Null
Remove-Item "$out\classes\*" -Recurse -Force -ErrorAction SilentlyContinue

Write-Host "[1/6] aapt2 compile + link (aapt2 compile+link)"
& "$bt\aapt2.exe" compile --dir "$proj\res" -o "$out\res.zip" 2>&1 | Out-Null
Check $LASTEXITCODE "aapt2 compile failed"
& "$bt\aapt2.exe" link -o "$out\base.apk" -I $jar --manifest "$proj\AndroidManifest.xml" `
    -R "$out\res.zip" --java "$out\gen" --min-sdk-version 24 --target-sdk-version 34 `
    --version-code 5 --version-name 2.0 --auto-add-overlay 2>&1 | Out-Null
Check $LASTEXITCODE "aapt2 link failed"

Write-Host "[2/6] compile kotlin + R.java"
$kcp = (@('kotlin-compiler-embeddable.jar','kotlin-stdlib.jar','kotlin-script-runtime.jar',
          'kotlin-reflect.jar','kotlin-daemon.jar','trove4j.jar','coroutines.jar','okio.jar','annotations.jar') |
        ForEach-Object { "$lib\$_" }) -join ';'
$deps = (@("$lib\okhttp.jar","$lib\okio.jar","$lib\coroutines.jar","$lib\kotlin-stdlib.jar","$lib\jump3r.jar") +
         $jar) -join ';'
$ktFiles = Get-ChildItem "$proj\src" -Recurse -Filter *.kt | ForEach-Object { $_.FullName }
$javaFiles = Get-ChildItem "$out\gen" -Recurse -Filter *.java | ForEach-Object { $_.FullName }
Write-Host "  kotlin: $($ktFiles.Count) files, java(R): $($javaFiles.Count) files"
$argFile = "$out\kotlinc.args"
$sb = New-Object System.Text.StringBuilder
[void]$sb.AppendLine("-no-stdlib")
[void]$sb.AppendLine("-kotlin-home `"" + ($lib -replace '\\','/' ) + "`"")
[void]$sb.AppendLine("-jvm-target 17")
[void]$sb.AppendLine("-nowarn")

[void]$sb.AppendLine("-classpath `"" + ($deps -replace '\\','/' ) + "`"")
[void]$sb.AppendLine("-d `"" + (("$out\classes") -replace '\\','/' ) + "`"")
foreach ($f in $ktFiles) { [void]$sb.AppendLine("`"" + ($f -replace '\\','/' ) + "`"") }
foreach ($f in $javaFiles) { [void]$sb.AppendLine("`"" + ($f -replace '\\','/' ) + "`"") }
[IO.File]::WriteAllText($argFile, $sb.ToString(), (New-Object Text.UTF8Encoding($false)))
& "$jdk\bin\java.exe" -cp $kcp org.jetbrains.kotlin.cli.jvm.K2JVMCompiler "@$argFile"
Check $LASTEXITCODE "kotlinc failed"

Write-Host "[3/6] d8 (dex)"
$classes = Get-ChildItem "$out\classes" -Recurse -Filter *.class | ForEach-Object { $_.FullName }
$allJars = (@("$lib\okhttp.jar","$lib\okio.jar","$lib\coroutines.jar","$lib\kotlin-stdlib.jar","$lib\jump3r.jar") +
            (Get-ChildItem "$lib" -Filter '*.jar' | Where-Object { $_.Name -notin
              @('kotlin-compiler-embeddable.jar','kotlin-script-runtime.jar','kotlin-reflect.jar',
                'kotlin-daemon.jar','trove4j.jar') } | ForEach-Object { $_.FullName })) |
           Select-Object -Unique
& "$bt\d8.bat" --min-api 24 --release --output "$out\dex" --lib $jar `
    @classes @allJars 2>&1 | Out-Null
Check $LASTEXITCODE "d8 failed"

Write-Host "[4/6] merge dex into apk"
Add-Type -AssemblyName System.IO.Compression.FileSystem
Copy-Item "$out\base.apk" "$out\unsigned.apk" -Force
$zip = [System.IO.Compression.ZipFile]::Open("$out\unsigned.apk", 'Update')
foreach ($df in (Get-ChildItem "$out\dex" -Filter 'classes*.dex')) {
    $entry = $zip.CreateEntry($df.Name, [System.IO.Compression.CompressionLevel]::NoCompression)
    $es = $entry.Open()
    $fs = [System.IO.File]::OpenRead($df.FullName)
    $fs.CopyTo($es)
    $fs.Close(); $es.Close()
}
$zip.Dispose()
$apkSize = (Get-Item "$out\unsigned.apk").Length
Write-Host "  unsigned.apk: $([math]::Round($apkSize/1MB,2)) MB"
if ($apkSize -lt 1MB) { throw "apk too small, dex merge failed" }

Write-Host "[5/6] zipalign"
& "$bt\zipalign.exe" -f -p 4 "$out\unsigned.apk" "$out\aligned.apk" 2>&1 | Out-Null
Check $LASTEXITCODE "zipalign failed"

Write-Host "[6/6] sign"
$ks = "$proj\keystore\melodyfinder.p12"
if (-not (Test-Path $ks)) {
    New-Item -ItemType Directory -Force -Path (Split-Path $ks) | Out-Null
    & "$jdk\bin\keytool.exe" -genkeypair -v -keystore $ks -storetype PKCS12 `
        -alias melodyfinder -keyalg RSA -keysize 2048 -validity 10000 `
        -storepass melody123 -keypass melody123 `
        -dname "CN=MelodyFinder, O=DSH, C=CN"
    Check $LASTEXITCODE "keystore gen failed"
}
& "$bt\apksigner.bat" sign --ks $ks --ks-key-alias melodyfinder `
    --ks-pass pass:melody123 --key-pass pass:melody123 `
    --out "$proj\build\melodyfinder-2.0.apk" "$out\aligned.apk" 2>&1 | Out-Null
Check $LASTEXITCODE "sign failed"

$finalApk = Get-Item "$proj\build\melodyfinder-2.0.apk"
Write-Host ""
Write-Host "APK: $($finalApk.FullName)"
Write-Host "size: $([math]::Round($finalApk.Length/1MB,2)) MB"
