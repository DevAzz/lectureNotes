param(
    [switch]$AppImage,
    [switch]$Msi,
    [ValidatePattern('^[1-9][0-9]*\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)$')]
    [string]$AppVersion = '1.0.0'
)

$ErrorActionPreference = 'Stop'
$project = Split-Path -Parent $PSScriptRoot
$output = Join-Path $project 'target'
$appInput = Join-Path $output 'standalone-runtime'
if ($Msi) {
    $appInput = Join-Path $output ('installer-input/' + [guid]::NewGuid().ToString('N'))
}
$libraries = Join-Path $appInput 'lib'
New-Item -ItemType Directory -Path $appInput,$libraries -Force | Out-Null

& (Join-Path $PSScriptRoot 'build-audio.ps1') | Out-Null
$mavenOptions = @('-B', '-ntp', '--file', (Join-Path $project 'pom.xml'), '-DskipTests')
if ($Msi) { $mavenOptions += "-Dlecturenotes.runtime.dependencies=$libraries" }
& mvn @mavenOptions package | Out-Host
if ($LASTEXITCODE -ne 0) { throw "Maven build failed ($LASTEXITCODE)." }

$jar = Join-Path $appInput 'lecture-notes.jar'
Copy-Item -LiteralPath (Join-Path $output 'lectureNotes-1.0-SNAPSHOT.jar') -Destination $jar
if (-not $Msi) {
    Get-ChildItem -LiteralPath (Join-Path $output 'lib') -Filter '*.jar' |
        Copy-Item -Destination $libraries
}
Copy-Item -LiteralPath (Join-Path $output 'native/audio-capture.exe') -Destination $appInput
& (Join-Path $PSScriptRoot 'build-whisper.ps1') -Destination (Join-Path $appInput 'whisper')
& (Join-Path $PSScriptRoot 'build-diarization.ps1') -Destination (Join-Path $appInput 'diarization')
$fxModules = 'javafx.controls,javafx.media'
$nativeAccess = '--enable-native-access=javafx.graphics,javafx.media,ALL-UNNAMED'
& java --module-path $libraries --add-modules $fxModules "$nativeAccess,org.xerial.sqlitejdbc" -jar $jar --check
if ($LASTEXITCODE -ne 0) { throw "JAR startup check failed ($LASTEXITCODE)." }

if ($AppImage -or $Msi) {
    $distribution = Join-Path $output ('dist/' + (Get-Date -Format 'yyyyMMdd-HHmmss-fff'))
    New-Item -ItemType Directory -Path $distribution -Force | Out-Null
    $javafxJars = Get-ChildItem -LiteralPath $libraries -Filter 'javafx-*-win.jar' | ForEach-Object FullName
    $jdkBin = Split-Path -Parent (Get-Command jpackage).Source
    $jdkModules = Join-Path (Split-Path -Parent $jdkBin) 'jmods'
    $modulePath = (@($jdkModules) + @($javafxJars)) -join [IO.Path]::PathSeparator
    $appName = 'RecordNotes'
    $packageOptions = @('--type', 'app-image', '--name', $appName, '--dest', $distribution,
        '--app-version', $AppVersion, '--input', $appInput, '--main-jar', 'lecture-notes.jar',
        '--main-class', 'org.example.Main', '--module-path', $modulePath,
        '--add-modules', "java.desktop,java.net.http,java.sql,jdk.crypto.ec,jdk.zipfs,$fxModules",
        '--java-options', "--add-modules=$fxModules", '--java-options', $nativeAccess)
    & jpackage @packageOptions
    if ($LASTEXITCODE -ne 0) { throw "Windows packaging failed ($LASTEXITCODE)." }
    $launcher = Join-Path $distribution "$appName/$appName.exe"
    $check = Start-Process -FilePath $launcher -ArgumentList '--check' -WindowStyle Hidden -Wait -PassThru
    if ($check.ExitCode -ne 0) { throw "Packaged application startup check failed ($($check.ExitCode))." }
    if ($AppImage) { Get-Item -LiteralPath $launcher }

    if ($Msi) {
        $image = Split-Path -Parent $launcher
        & jpackage --type msi --name $appName --app-version $AppVersion --app-image $image --dest $distribution `
            --win-per-user-install --win-menu --win-menu-group $appName `
            --win-upgrade-uuid '88eaf934-c0d5-4e2b-a84e-4dbdc777f41b'
        if ($LASTEXITCODE -ne 0) { throw "Windows MSI packaging failed ($LASTEXITCODE)." }
        Get-Item -LiteralPath (Join-Path $distribution "$appName-$AppVersion.msi")
    }
}
