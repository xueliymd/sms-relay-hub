[CmdletBinding()]
param(
    [string]$RepositoryRoot,
    [string]$VectorPath
)

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

if ([string]::IsNullOrWhiteSpace($RepositoryRoot)) {
    $RepositoryRoot = (Resolve-Path (Join-Path $PSScriptRoot '..\..')).Path
}
if ([string]::IsNullOrWhiteSpace($VectorPath)) {
    $VectorPath = Join-Path $PSScriptRoot 'signature_vectors.json'
}

function ConvertFrom-Base64Url {
    param([Parameter(Mandatory)][string]$Value)

    if ($Value -notmatch '^[A-Za-z0-9_-]+$') {
        throw "Invalid base64url value"
    }
    $padded = $Value.Replace('-', '+').Replace('_', '/')
    $padded += '=' * ((4 - ($padded.Length % 4)) % 4)
    return [Convert]::FromBase64String($padded)
}

function ConvertTo-Base64Url {
    param([Parameter(Mandatory)][byte[]]$Bytes)

    return ([Convert]::ToBase64String($Bytes).TrimEnd('=').Replace('+', '-').Replace('/', '_'))
}

function Assert-NotPlaceholderSecret {
    param([Parameter(Mandatory)][string]$Secret)

    if ([string]::IsNullOrWhiteSpace($Secret)) {
        throw "Secret must not be empty"
    }
    $decoded = ConvertFrom-Base64Url $Secret
    if ($decoded.Length -ne 32) {
        throw "HMAC test secret must decode to exactly 32 bytes"
    }

    $allZero = $true
    $allSame = $true
    $firstByte = $decoded[0]
    foreach ($byte in $decoded) {
        if ($byte -ne 0) {
            $allZero = $false
        }
        if ($byte -ne $firstByte) {
            $allSame = $false
        }
    }
    if ($allZero) {
        throw "All-zero HMAC test secret is not allowed"
    }
    if ($allSame) {
        throw "Single-byte repeated HMAC test secret is not allowed"
    }

    try {
        $decodedText = [Text.UTF8Encoding]::new($false, $true).GetString($decoded)
        $decodedLower = $decodedText.ToLowerInvariant()
        foreach ($marker in @('placeholder', 'change_me', 'changeme', 'replace_me', 'replace-me', 'your_secret', 'your-secret', 'todo', 'xxx')) {
            if ($decodedLower.Contains($marker)) {
                throw "Placeholder secret is not allowed"
            }
        }
    } catch [Text.DecoderFallbackException] {
        # Arbitrary binary test keys are valid; only inspect decoded text when
        # the full key is valid UTF-8.
    }
}

function Get-Sha256Hex {
    param([Parameter(Mandatory)][byte[]]$Bytes)

    $digest = [Security.Cryptography.SHA256]::Create().ComputeHash($Bytes)
    return ([BitConverter]::ToString($digest) -replace '-', '').ToLowerInvariant()
}

function Assert-Equal {
    param(
        [Parameter(Mandatory)][string]$Label,
        [Parameter(Mandatory)][string]$Actual,
        [Parameter(Mandatory)][string]$Expected
    )

    if ($Actual -cne $Expected) {
        throw "$Label mismatch: expected '$Expected', got '$Actual'"
    }
}

function Assert-Contains {
    param(
        [Parameter(Mandatory)][string]$Label,
        [Parameter(Mandatory)][string]$Text,
        [Parameter(Mandatory)][string]$Pattern
    )

    if ($Text -notmatch $Pattern) {
        throw "$Label is missing required pattern: $Pattern"
    }
}

function Assert-NotContains {
    param(
        [Parameter(Mandatory)][string]$Label,
        [Parameter(Mandatory)][string]$Text,
        [Parameter(Mandatory)][string]$Pattern
    )

    if ($Text -match $Pattern) {
        throw "$Label contains forbidden pattern: $Pattern"
    }
}

function Assert-AsciiUtf8LfFile {
    param(
        [Parameter(Mandatory)][string]$Label,
        [Parameter(Mandatory)][string]$Path,
        [switch]$AllowUnicode
    )

    if (-not (Test-Path -LiteralPath $Path -PathType Leaf)) {
        throw "$Label absent: $Path"
    }
    $bytes = [IO.File]::ReadAllBytes($Path)
    if ($bytes.Length -eq 0) {
        throw "$Label must not be empty"
    }
    if ($bytes.Length -ge 3 -and $bytes[0] -eq 0xEF -and $bytes[1] -eq 0xBB -and $bytes[2] -eq 0xBF) {
        throw "$Label must be UTF-8 without a BOM"
    }
    if ([Array]::IndexOf($bytes, [byte]13) -ge 0) {
        throw "$Label must use LF line endings"
    }
    if ($bytes[$bytes.Length - 1] -ne 10) {
        throw "$Label must end with LF"
    }
    if (-not $AllowUnicode) {
        foreach ($byte in $bytes) {
            if ($byte -gt 0x7F) {
                throw "$Label must contain ASCII text only"
            }
        }
    }
    try {
        [Text.UTF8Encoding]::new($false, $true).GetString($bytes) | Out-Null
    } catch {
        throw "$Label must contain valid UTF-8"
    }
}

function Test-StrictFlatConfigText {
    param([Parameter(Mandatory)][string]$Text)

    $normalized = $Text -replace "`r", ''
    $lines = $normalized -split "`n"
    if ($lines.Count -gt 0 -and $lines[$lines.Count - 1] -eq '') {
        $lines = $lines[0..($lines.Count - 2)]
    }
    if ($lines.Count -lt 3 -or $lines[0].Trim() -cne '{' -or $lines[$lines.Count - 1].Trim() -cne '}') {
        return $false
    }
    $seen = @{}
    for ($i = 1; $i -lt ($lines.Count - 1); $i++) {
        $line = $lines[$i].Trim()
        if ([string]::IsNullOrWhiteSpace($line)) { return $false }
        $hasComma = $line.EndsWith(',')
        $token = if ($hasComma) { $line.Substring(0, $line.Length - 1).TrimEnd() } else { $line }
        $isLast = $i -eq ($lines.Count - 2)
        if ($isLast -and $hasComma) { return $false }
        if (-not $isLast -and -not $hasComma) { return $false }

        $match = [regex]::Match($token, '^"([A-Za-z_][A-Za-z0-9_]*)"\s*:\s*"([^"\\]*)"$')
        $kind = 'string'
        if (-not $match.Success) {
            $match = [regex]::Match($token, '^"([A-Za-z_][A-Za-z0-9_]*)"\s*:\s*(true|false)$')
            $kind = 'boolean'
        }
        if (-not $match.Success) {
            $match = [regex]::Match($token, '^"([A-Za-z_][A-Za-z0-9_]*)"\s*:\s*(0|[1-9][0-9]*)$')
            $kind = 'integer'
        }
        if (-not $match.Success) { return $false }
        $key = $match.Groups[1].Value
        if ($seen.ContainsKey($key)) { return $false }
        $seen[$key] = $kind
    }
    return $true
}

function Get-HarnessJsonDepth {
    param([Parameter(Mandatory)][string]$Json)

    $depth = 0
    $maximum = 0
    $inString = $false
    $escaped = $false
    foreach ($character in $Json.ToCharArray()) {
        if ($inString) {
            if ($escaped) {
                $escaped = $false
            } elseif ($character -eq '\') {
                $escaped = $true
            } elseif ($character -eq '"') {
                $inString = $false
            }
            continue
        }
        if ($character -eq '"') {
            $inString = $true
        } elseif ($character -eq '{' -or $character -eq '[') {
            $depth++
            if ($depth -gt $maximum) { $maximum = $depth }
        } elseif ($character -eq '}' -or $character -eq ']') {
            $depth--
            if ($depth -lt 0) { throw 'Malformed JSON structure' }
        }
    }
    if ($inString -or $escaped -or $depth -ne 0) { throw 'Malformed JSON structure' }
    return $maximum
}

