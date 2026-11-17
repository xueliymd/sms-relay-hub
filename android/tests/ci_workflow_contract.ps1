$ErrorActionPreference = 'Stop'

$root = Split-Path -Parent (Split-Path -Parent $PSScriptRoot)
$workflow = Get-Content -LiteralPath (Join-Path $root '.github/workflows/android.yml') -Raw -Encoding UTF8
$build = Get-Content -LiteralPath (Join-Path $root 'android/app/build.gradle.kts') -Raw -Encoding UTF8

# setup-android@v3 splits its packages input on literal spaces, not newlines.
# Restrict this scalar to one quoted line so YAML cannot pass a multiline package ID.
$packageLine = [regex]::Match($workflow, '(?m)^ +packages: "([^"\r\n]+)"[ \t]*\r?$')
if (-not $packageLine.Success) {
    throw 'SDK packages must be a single quoted, space-separated line; YAML | passes one invalid package ID to setup-android@v3.'
}
$actual = @($packageLine.Groups[1].Value.Trim().Split([char]' ') | Where-Object { $_ })
$compileSdk = [regex]::Match($build, 'compileSdk = ([0-9]+)').Groups[1].Value
if (-not $compileSdk) { throw 'Cannot determine compileSdk from the Android build.' }
$required = @('platform-tools', ('platforms;android-' + $compileSdk), 'build-tools;35.0.0')
if (@(Compare-Object $required $actual).Count -ne 0 -or $actual.Count -ne $required.Count) {
    throw 'CI SDK packages do not match the Android build requirements.'
}
foreach ($task in @('testDebugUnitTest', 'lintDebug', 'assembleDebug')) {
    if ($workflow -notmatch ('(?m)^ +(- )?run: gradle -p android [^\r\n]*\b' + $task + '\b')) {
        throw ('CI must execute the full Gradle verification task: ' + $task)
    }
}
if ($workflow -match 'continue-on-error: +true') {
    throw 'Android verification failures must not be ignored.'
}
Write-Output 'PASS: SDK package arguments, compileSdk alignment, and full Android CI verification.'
