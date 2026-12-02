# Runs all unit tests (config regression, read-source/session/simulator tests, and R400 Msg6CTagFieldConfig tests).
#
#   powershell -ExecutionPolicy Bypass -File tests\run-unit-tests.ps1

. (Join-Path $PSScriptRoot '..\scripts\windows\common.ps1')

$repoRoot = Get-RepoRoot
$javac = Get-JavaTool -Name 'javac'
$java = Get-JavaTool -Name 'java'
$sdkClassPath = Get-SdkClassPath

Write-Host "=== Running existing config regression tests ==="
& (Join-Path $PSScriptRoot 'run-config-tests.ps1')

$testRoot = Join-Path ([System.IO.Path]::GetTempPath()) ('rfid-unit-test-' + [guid]::NewGuid())
$classes = Join-Path $testRoot 'classes'
$emptyWorkDir = Join-Path $testRoot 'empty'
New-Item -ItemType Directory -Path $classes, $emptyWorkDir | Out-Null

$savedEnv = @{}
$envVarsToClear = @(
    'SEND_READ_SOURCES', 'READER_ID', 'READER_MODE', 'READER_HOST', 'READER_PORT',
    'READER_NAME', 'READER_ANTENNAS', 'MIDDLEWARE_BASE_URL', 'MIDDLEWARE_API_KEY',
    'SIMULATOR_TAG_COUNT', 'SIMULATOR_INTERVAL_MS', 'EPC_BATCH_SIZE', 'EPC_FLUSH_INTERVAL_MS'
)
foreach ($name in $envVarsToClear) {
    $savedEnv[$name] = [Environment]::GetEnvironmentVariable($name, 'Process')
    [Environment]::SetEnvironmentVariable($name, $null, 'Process')
}

try {
    $srcFiles = Get-ChildItem -Path (Join-Path $repoRoot 'src') -Filter '*.java' -Recurse | ForEach-Object { $_.FullName }
    $testFiles = @(
        (Join-Path $repoRoot 'tests\ReadSourcesTest.java'),
        (Join-Path $repoRoot 'tests\R400TagFieldConfigTest.java')
    )
    $sourceList = Join-Path $testRoot 'sources.txt'
    [System.IO.File]::WriteAllLines($sourceList, [string[]]($srcFiles + $testFiles))

    & $javac -encoding UTF-8 -d $classes -cp $sdkClassPath "@$sourceList"
    if ($LASTEXITCODE -ne 0) {
        throw 'Unit test compilation failed'
    }

    Push-Location $emptyWorkDir
    try {
        Write-Host "=== Running ReadSourcesTest ==="
        & $java '-Dfile.encoding=UTF-8' -cp $classes com.geoplan.rfid.agent.scan.ReadSourcesTest
        if ($LASTEXITCODE -ne 0) {
            throw 'ReadSourcesTest failed'
        }

        Write-Host "=== Running R400TagFieldConfigTest ==="
        & $java '-Dfile.encoding=UTF-8' -cp "$classes;$sdkClassPath" com.geoplan.rfid.agent.reader.R400TagFieldConfigTest
        if ($LASTEXITCODE -ne 0) {
            throw 'R400TagFieldConfigTest failed'
        }
    } finally {
        Pop-Location
    }
} finally {
    foreach ($name in $envVarsToClear) {
        [Environment]::SetEnvironmentVariable($name, $savedEnv[$name], 'Process')
    }
    $resolvedTestRoot = (Resolve-Path -LiteralPath $testRoot).Path
    $tempRoot = [System.IO.Path]::GetFullPath([System.IO.Path]::GetTempPath()).TrimEnd('\') + '\'
    if ($resolvedTestRoot.StartsWith($tempRoot, [System.StringComparison]::OrdinalIgnoreCase) -and
        [System.IO.Path]::GetFileName($resolvedTestRoot) -like 'rfid-unit-test-*') {
        Remove-Item -LiteralPath $resolvedTestRoot -Recurse -Force
    }
}