function Get-HarnessLocalBodyOutcome {
    param(
        [Parameter(Mandatory)][AllowEmptyCollection()][byte[]]$RawBytes,
        [Parameter(Mandatory)][AllowEmptyString()][string]$Json
    )

    if ($RawBytes.Length -eq 0) { return 'local_body_invalid' }
    if ($RawBytes.Length -gt 16384) { return 'local_body_too_large' }
    try {
        $Json | ConvertFrom-Json -ErrorAction Stop | Out-Null
        if ((Get-HarnessJsonDepth $Json) -gt 32) { return 'local_body_invalid' }
    } catch {
        return 'local_body_invalid'
    }
    return 'body_ready'
}

function Get-HarnessServiceAction {
    param([Parameter(Mandatory)][string]$Outcome)

    if ($Outcome -match '^2[0-9][0-9]$') { return 'success' }
    if ($Outcome -in @('409', '422', 'local_body_invalid', 'local_body_too_large', 'local_body_read_failed')) {
        return 'quarantine'
    }
    return 'retry'
}

function New-HarnessUniqueQuarantinePath {
    param(
        [Parameter(Mandatory)][string]$Directory,
        [Parameter(Mandatory)][string]$BaseName
    )

    for ($suffix = 0; $suffix -le 1000; $suffix++) {
        $candidateName = if ($suffix -eq 0) { $BaseName } else { "$BaseName.$suffix" }
        $candidate = Join-Path $Directory $candidateName
        try {
            $stream = [IO.File]::Open($candidate, [IO.FileMode]::CreateNew, [IO.FileAccess]::Write, [IO.FileShare]::None)
            $stream.Dispose()
            return $candidate
        } catch [IO.IOException] {
            continue
        }
    }
    throw 'Unable to reserve unique quarantine path'
}

function Invoke-HarnessQuarantineTransfer {
    param(
        [Parameter(Mandatory)][string]$SpoolPath,
        [Parameter(Mandatory)][string]$QuarantineDirectory,
        [switch]$SimulateLinkFailure,
        [switch]$SimulateDeleteFailure
    )

    if ($SimulateLinkFailure) {
        return 'quarantine_failed'
    }
    $target = New-HarnessUniqueQuarantinePath $QuarantineDirectory ([IO.Path]::GetFileName($SpoolPath))
    [IO.File]::WriteAllBytes($target, [IO.File]::ReadAllBytes($SpoolPath))
    if ($SimulateDeleteFailure) {
        [IO.File]::Delete($target)
        return 'quarantine_failed'
    }
    [IO.File]::Delete($SpoolPath)
    return [IO.Path]::GetFileName($target)
}

function Invoke-RootContractHarness {
    $utf8 = [Text.UTF8Encoding]::new($false)
    $baseJson = '{"source":"root_module","client_message_id":"id"}'
    $body16384 = $baseJson + (' ' * (16384 - $utf8.GetByteCount($baseJson)))
    $body16385 = $body16384 + ' '
    Assert-Equal -Label 'Root harness 16384 bytes' -Actual (Get-HarnessLocalBodyOutcome $utf8.GetBytes($body16384) $body16384) -Expected 'body_ready'
    Assert-Equal -Label 'Root harness 16385 bytes' -Actual (Get-HarnessLocalBodyOutcome $utf8.GetBytes($body16385) $body16385) -Expected 'local_body_too_large'

    $depth32 = ('{"v":' * 32) + '0' + ('}' * 32)
    $depth33 = ('{"v":' * 33) + '0' + ('}' * 33)
    Assert-Equal -Label 'Root harness depth 32' -Actual (Get-HarnessLocalBodyOutcome $utf8.GetBytes($depth32) $depth32) -Expected 'body_ready'
    Assert-Equal -Label 'Root harness depth 33' -Actual (Get-HarnessLocalBodyOutcome $utf8.GetBytes($depth33) $depth33) -Expected 'local_body_invalid'
    Assert-Equal -Label 'Root harness malformed JSON' -Actual (Get-HarnessLocalBodyOutcome $utf8.GetBytes('{bad') '{bad') -Expected 'local_body_invalid'
    Assert-Equal -Label 'Root harness empty body' -Actual (Get-HarnessLocalBodyOutcome ([byte[]]@()) '') -Expected 'local_body_invalid'

    $outcomeMatrix = @{
        '200' = 'success'; '201' = 'success'; '409' = 'quarantine'; '422' = 'quarantine'
        'local_body_invalid' = 'quarantine'; 'local_body_too_large' = 'quarantine'; 'local_body_read_failed' = 'quarantine'
        '400' = 'retry'; '404' = 'retry'; '401' = 'retry'; '403' = 'retry'; '429' = 'retry'; '500' = 'retry'; '503' = 'retry'; 'transport_error' = 'retry'
    }
    foreach ($outcome in $outcomeMatrix.Keys) {
        Assert-Equal -Label "Root harness outcome $outcome" -Actual (Get-HarnessServiceAction $outcome) -Expected $outcomeMatrix[$outcome]
    }

    $harnessDirectory = Join-Path ([IO.Path]::GetTempPath()) ("sms-relay-root-harness-" + [Guid]::NewGuid().ToString('N'))
    [IO.Directory]::CreateDirectory($harnessDirectory) | Out-Null
    try {
        $first = New-HarnessUniqueQuarantinePath $harnessDirectory 'message.json'
        [IO.File]::WriteAllText($first, 'first')
        $second = New-HarnessUniqueQuarantinePath $harnessDirectory 'message.json'
        Assert-Equal -Label 'Root harness first quarantine name' -Actual ([IO.Path]::GetFileName($first)) -Expected 'message.json'
        Assert-Equal -Label 'Root harness duplicate quarantine name' -Actual ([IO.Path]::GetFileName($second)) -Expected 'message.json.1'
        Assert-Equal -Label 'Root harness original quarantine preserved' -Actual ([IO.File]::ReadAllText($first)) -Expected 'first'

        $linkFailureSource = Join-Path $harnessDirectory 'link-failure-source.json'
        [IO.File]::WriteAllText($linkFailureSource, 'link-failure')
        Assert-Equal -Label 'Root harness link failure outcome' -Actual (Invoke-HarnessQuarantineTransfer $linkFailureSource $harnessDirectory -SimulateLinkFailure) -Expected 'quarantine_failed'
        Assert-Equal -Label 'Root harness link failure preserves spool' -Actual ([IO.File]::Exists($linkFailureSource).ToString()) -Expected 'True'

        $deleteFailureSource = Join-Path $harnessDirectory 'delete-failure-source.json'
        [IO.File]::WriteAllText($deleteFailureSource, 'delete-failure')
        Assert-Equal -Label 'Root harness delete failure outcome' -Actual (Invoke-HarnessQuarantineTransfer $deleteFailureSource $harnessDirectory -SimulateDeleteFailure) -Expected 'quarantine_failed'
        Assert-Equal -Label 'Root harness delete failure preserves spool' -Actual ([IO.File]::Exists($deleteFailureSource).ToString()) -Expected 'True'
    } finally {
        [IO.Directory]::Delete($harnessDirectory, $true)
    }
    Write-Output 'PASS root_contract_harness cases=28 environment=powershell_stub'
}

$document = Get-Content -Raw -Encoding UTF8 -LiteralPath $VectorPath | ConvertFrom-Json
if ($document.version -ne 1) {
    throw "Unsupported signature vector version: $($document.version)"
}
if ([string]$document.canonicalization -cne 'timestamp\nnonce\nsha256(raw_body)') {
    throw "Unsupported signature canonicalization"
}

