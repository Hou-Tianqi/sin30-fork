param([switch]$Clean, [string]$DistDir, [switch]$SkipZkm, [switch]$SkipNativeTests)

$ErrorActionPreference = 'Stop'
$previousJavaHome = $env:JAVA_HOME

# JDK 17 is required (jni.h / jvmti.h). JAVA_HOME wins; otherwise a JDK dropped
# into .dependencies/ next to this script is used.
$javaHome = if ($env:JAVA_HOME -and (Test-Path -LiteralPath (Join-Path $env:JAVA_HOME 'bin/java.exe'))) {
    $env:JAVA_HOME
} else {
    Join-Path $PSScriptRoot '.dependencies/temurin-17.0.20+8'
}
if (-not (Test-Path -LiteralPath (Join-Path $javaHome 'bin/java.exe'))) {
    throw "Java 17 not found. Set JAVA_HOME to a JDK 17 install (looked in: $javaHome)"
}

Push-Location $PSScriptRoot
try {
    $env:JAVA_HOME = $javaHome
    # Distribution folder. Defaults to build/dist.
    $distPath = if ($DistDir) { $DistDir } else { 'build/dist' }
    if (-not [IO.Path]::IsPathRooted($distPath)) { $distPath = Join-Path $PSScriptRoot $distPath }
    $distPath = [IO.Path]::GetFullPath($distPath)
    $distLeaf = Split-Path $distPath -Leaf
    & "$javaHome/bin/java.exe" -version

    $tasks = @('--no-daemon')
    if ($Clean) { $tasks += 'clean' }
    # 'dll' drives the whole artifact chain: obfuscate -> verify payload ->
    # stage native jar -> CMake buildNative -> packageDist -> <dist folder>.
    # This tree has no loader sub-project, so that is the only variant.
    $tasks += 'dll'
    $tasks += "-Psin30DistDir=$($distPath.Replace('\', '/'))"
    if ($SkipZkm) {
        # ZKM lives outside the tree (../obf), so a machine that only has this
        # repository - CI above all - builds the diagnostic payload at the
        # ASM-randomized stage instead. Same jar + dll shape, no ZKM step.
        $tasks += '-Psin30Zkm=off'
        Write-Output 'Payload mode: ASM randomization only (-SkipZkm; ZKM skipped)'
    } else {
        Write-Output 'Payload mode: ASM -> ZKM27 -> verified obfuscated JAR'
    }
    & '.\gradlew.bat' @tasks
    if ($LASTEXITCODE -ne 0) { throw "Gradle failed with exit code $LASTEXITCODE" }

    # The module inventory is produced by a static scan of the source tree, so
    # artifact verification stays independent of the Gradle test source set.
    & (Join-Path $PSScriptRoot 'tools/Generate-ModuleInventory.ps1')
    if ($LASTEXITCODE -ne 0) { throw 'Module inventory generation failed' }

    # packageDist runs inside the gradle step, before this inventory exists, so
    # the copy that landed in the distribution would be one build behind.
    Copy-Item -LiteralPath 'build/verification/module-inventory.json' `
        -Destination (Join-Path $distPath 'module-inventory.json') -Force

    # Sin30HardwareTests asserts real registry/WMI values and needs a live
    # OpenGL context, so it only passes on a genuine desktop. A CI runner has
    # neither; the build still compiles the DLL (the point of the run) and
    # Verify-Artifacts proves the shipped bytes afterwards.
    if ($SkipNativeTests) {
        Write-Output 'Skipping ctest (-SkipNativeTests; needs a real GPU/WMI host)'
    } else {
        $ctest = 'ctest.exe'
        $cache = Get-Content -LiteralPath 'native/build/CMakeCache.txt'
        $cmakeLine = $cache | Where-Object { $_ -like 'CMAKE_COMMAND:INTERNAL=*' } | Select-Object -First 1
        if ($cmakeLine) { $ctest = Join-Path (Split-Path $cmakeLine.Substring($cmakeLine.IndexOf('=') + 1) -Parent) 'ctest.exe' }
        & $ctest --test-dir native/build -C Release --output-on-failure
        if ($LASTEXITCODE -ne 0) { throw 'Native tests failed' }
    }

    $verification = & (Join-Path $PSScriptRoot 'Verify-Artifacts.ps1') -Dist $distPath
    if ($LASTEXITCODE -ne 0) { throw 'Artifact verification failed' }
    $report = $verification | ConvertFrom-Json

    $verification | Set-Content -LiteralPath (Join-Path $distPath 'verification.json') -Encoding UTF8
    $verification | Set-Content -LiteralPath 'build/verification/artifacts.json' -Encoding UTF8
    Write-Output $report

    $artifactName = 'sin30' + [char]0x00b0
    $zipSuffix = if ($distLeaf -eq 'dist') { '' } else { '-' + $distLeaf }
    $zipPath = "build/$artifactName-Windows-x64$zipSuffix.zip"
    Compress-Archive -LiteralPath @(Get-ChildItem -LiteralPath $distPath -File | Select-Object -ExpandProperty FullName) `
        -DestinationPath $zipPath -Force
    # Keep the shipped bytes free of the Internet zone mark so SmartScreen does
    # not complain when the package is unpacked on another machine.
    Get-ChildItem -LiteralPath $distPath -File | Unblock-File -ErrorAction SilentlyContinue
    Unblock-File -LiteralPath $zipPath -ErrorAction SilentlyContinue
    Write-Output "Distribution: $distPath"
    Write-Output "Archive     : $zipPath"
} finally {
    $env:JAVA_HOME = $previousJavaHome
    Pop-Location
}