$utf8Strict = [Text.UTF8Encoding]::new($false, $true)
$vectorCount = 0
$seenAdapters = @{}
foreach ($vector in @($document.vectors)) {
    $vectorCount++
    if ([string]$vector.adapter -cne [string]$vector.source) {
        throw "Adapter and source must match in $($vector.name)"
    }
    if ([string]$vector.adapter -notin @('root_module', 've_tweak')) {
        throw "Unsupported adapter in $($vector.name): $($vector.adapter)"
    }
    if ([string]$vector.timestamp -notmatch '^\d+$') {
        throw "Timestamp must contain Unix epoch seconds in $($vector.name)"
    }
    if ([string]::IsNullOrWhiteSpace([string]$vector.nonce)) {
        throw "Nonce must not be empty in $($vector.name)"
    }
    $seenAdapters[[string]$vector.adapter] = $true
    Assert-NotPlaceholderSecret $vector.secret

    $bodyPath = Join-Path $RepositoryRoot $vector.body_file
    if (-not (Test-Path -LiteralPath $bodyPath -PathType Leaf)) {
        throw "Fixture body is missing: $($vector.body_file)"
    }
    $bodyBytes = [IO.File]::ReadAllBytes($bodyPath)
    if ($bodyBytes.Length -ge 3 -and $bodyBytes[0] -eq 0xEF -and $bodyBytes[1] -eq 0xBB -and $bodyBytes[2] -eq 0xBF) {
        throw "Fixture body must be UTF-8 without a BOM: $($vector.body_file)"
    }
    try {
        $bodyText = $utf8Strict.GetString($bodyBytes)
        $payload = $bodyText | ConvertFrom-Json
    } catch {
        throw "Fixture body is not valid UTF-8 JSON: $($vector.body_file)"
    }

    if ([string]$payload.source -cne [string]$vector.source) {
        throw "Source mismatch in $($vector.name)"
    }
    if ([string]$payload.client_message_id -cne [string]$vector.idempotency_key) {
        throw "Idempotency key does not match client_message_id in $($vector.name)"
    }
    try {
        if ($payload.received_at -is [DateTime]) {
            $receivedAt = [DateTimeOffset]$payload.received_at
        } else {
            $receivedAt = [DateTimeOffset]::Parse(
                [string]$payload.received_at,
                [Globalization.CultureInfo]::InvariantCulture,
                [Globalization.DateTimeStyles]::AssumeUniversal
            )
        }
    } catch {
        throw "received_at is not a valid timestamp in $($vector.name)"
    }
    if ([int64]$receivedAt.ToUnixTimeSeconds() -ne [int64]$vector.timestamp) {
        throw "timestamp does not match fixture received_at in $($vector.name)"
    }

    $actualBodyHash = Get-Sha256Hex $bodyBytes
    Assert-Equal -Label "$($vector.name) body SHA-256" -Actual $actualBodyHash -Expected ([string]$vector.body_sha256)

    $canonicalText = "{0}`n{1}`n{2}" -f [string]$vector.timestamp, [string]$vector.nonce, $actualBodyHash
    $canonicalBytes = [Text.Encoding]::UTF8.GetBytes($canonicalText)
    $secretBytes = ConvertFrom-Base64Url $vector.secret
    $hmac = [Security.Cryptography.HMACSHA256]::new($secretBytes)
    try {
        $actualSignature = ConvertTo-Base64Url ($hmac.ComputeHash($canonicalBytes))
    } finally {
        $hmac.Dispose()
    }
    Assert-Equal -Label "$($vector.name) signature" -Actual $actualSignature -Expected ([string]$vector.signature)
    Write-Output "PASS vector=$($vector.name) source=$($vector.source) body_bytes=$($bodyBytes.Length)"
}

if ($vectorCount -lt 2) {
    throw "At least two signature vectors are required"
}
foreach ($requiredAdapter in @('root_module', 've_tweak')) {
    if (-not $seenAdapters.ContainsKey($requiredAdapter)) {
        throw "Missing signature vector for $requiredAdapter"
    }
}

Invoke-RootContractHarness
$rootDaemonText = Get-Content -Raw -Encoding UTF8 -LiteralPath (Join-Path $RepositoryRoot 'clients/root-module/native/runtime/daemon.go')
Push-Location (Join-Path $RepositoryRoot 'clients/root-module/native/runtime')
try {
    & go test -tags sqlite_fallback -run 'TestDaemon|TestValidateConfig' . 2>&1 | Out-Host
    if ($LASTEXITCODE -ne 0) { throw 'Go daemon unit tests failed' }
} finally { Pop-Location }
$rootUploader = Join-Path $RepositoryRoot 'clients/root-module/system/bin/sms-relay-upload'
if (-not (Test-Path -LiteralPath $rootUploader -PathType Leaf)) {
    throw "Adapter entrypoint absent: clients/root-module/system/bin/sms-relay-upload (vectors are valid; complete Task 2)"
}

$rootFiles = @(
    'clients/root-module/module.prop',
    'clients/root-module/service.sh',
    'clients/root-module/action.sh',
    'clients/root-module/config.example.json'
)
foreach ($relativePath in $rootFiles) {
    $path = Join-Path $RepositoryRoot $relativePath
    if (-not (Test-Path -LiteralPath $path -PathType Leaf)) {
        throw "Root artifact absent: $relativePath"
    }
}

$rootUploaderText = Get-Content -Raw -Encoding UTF8 -LiteralPath $rootUploader
$rootServiceText = Get-Content -Raw -Encoding UTF8 -LiteralPath (Join-Path $RepositoryRoot 'clients/root-module/service.sh')
$rootActionText = Get-Content -Raw -Encoding UTF8 -LiteralPath (Join-Path $RepositoryRoot 'clients/root-module/action.sh')
$rootModuleText = Get-Content -Raw -Encoding UTF8 -LiteralPath (Join-Path $RepositoryRoot 'clients/root-module/module.prop')
$rootConfigText = Get-Content -Raw -Encoding UTF8 -LiteralPath (Join-Path $RepositoryRoot 'clients/root-module/config.example.json')
$rootReadmePath = Join-Path $RepositoryRoot 'clients/root-module/README.md'
if (-not (Test-Path -LiteralPath $rootReadmePath -PathType Leaf)) {
    throw 'Root artifact absent: clients/root-module/README.md'
}
$rootReadmeText = Get-Content -Raw -Encoding UTF8 -LiteralPath $rootReadmePath
$rootRuntimePath = Join-Path $RepositoryRoot 'clients/root-module/native/runtime/main.go'
if (-not (Test-Path -LiteralPath $rootRuntimePath -PathType Leaf)) {
    throw 'Root artifact absent: clients/root-module/native/runtime/main.go'
}
$rootRuntimeText = Get-Content -Raw -Encoding UTF8 -LiteralPath $rootRuntimePath

$claimReviewFailures = [Collections.Generic.List[string]]::new()
if ($rootDaemonText -notmatch 'drainSpool' -or $rootDaemonText -notmatch 'uploadOne') { $claimReviewFailures.Add('daemon_spool_drain_missing') }
if ($rootDaemonText -notmatch 'lockDaemonFile' -or $rootDaemonText -notmatch 'worker\.pid') { $claimReviewFailures.Add('daemon_single_instance_lock_missing') }
if ($rootDaemonText -notmatch 'daemonSigUSR1' -or $rootDaemonText -notmatch 'initTelephonyInotify') { $claimReviewFailures.Add('daemon_event_wake_missing') }
if ($rootDaemonText -match 'power/wake_lock') { $claimReviewFailures.Add('daemon_forbidden_kernel_wake_lock') }
if ($rootServiceText -notmatch 'exec "\$RUNTIME" daemon') { $claimReviewFailures.Add('service_launcher_not_exec_daemon') }
if ($rootServiceText -match 'while\s+\[') { $claimReviewFailures.Add('service_still_contains_shell_loop') }
if ($claimReviewFailures.Count -gt 0) { throw "Root Go daemon gates failed: $($claimReviewFailures -join ', ')" }
foreach ($requiredLocalOutcome in @('local_body_invalid', 'local_body_too_large', 'local_body_read_failed')) {
    if ($rootUploaderText -notmatch [regex]::Escape($requiredLocalOutcome)) { $claimReviewFailures.Add("uploader_outcome:$requiredLocalOutcome") }
}
if ($rootUploaderText -notmatch 'ALLOW_INSECURE_LOCAL_HTTP') { $claimReviewFailures.Add('uploader_local_http_guard_missing') }
Assert-Contains -Label 'Root uploader top-level contract counters' -Text $rootUploaderText -Pattern 'source_count\s*!=\s*1\s*\|\|\s*id_count\s*!=\s*1'
Assert-Contains -Label 'Root uploader complete document check' -Text $rootUploaderText -Pattern 'pos\s*<=\s*text_len'
Assert-NotContains -Label 'Root uploader grep-only body parser' -Text $rootUploaderText -Pattern '(?m)^json_string_field\(\)'
Assert-Contains -Label 'Root uploader local HTTP opt-in' -Text $rootUploaderText -Pattern 'ALLOW_INSECURE_LOCAL_HTTP'
Assert-Contains -Label 'Root runtime private HTTP guard' -Text $rootRuntimeText -Pattern 'IsPrivate\(\).*IsLoopback\(\)'
Assert-NotContains -Label 'Root uploader shell tracing' -Text $rootUploaderText -Pattern '(?m)^\s*set\s+-[^\r\n]*x'
Assert-NotContains -Label 'Root uploader system logging' -Text $rootUploaderText -Pattern '(?i)\blogger\b'
Assert-NotContains -Label 'Root uploader verbose curl' -Text $rootUploaderText -Pattern '(?i)curl[^\r\n]*(--verbose|\s-v(?:\s|$))'
Assert-Contains -Label 'Root uploader exiting HUP trap' -Text $rootUploaderText -Pattern "trap\s+'exit\s+129'\s+HUP"
Assert-Contains -Label 'Root uploader exiting INT trap' -Text $rootUploaderText -Pattern "trap\s+'exit\s+130'\s+INT"
Assert-Contains -Label 'Root uploader exiting TERM trap' -Text $rootUploaderText -Pattern "trap\s+'exit\s+143'\s+TERM"
Assert-Contains -Label 'Root uploader single EXIT cleanup trap' -Text $rootUploaderText -Pattern 'trap\s+cleanup\s+EXIT'
Assert-NotContains -Label 'Root uploader non-exiting signal cleanup' -Text $rootUploaderText -Pattern 'trap\s+cleanup\s+EXIT\s+HUP'

Assert-Contains -Label 'Go daemon native inotify' -Text $rootDaemonText -Pattern 'initTelephonyInotify|watchInotifyEvents'
Assert-Contains -Label 'Go daemon HTTP client keepalive' -Text $rootDaemonText -Pattern 'http\.Client|Transport'
Assert-Contains -Label 'Go daemon spool FIFO drain' -Text $rootDaemonText -Pattern 'sort\.Strings\(files\)'
Assert-Contains -Label 'Go daemon terminal 409 quarantine' -Text $rootDaemonText -Pattern 'status == 409 \|\| status == 422'
Assert-NotContains -Label 'Go daemon no kernel wake_lock' -Text $rootDaemonText -Pattern 'power/wake_lock'
Assert-Contains -Label 'Thin service.sh execs Go daemon' -Text $rootServiceText -Pattern 'exec "\$RUNTIME" daemon'
Assert-Contains -Label 'Thin service.sh SMS_RELAY_STATE_DIR' -Text $rootServiceText -Pattern 'SMS_RELAY_STATE_DIR'
Assert-NotContains -Label 'Thin service.sh no shell polling loop' -Text $rootServiceText -Pattern 'while\s+\['
Assert-Contains -Label 'Root action lifecycle' -Text $rootActionText -Pattern '(?i)start|stop|enable|disable'
Assert-Contains -Label 'Root action restrictive umask' -Text $rootActionText -Pattern '(?m)^umask\s+077\s*$'
Assert-Contains -Label 'Root action optional lock probe' -Text $rootActionText -Pattern 'worker_lock_is_free'
Assert-Contains -Label 'Root action legacy lock probe' -Text $rootActionText -Pattern 'flock\s+-n\s+9'
Assert-Contains -Label 'Root action PID lifecycle probe' -Text $rootActionText -Pattern 'WORKER_PID_PATH|worker_is_running'
Assert-Contains -Label 'Root action shared early lock path' -Text $rootActionText -Pattern 'LOCK_FILE=\$\{SMS_RELAY_LOCK_FILE:-/data/adb/sms-relay\.worker\.lock\}'
Assert-Contains -Label 'Root action state test override' -Text $rootActionText -Pattern 'STATE_DIR=\$\{SMS_RELAY_STATE_DIR:-/data/adb/sms-relay\}'
Assert-Contains -Label 'Root action bounded wait test override' -Text $rootActionText -Pattern 'WAIT_SECONDS=\$\{SMS_RELAY_WAIT_SECONDS:-30\}'
Assert-Contains -Label 'Root action bounded stop wait' -Text $rootActionText -Pattern '(?i)stop_pending|revoke_pending|timeout'
Assert-Contains -Label 'Root action start checks current worker' -Text $rootActionText -Pattern '(?s)start\|enable\).*?WORKER_PID_PATH.*?worker_lock_is_free'
Assert-Contains -Label 'Root action start launches worker' -Text $rootActionText -Pattern '(?s)start\|enable\).*?start_worker'
Assert-Contains -Label 'Root action stop waits before success' -Text $rootActionText -Pattern '(?s)stop\|disable\).*?write_disabled_marker.*?wait_for_worker_exit.*?"disabled"'
Assert-Contains -Label 'Root action revoke waits before success' -Text $rootActionText -Pattern '(?s)revoke\).*?write_disabled_marker.*?wait_for_worker_exit.*?"credential_revocation_required"'
Assert-Contains -Label 'Root module id' -Text $rootModuleText -Pattern '(?m)^id=sms-relay-root$'
Assert-Contains -Label 'Root module name' -Text $rootModuleText -Pattern '(?m)^name='
Assert-Contains -Label 'Root config source' -Text $rootConfigText -Pattern '"source"\s*:\s*"root_module"'
Assert-Contains -Label 'Root config secret field' -Text $rootConfigText -Pattern '"hmac_secret"'
Assert-Contains -Label 'Root config built-in reader field' -Text $rootConfigText -Pattern '"android_user_id"'
Assert-Contains -Label 'Root config local HTTP opt-in field' -Text $rootConfigText -Pattern '"allow_insecure_local_http"'
Assert-Contains -Label 'Root strict config parser' -Text $rootRuntimeText -Pattern 'DisallowUnknownFields|rejectDuplicateTopLevelKeys'
Assert-Contains -Label 'Root strict config parser uploader' -Text $rootUploaderText -Pattern '(?i)strict|parse_config|duplicate|nested|top.level'
Assert-NotContains -Label 'Root service loose flattened parser' -Text $rootServiceText -Pattern 'json_flatten|tr\s+''\\r\\n\\t'''
Assert-NotContains -Label 'Root uploader loose flattened config parser' -Text $rootUploaderText -Pattern 'json_flatten'
Assert-Contains -Label 'Root service scalar parser' -Text $rootRuntimeText -Pattern 'func validateConfig'
Assert-Contains -Label 'Root service boolean type validation' -Text $rootRuntimeText -Pattern 'Enabled'
Assert-Contains -Label 'Root service integer type validation' -Text $rootRuntimeText -Pattern 'SchemaVersion'
Assert-Contains -Label 'Root service scalar type assignment' -Text $rootRuntimeText -Pattern 'DeviceID'
Assert-Contains -Label 'Root uploader expected config types' -Text $rootUploaderText -Pattern 'enabled\).*value_type[^\r\n]*boolean'
Assert-Contains -Label 'Root uploader duplicate config rejection' -Text $rootUploaderText -Pattern 'seen_enabled[^\r\n]*= 0|seen_enabled[^\r\n]*=0'
Assert-Contains -Label 'Root dependency list rm' -Text $rootReadmeText -Pattern '(?i)`rm`'
Assert-Contains -Label 'Root dependency list mv' -Text $rootReadmeText -Pattern '(?i)`mv`'
Assert-Contains -Label 'Root dependency list chmod' -Text $rootReadmeText -Pattern '(?i)`chmod`'
Assert-Contains -Label 'Root dependency list ln' -Text $rootReadmeText -Pattern '(?i)`ln`'
Assert-Contains -Label 'Root dependency list rmdir' -Text $rootReadmeText -Pattern '(?i)`rmdir`'
Assert-Contains -Label 'Root dependency list lock fallback' -Text $rootReadmeText -Pattern '(?i)flock.*\u76ee\u5f55\u9501|\u76ee\u5f55\u9501.*flock'
Assert-Contains -Label 'Root dependency list awk' -Text $rootReadmeText -Pattern '(?i)`awk`'
Assert-Contains -Label 'Root quarantine docs' -Text $rootReadmeText -Pattern '(?i)400.*404.*409.*422|quarantine'
Assert-Contains -Label 'Root machine outcome docs' -Text $rootReadmeText -Pattern 'local_body_invalid.*local_body_too_large|machine-readable'
Assert-Contains -Label 'Root quarantine collision docs' -Text $rootReadmeText -Pattern '(?i)never overwrites|collisions receive|quarantine.*overwrite'
Assert-Contains -Label 'Root 400 worker-level docs' -Text $rootReadmeText -Pattern '(?i)400.*404.*worker-level'
Assert-Contains -Label 'Root snapshot docs' -Text $rootReadmeText -Pattern '(?i)16 KiB|16KB|16384'
Assert-Contains -Label 'Root JSON depth docs' -Text $rootReadmeText -Pattern '(?i)32 levels|depth'
Assert-Contains -Label 'Root disabled config docs' -Text $rootReadmeText -Pattern 'config_disabled'
Assert-Contains -Label 'Root top-level JSON body docs' -Text $rootReadmeText -Pattern '(?i)unique top-level|string.*top-level|top-level string'
Assert-Contains -Label 'Root config atomic replacement docs' -Text $rootReadmeText -Pattern '(?i)atomic|\bmv\b|temporary'
Assert-Contains -Label 'Root stop success required docs' -Text $rootReadmeText -Pattern '(?i)stop.*\u6210\u529f|stop.*success|stop_pending'
Assert-Contains -Label 'Root Go daemon architecture docs' -Text $rootReadmeText -Pattern '纯 Go.*daemon|纯 Go 常驻守护'
Assert-Contains -Label 'Root daemon tests docs' -Text $rootReadmeText -Pattern 'daemon_test\.go'

foreach ($platform in @('Magisk', 'KernelSU', 'APatch')) {
    Assert-Contains -Label 'Root README platform documentation' -Text $rootReadmeText -Pattern $platform
}
Assert-Contains -Label 'Root README external acceptance boundary' -Text $rootReadmeText -Pattern '(?i)source|static'
Assert-Contains -Label 'Root README external acceptance boundary' -Text $rootReadmeText -Pattern '(?i)\u771f\u673a|real device|external'

& (Join-Path $PSScriptRoot 'verify_text_contract.ps1')

$veRelativeFiles = @(
    'clients/ve-tweak/SMSRelayClient.h',
    'clients/ve-tweak/SMSRelayClient.m',
    'clients/ve-tweak/VeSMSRelay.xm',
    'clients/ve-tweak/Makefile',
    'clients/ve-tweak/README.md',
    'clients/ve-tweak/COPYING',
    'clients/ve-tweak/patches/README.md',
    'clients/ve-tweak/patches/ve-core-2.3.4-sms-relay.patch'
)
foreach ($relativePath in $veRelativeFiles) {
    $path = Join-Path $RepositoryRoot $relativePath
    if (-not (Test-Path -LiteralPath $path -PathType Leaf)) {
        throw "Ve artifact absent: $relativePath (vectors are valid; complete Task 3)"
    }
    # Localized Markdown is UTF-8; executable sources and patches stay ASCII.
    $isMarkdown = [IO.Path]::GetExtension($relativePath) -ieq '.md'
    Assert-AsciiUtf8LfFile -Label "Ve artifact $relativePath" -Path $path -AllowUnicode:$isMarkdown
}

$veHeaderText = Get-Content -Raw -Encoding UTF8 -LiteralPath (Join-Path $RepositoryRoot 'clients/ve-tweak/SMSRelayClient.h')
$veClientText = Get-Content -Raw -Encoding UTF8 -LiteralPath (Join-Path $RepositoryRoot 'clients/ve-tweak/SMSRelayClient.m')
$veHookText = Get-Content -Raw -Encoding UTF8 -LiteralPath (Join-Path $RepositoryRoot 'clients/ve-tweak/VeSMSRelay.xm')
$veMakefileText = Get-Content -Raw -Encoding UTF8 -LiteralPath (Join-Path $RepositoryRoot 'clients/ve-tweak/Makefile')
$veReadmeText = Get-Content -Raw -Encoding UTF8 -LiteralPath (Join-Path $RepositoryRoot 'clients/ve-tweak/README.md')
$veIntegrationPatchText = Get-Content -Raw -Encoding UTF8 -LiteralPath (Join-Path $RepositoryRoot 'clients/ve-tweak/patches/ve-core-2.3.4-sms-relay.patch')
$veIntegrationReadmeText = Get-Content -Raw -Encoding UTF8 -LiteralPath (Join-Path $RepositoryRoot 'clients/ve-tweak/patches/README.md')

Assert-Contains -Label 'Ve public shared client' -Text $veHeaderText -Pattern '\+\s*\(instancetype\)sharedClient'
Assert-Contains -Label 'Ve public enabled probe' -Text $veHeaderText -Pattern '\+\s*\(BOOL\)isEnabled'
Assert-Contains -Label 'Ve public relay method' -Text $veHeaderText -Pattern 'relayMessageFromSender:\s*\(NSString\s*\*\)sender\s+body:\s*\(NSString\s*\*\)body\s+date:\s*\(NSDate\s*\*\)date'
Assert-Contains -Label 'Ve Foundation import' -Text $veClientText -Pattern '#import\s+<Foundation/Foundation\.h>'
Assert-Contains -Label 'Ve CommonDigest import' -Text $veClientText -Pattern '#import\s+<CommonCrypto/CommonDigest\.h>'
Assert-Contains -Label 'Ve CommonHMAC import' -Text $veClientText -Pattern '#import\s+<CommonCrypto/CommonHMAC\.h>'
Assert-Contains -Label 'Ve Security import' -Text $veClientText -Pattern '#import\s+<Security/Security\.h>'

Assert-Contains -Label 'Ve preference path' -Text $veClientText -Pattern '/var/mobile/Library/Preferences/com\.smsrelay\.ve\.plist'
foreach ($preferenceKey in @('Enabled', 'BaseURL', 'DeviceID', 'HMACSecret')) {
    Assert-Contains -Label "Ve preference key $preferenceKey" -Text $veClientText -Pattern ([regex]::Escape((' @"' + $preferenceKey + '"').TrimStart()))
    Assert-Contains -Label "Ve README preference key $preferenceKey" -Text $veReadmeText -Pattern $preferenceKey
}
Assert-Contains -Label 'Ve exact boolean enabled validation' -Text $veClientText -Pattern 'CFBooleanGetTypeID\(\)'
Assert-Contains -Label 'Ve fail-closed enabled validation' -Text $veClientText -Pattern '!enabled\.boolValue'
Assert-Contains -Label 'Ve preference descriptor open' -Text $veClientText -Pattern 'open\(kSMSRelayPreferencePath\.fileSystemRepresentation,\s*O_RDONLY\s*\|\s*O_NOFOLLOW\s*\|\s*O_CLOEXEC\s*\|\s*O_NONBLOCK\)'
Assert-Contains -Label 'Ve preference descriptor stat' -Text $veClientText -Pattern 'fstat\(descriptor,\s*&fileInfo\)'
Assert-Contains -Label 'Ve preference regular file validation' -Text $veClientText -Pattern 'S_ISREG\(fileInfo\.st_mode\)'
Assert-Contains -Label 'Ve preference owner validation' -Text $veClientText -Pattern 'fileInfo\.st_uid\s*!=\s*geteuid\(\)'
Assert-Contains -Label 'Ve preference group and other mode validation' -Text $veClientText -Pattern 'fileInfo\.st_mode\s*&\s*\(S_IRWXG\s*\|\s*S_IRWXO\)'
Assert-Contains -Label 'Ve preference size limit' -Text $veClientText -Pattern 'kSMSRelayMaxPreferenceBytes\s*=\s*16384'
Assert-Contains -Label 'Ve preference descriptor read' -Text $veClientText -Pattern 'read\(descriptor,'
Assert-Contains -Label 'Ve preference plist parser' -Text $veClientText -Pattern 'NSPropertyListSerialization\s+propertyListWithData:preferenceData'
Assert-Contains -Label 'Ve preference secure reader use' -Text $veClientText -Pattern 'preferences\s*=\s*SMSRelayReadPreferences\(\)'
Assert-NotContains -Label 'Ve preference path reread forbidden' -Text $veClientText -Pattern 'dictionaryWithContentsOfFile'
Assert-Contains -Label 'Ve HTTPS scheme validation' -Text $veClientText -Pattern 'caseInsensitiveCompare:@"https"'
Assert-Contains -Label 'Ve nonempty host validation' -Text $veClientText -Pattern 'components\.host\.length\s*==\s*0'
foreach ($forbiddenComponent in @('user', 'password', 'query', 'fragment')) {
    Assert-Contains -Label "Ve URL rejects $forbiddenComponent" -Text $veClientText -Pattern ([regex]::Escape("components.$forbiddenComponent != nil"))
}
Assert-Contains -Label 'Ve UUID validation' -Text $veClientText -Pattern 'initWithUUIDString:deviceID'
Assert-Contains -Label 'Ve canonical base64url alphabet' -Text $veClientText -Pattern '\^\[A-Za-z0-9_-\]\+\$'
Assert-Contains -Label 'Ve canonical base64url round trip' -Text $veClientText -Pattern '!\[\[self base64URLEncodedString:secretData\] isEqualToString:secret\]'
Assert-Contains -Label 'Ve 32-byte secret validation' -Text $veClientText -Pattern 'secretData\.length\s*!=\s*32'
Assert-Contains -Label 'Ve raw secret normalization' -Text $veClientText -Pattern 'secretLower\s*=\s*\[secret lowercaseString\]'
Assert-Contains -Label 'Ve raw secret exact sentinel set' -Text $veClientText -Pattern 'rawSecretSentinels\s*=\s*\[NSSet setWithArray:'
Assert-Contains -Label 'Ve raw secret exact sentinel rejection' -Text $veClientText -Pattern '\[rawSecretSentinels containsObject:secretLower\]'
Assert-Contains -Label 'Ve decoded secret placeholder scan' -Text $veClientText -Pattern 'decodedLower\s*=\s*\[decodedText lowercaseString\]'
$veRawSecretStart = $veClientText.IndexOf('NSString *secretLower = [secret lowercaseString];', [StringComparison]::Ordinal)
$veSecretDecodeStart = $veClientText.IndexOf('NSData *secretData = SMSRelayDataFromBase64URL(secret);', [StringComparison]::Ordinal)
if ($veRawSecretStart -lt 0 -or $veSecretDecodeStart -le $veRawSecretStart) {
    throw 'Ve raw secret validation boundaries are missing'
}
$veRawSecretValidationText = $veClientText.Substring($veRawSecretStart, $veSecretDecodeStart - $veRawSecretStart)
Assert-NotContains -Label 'Ve raw secret substring rejection forbidden' -Text $veRawSecretValidationText -Pattern 'containsString:'
Assert-Contains -Label 'Ve decoded placeholder substring scan' -Text $veClientText -Pattern '\[decodedLower containsString:marker\]'
Assert-Contains -Label 'Ve all-zero secret rejection' -Text $veClientText -Pattern 'allZero'
Assert-Contains -Label 'Ve repeated-byte secret rejection' -Text $veClientText -Pattern 'allSame'
foreach ($placeholderMarker in @('placeholder', 'change_me', 'changeme', 'replace_me', 'replace-me', 'your_secret', 'your-secret', 'not_enrolled', 'todo', 'xxx')) {
    Assert-Contains -Label "Ve placeholder rejection $placeholderMarker" -Text $veClientText -Pattern ([regex]::Escape((' @"' + $placeholderMarker + '"').TrimStart()))
}

Assert-Contains -Label 'Ve source constant' -Text $veClientText -Pattern 'kSMSRelaySource\s*=\s*@"ve_tweak"'
Assert-Contains -Label 'Ve source contract' -Text $veClientText -Pattern '@"source"\s*:\s*kSMSRelaySource'
Assert-Contains -Label 'Ve schema version' -Text $veClientText -Pattern '@"schema_version"\s*:\s*@1'
Assert-Contains -Label 'Ve metadata client version only' -Text $veClientText -Pattern '@"metadata"\s*:\s*@\{\s*@"client_version"\s*:'
Assert-NotContains -Label 'Ve metadata sensitive fields' -Text $veClientText -Pattern '@"metadata"\s*:\s*@\{[^\}]*@"(sender|body|secret|signature|device_id)"'
Assert-Contains -Label 'Ve sender maximum' -Text $veClientText -Pattern 'kSMSRelayMaxSenderLength\s*=\s*200'
Assert-Contains -Label 'Ve body maximum' -Text $veClientText -Pattern 'kSMSRelayMaxBodyLength\s*=\s*4096'
Assert-Contains -Label 'Ve client id maximum' -Text $veClientText -Pattern 'kSMSRelayMaxClientMessageIDLength\s*=\s*200'
Assert-Contains -Label 'Ve nonempty sender validation' -Text $veClientText -Pattern 'sender\.length\s*==\s*0'
Assert-Contains -Label 'Ve nonempty body validation' -Text $veClientText -Pattern 'body\.length\s*==\s*0'
Assert-Contains -Label 'Ve UTC timestamp formatter' -Text $veClientText -Pattern 'timeZoneForSecondsFromGMT:0'

Assert-Contains -Label 'Ve stable id sender bytes' -Text $veClientText -Pattern 'senderData\s*=\s*\[sender dataUsingEncoding:NSUTF8StringEncoding\]'
Assert-Contains -Label 'Ve stable id body bytes' -Text $veClientText -Pattern 'bodyData\s*=\s*\[body dataUsingEncoding:NSUTF8StringEncoding\]'
Assert-Contains -Label 'Ve stable id SMS date source' -Text $veClientText -Pattern 'dateString\s*=\s*SMSRelayUTCString\(date\)'
Assert-Contains -Label 'Ve stable id SMS date bytes' -Text $veClientText -Pattern 'dateData\s*=\s*\[dateString dataUsingEncoding:NSUTF8StringEncoding\]'
Assert-Contains -Label 'Ve stable id prefix' -Text $veClientText -Pattern '\[@"ve_" stringByAppendingString:hex\]'
Assert-Contains -Label 'Ve stable id SHA-256' -Text $veClientText -Pattern 'CC_SHA256\(identityData\.bytes'
$veStableMethodStart = $veClientText.LastIndexOf('- (NSString *)stableClientMessageIDForSender:', [StringComparison]::Ordinal)
$veRelayMethodStart = $veClientText.IndexOf('- (void)relayMessageFromSender:', $veStableMethodStart, [StringComparison]::Ordinal)
if ($veStableMethodStart -lt 0 -or $veRelayMethodStart -le $veStableMethodStart) {
    throw 'Ve stable id method boundaries are missing'
}
$veStableMethodText = $veClientText.Substring($veStableMethodStart, $veRelayMethodStart - $veStableMethodStart)
Assert-NotContains -Label 'Ve stable id random nonce dependency' -Text $veStableMethodText -Pattern 'SecRandomCopyBytes|\[NSDate date\]'

Assert-Contains -Label 'Ve sorted compact JSON' -Text $veClientText -Pattern 'dataWithJSONObject:payload\s+options:NSJSONWritingSortedKeys'
Assert-Contains -Label 'Ve body hash uses raw body' -Text $veClientText -Pattern 'sha256HexForData:rawBody'
Assert-Contains -Label 'Ve HTTP body uses same raw body' -Text $veClientText -Pattern 'request\.HTTPBody\s*=\s*rawBody'
Assert-Contains -Label 'Ve send-time timestamp' -Text $veClientText -Pattern '\[\[NSDate date\] timeIntervalSince1970\]'
Assert-Contains -Label 'Ve secure nonce' -Text $veClientText -Pattern 'SecRandomCopyBytes\(kSecRandomDefault'
Assert-Contains -Label 'Ve body SHA-256' -Text $veClientText -Pattern 'CC_SHA256\('
Assert-Contains -Label 'Ve HMAC SHA-256' -Text $veClientText -Pattern 'CCHmac\(kCCHmacAlgSHA256'
Assert-Contains -Label 'Ve canonical HMAC text' -Text $veClientText -Pattern 'componentsJoinedByString:@"\\n"'
Assert-Contains -Label 'Ve base64url no padding' -Text $veClientText -Pattern 'stringByTrimmingCharactersInSet:\[NSCharacterSet characterSetWithCharactersInString:@"="\]'

foreach ($headerName in @('Content-Type', 'X-Device-Id', 'X-Timestamp', 'X-Nonce', 'X-Signature', 'X-Idempotency-Key')) {
    Assert-Contains -Label "Ve protocol header $headerName" -Text $veClientText -Pattern ([regex]::Escape((' @"' + $headerName + '"').TrimStart()))
}
Assert-Contains -Label 'Ve endpoint path' -Text $veClientText -Pattern '@"/api/v1/ingest/messages"'
Assert-Contains -Label 'Ve ephemeral URL session' -Text $veClientText -Pattern 'ephemeralSessionConfiguration'
Assert-Contains -Label 'Ve no URL cache' -Text $veClientText -Pattern 'configuration\.URLCache\s*=\s*nil'
Assert-Contains -Label 'Ve reload ignoring cache' -Text $veClientText -Pattern 'NSURLRequestReloadIgnoringLocalCacheData'
Assert-Contains -Label 'Ve redirect rejection delegate' -Text $veClientText -Pattern 'willPerformHTTPRedirection:'
Assert-Contains -Label 'Ve redirect rejection result' -Text $veClientText -Pattern 'completionHandler\(nil\)'
Assert-Contains -Label 'Ve session uses redirect delegate' -Text $veClientText -Pattern 'sessionWithConfiguration:sessionConfiguration\s+delegate:self\s+delegateQueue:delegateQueue'
Assert-Contains -Label 'Ve streaming response delegate' -Text $veClientText -Pattern '<NSURLSessionDataDelegate>'
Assert-Contains -Label 'Ve response header callback' -Text $veClientText -Pattern 'didReceiveResponse:'
Assert-Contains -Label 'Ve response body cancellation' -Text $veClientText -Pattern 'completionHandler\(NSURLSessionResponseCancel\)'
Assert-Contains -Label 'Ve task completion cleanup' -Text $veClientText -Pattern 'didCompleteWithError:'
Assert-Contains -Label 'Ve nonaggregating data task' -Text $veClientText -Pattern 'dataTaskWithRequest:request\]'
Assert-NotContains -Label 'Ve aggregating completion-handler task' -Text $veClientText -Pattern 'dataTaskWithRequest:[^\r\n]*completionHandler'
Assert-NotContains -Label 'Ve response data callback forbidden' -Text $veClientText -Pattern 'didReceiveData:'
Assert-Contains -Label 'Ve shared session property' -Text $veClientText -Pattern '@property\s*\(nonatomic,\s*strong\)\s*NSURLSession\s*\*session'
Assert-Contains -Label 'Ve shared session initialization' -Text $veClientText -Pattern '_session\s*=\s*\[NSURLSession sessionWithConfiguration:sessionConfiguration\s+delegate:self\s+delegateQueue:delegateQueue\]'
Assert-Contains -Label 'Ve request timeout' -Text $veClientText -Pattern 'sessionConfiguration\.timeoutIntervalForRequest\s*=\s*kSMSRelayRequestTimeoutSeconds'
Assert-Contains -Label 'Ve resource timeout' -Text $veClientText -Pattern 'sessionConfiguration\.timeoutIntervalForResource\s*=\s*kSMSRelayResourceTimeoutSeconds'
Assert-Contains -Label 'Ve in-flight limit constant' -Text $veClientText -Pattern 'kSMSRelayMaxInFlightTasks\s*=\s*4'
Assert-Contains -Label 'Ve in-flight reservation' -Text $veClientText -Pattern 'activeTaskCount\s*>=\s*kSMSRelayMaxInFlightTasks'
Assert-Contains -Label 'Ve in-flight increment' -Text $veClientText -Pattern 'activeTaskCount\+\+'
Assert-Contains -Label 'Ve in-flight release' -Text $veClientText -Pattern 'activeTaskCount--'
Assert-Contains -Label 'Ve busy fail-closed gate' -Text $veClientText -Pattern '!\[self reserveTaskSlot\]'
Assert-Contains -Label 'Ve shared session task creation' -Text $veClientText -Pattern '\[self\.session dataTaskWithRequest:request\]'
Assert-Contains -Label 'Ve completion releases task slot' -Text $veClientText -Pattern '(?s)didCompleteWithError:.*?\[self releaseTaskSlot\]'
Assert-NotContains -Label 'Ve per-message session invalidation forbidden' -Text $veClientText -Pattern 'finishTasksAndInvalidate|invalidateAndCancel'
$veSessionCreationCount = [regex]::Matches($veClientText, 'sessionWithConfiguration:sessionConfiguration\s+delegate:self').Count
if ($veSessionCreationCount -ne 1) {
    throw "Ve client must create exactly one shared session; count=$veSessionCreationCount"
}
Assert-Contains -Label 'Ve numeric HTTP status log' -Text $veClientText -Pattern 'relay_http_status=%\{public\}ld'
Assert-NotContains -Label 'Ve NSLog forbidden' -Text ($veClientText + $veHookText) -Pattern '\bNSLog\s*\('
Assert-NotContains -Label 'Ve object interpolation forbidden' -Text ($veClientText + $veHookText) -Pattern '%@'
Assert-NotContains -Label 'Ve error description forbidden' -Text ($veClientText + $veHookText) -Pattern 'localizedDescription|debugDescription'
foreach ($line in ($veClientText -split "`n")) {
    if ($line -match '\bos_log_(?:error|info)\s*\(' -and
        $line -notmatch '^\s*os_log_(?:error|info)\(SMSRelayLog\(\),\s*"(?:relay_[a-z_]+|relay_http_status=%\{public\}ld)"(?:,\s*\(long\)statusCode)?\);\s*$') {
        throw "Ve log line is not fixed/redacted: $line"
    }
}

Assert-Contains -Label 'Ve Logos hook class' -Text $veHookText -Pattern '%hook\s+BBServer'
Assert-Contains -Label 'Ve bulletin selector' -Text $veHookText -Pattern 'publishBulletin:\s*\(BBBulletin\s*\*\)bulletin\s+destinations:'
Assert-Contains -Label 'Ve exact MobileSMS filter' -Text $veHookText -Pattern '\[sectionID isEqualToString:@"com\.apple\.MobileSMS"\]'
foreach ($selectorName in @('sectionID', 'title', 'message', 'publicationDate', 'date')) {
    Assert-Contains -Label "Ve bulletin selector guard $selectorName" -Text $veHookText -Pattern ([regex]::Escape("[bulletin respondsToSelector:@selector($selectorName)]"))
}
Assert-Contains -Label 'Ve bulletin section raw field' -Text $veHookText -Pattern 'id\s+sectionValue\s*=\s*bulletin\.sectionID'
Assert-Contains -Label 'Ve bulletin title raw field' -Text $veHookText -Pattern 'id\s+senderValue\s*=\s*bulletin\.title'
Assert-Contains -Label 'Ve bulletin message raw field' -Text $veHookText -Pattern 'id\s+bodyValue\s*=\s*bulletin\.message'
Assert-Contains -Label 'Ve bulletin publication date field' -Text $veHookText -Pattern 'id\s+dateValue\s*=\s*nil'
Assert-Contains -Label 'Ve bulletin publicationDate getter' -Text $veHookText -Pattern 'dateValue\s*=\s*bulletin\.publicationDate'
Assert-Contains -Label 'Ve bulletin date fallback getter' -Text $veHookText -Pattern 'dateValue\s*=\s*bulletin\.date'
Assert-Contains -Label 'Ve bulletin section type guard' -Text $veHookText -Pattern '!\[sectionValue isKindOfClass:\[NSString class\]\]'
Assert-Contains -Label 'Ve bulletin sender type guard' -Text $veHookText -Pattern '!\[senderValue isKindOfClass:\[NSString class\]\]'
Assert-Contains -Label 'Ve bulletin body type guard' -Text $veHookText -Pattern '!\[bodyValue isKindOfClass:\[NSString class\]\]'
Assert-Contains -Label 'Ve bulletin date type guard' -Text $veHookText -Pattern '!\[dateValue isKindOfClass:\[NSDate class\]\]'
Assert-Contains -Label 'Ve bulletin section typed field' -Text $veHookText -Pattern 'NSString\s*\*sectionID\s*=\s*\(NSString\s*\*\)sectionValue'
Assert-Contains -Label 'Ve bulletin sender typed field' -Text $veHookText -Pattern 'NSString\s*\*sender\s*=\s*\(NSString\s*\*\)senderValue'
Assert-Contains -Label 'Ve bulletin body typed field' -Text $veHookText -Pattern 'NSString\s*\*body\s*=\s*\(NSString\s*\*\)bodyValue'
Assert-Contains -Label 'Ve bulletin date typed field' -Text $veHookText -Pattern 'NSDate\s*\*date\s*=\s*\(NSDate\s*\*\)dateValue'
Assert-Contains -Label 'Ve hook delegates to client' -Text $veHookText -Pattern '\[\[SMSRelayClient sharedClient\]\s+relayMessageFromSender:sender\s+body:body\s+date:date\]'
Assert-NotContains -Label 'Ve hook signing isolation' -Text $veHookText -Pattern 'CCHmac|CC_SHA256|SecRandomCopyBytes|X-Signature'
$veFilterIndex = $veHookText.IndexOf('[sectionID isEqualToString:@"com.apple.MobileSMS"]', [StringComparison]::Ordinal)
$veDelegateIndex = $veHookText.IndexOf('[[SMSRelayClient sharedClient] relayMessageFromSender:sender body:body date:date]', [StringComparison]::Ordinal)
if ($veFilterIndex -lt 0 -or $veDelegateIndex -lt 0 -or $veFilterIndex -gt $veDelegateIndex) {
    throw 'Ve MobileSMS filter must execute before relay delegation'
}
foreach ($selectorName in @('sectionID', 'title', 'message', 'publicationDate', 'date')) {
    $guardIndex = $veHookText.IndexOf("[bulletin respondsToSelector:@selector($selectorName)]", [StringComparison]::Ordinal)
    $getterIndex = $veHookText.IndexOf("bulletin.$selectorName", [StringComparison]::Ordinal)
    if ($guardIndex -lt 0 -or $getterIndex -lt 0 -or $guardIndex -gt $getterIndex) {
        throw "Ve selector guard must precede getter access: $selectorName"
    }
}
$veTypeGuardIndex = $veHookText.IndexOf('![sectionValue isKindOfClass:[NSString class]]', [StringComparison]::Ordinal)
if ($veTypeGuardIndex -lt 0 -or $veTypeGuardIndex -gt $veFilterIndex -or $veTypeGuardIndex -gt $veDelegateIndex) {
    throw 'Ve private getter type guards must execute before filter and delegation'
}

Assert-Contains -Label 'Ve Makefile architectures' -Text $veMakefileText -Pattern '(?m)^ARCHS\s*=\s*arm64\s+arm64e\s*$'
Assert-Contains -Label 'Ve Makefile SpringBoard target' -Text $veMakefileText -Pattern '(?m)^INSTALL_TARGET_PROCESSES\s*=\s*SpringBoard\s*$'
Assert-Contains -Label 'Ve Makefile source files' -Text $veMakefileText -Pattern '(?m)^VeSMSRelay_FILES\s*=\s*VeSMSRelay\.xm\s+SMSRelayClient\.m\s*$'
Assert-Contains -Label 'Ve Makefile ARC' -Text $veMakefileText -Pattern '(?m)^VeSMSRelay_CFLAGS\s*=\s*-fobjc-arc\s*$'
Assert-Contains -Label 'Ve Makefile frameworks' -Text $veMakefileText -Pattern '(?m)^VeSMSRelay_FRAMEWORKS\s*=\s*Foundation\s+Security\s*$'
Assert-Contains -Label 'Ve Makefile Theos common' -Text $veMakefileText -Pattern 'include\s+\$\(THEOS\)/makefiles/common\.mk'
Assert-Contains -Label 'Ve Makefile tweak rules' -Text $veMakefileText -Pattern 'include\s+\$\(THEOS_MAKE_PATH\)/tweak\.mk'

Assert-Contains -Label 'Ve README preference path' -Text $veReadmeText -Pattern '/var/mobile/Library/Preferences/com\.smsrelay\.ve\.plist'
Assert-Contains -Label 'Ve README disabled schema' -Text $veReadmeText -Pattern '<key>Enabled</key>\s*<false\s*/>'
Assert-Contains -Label 'Ve README empty credentials' -Text $veReadmeText -Pattern '<key>HMACSecret</key>\s*<string></string>'
Assert-Contains -Label 'Ve README private permissions' -Text $veReadmeText -Pattern 'chmod\s+0600'
Assert-Contains -Label 'Ve README build flow' -Text $veReadmeText -Pattern '(?i)make clean package|make package'
Assert-Contains -Label 'Ve README install flow' -Text $veReadmeText -Pattern '(?i)make package install|install'
Assert-Contains -Label 'Ve README SpringBoard restart' -Text $veReadmeText -Pattern '(?i)respring|restart SpringBoard'
Assert-Contains -Label 'Ve README credential rotation' -Text $veReadmeText -Pattern '(?i)rotation|rotate'
Assert-Contains -Label 'Ve README credential revoke' -Text $veReadmeText -Pattern '(?i)revoke|revocation'
Assert-Contains -Label 'Ve README credential recovery' -Text $veReadmeText -Pattern '(?i)recover|recovery'
Assert-Contains -Label 'Ve README redacted logging' -Text $veReadmeText -Pattern '(?i)redacted|status-only'
Assert-Contains -Label 'Ve README external acceptance' -Text $veReadmeText -Pattern '(?i)external acceptance'
Assert-Contains -Label 'Ve README real iPhone boundary' -Text $veReadmeText -Pattern '(?i)real iPhone'
Assert-Contains -Label 'Ve README injection boundary' -Text $veReadmeText -Pattern '(?i)injection|selector'
Assert-Contains -Label 'Ve README network boundary' -Text $veReadmeText -Pattern '(?i)real network'
Assert-Contains -Label 'Ve README integrated baseline' -Text $veReadmeText -Pattern 'a69204defc3e7fb6b14638f32dc8225807655aa9'
Assert-Contains -Label 'Ve README exclusive deployment warning' -Text $veReadmeText -Pattern '(?i)never both|do not install both|mutually exclusive'
Assert-Contains -Label 'Ve README full capture privacy warning' -Text $veReadmeText -Pattern '(?i)full API|unredacted'

Assert-Contains -Label 'Ve integration target commit' -Text $veIntegrationReadmeText -Pattern 'a69204defc3e7fb6b14638f32dc8225807655aa9'
Assert-Contains -Label 'Ve integration GPL notice' -Text $veIntegrationReadmeText -Pattern '(?i)GPL-3\.0'
Assert-Contains -Label 'Ve integration exact apply command' -Text $veIntegrationReadmeText -Pattern 'git apply'
Assert-Contains -Label 'Ve integration copy client header' -Text $veIntegrationReadmeText -Pattern 'SMSRelayClient\.h'
Assert-Contains -Label 'Ve integration copy client source' -Text $veIntegrationReadmeText -Pattern 'SMSRelayClient\.m'
Assert-Contains -Label 'Ve integration no double hook' -Text $veIntegrationReadmeText -Pattern '(?i)never both|double-process'
Assert-Contains -Label 'Ve patch client import' -Text $veIntegrationPatchText -Pattern '#import\s+"\.\./\.\./Manager/SMSRelayClient\.h"'
Assert-Contains -Label 'Ve patch Security framework' -Text $veIntegrationPatchText -Pattern 'VeCore_FRAMEWORKS\s*=\s*UIKit\s+Security'
Assert-Contains -Label 'Ve patch independent switch' -Text $veIntegrationPatchText -Pattern '!pfEnabled\s*&&\s*!smsRelayEnabled'
Assert-Contains -Label 'Ve patch MobileSMS filter' -Text $veIntegrationPatchText -Pattern 'com\.apple\.MobileSMS'
Assert-Contains -Label 'Ve patch selector guard' -Text $veIntegrationPatchText -Pattern 'respondsToSelector:@selector\(publicationDate\)'
Assert-Contains -Label 'Ve patch date fallback' -Text $veIntegrationPatchText -Pattern 'notificationDate == nil.*respondsToSelector:@selector\(date\)'

Write-Output "PASS ve_source_contract files=$($veRelativeFiles.Count) source=ve_tweak validation=static"
Write-Output "PASS adapter entrypoints present; vectors=$vectorCount"
