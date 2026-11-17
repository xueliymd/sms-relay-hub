[CmdletBinding()]
param()

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

# Load only the real text validator, without starting the full Root runtime suite.
$sourcePath = Join-Path $PSScriptRoot 'verify_vectors.ps1'
$tokens = $null
$parseErrors = $null
$ast = [Management.Automation.Language.Parser]::ParseFile($sourcePath, [ref]$tokens, [ref]$parseErrors)
if ($parseErrors.Count -ne 0) { throw 'Vector harness has PowerShell syntax errors' }
$validator = $ast.Find({
    param($node)
    $node -is [Management.Automation.Language.FunctionDefinitionAst] -and
        $node.Name -eq 'Assert-AsciiUtf8LfFile'
}, $true)
if ($null -eq $validator) { throw 'Production text validator is missing' }
. ([scriptblock]::Create($validator.Extent.Text))

$tempParent = [IO.Path]::GetFullPath([IO.Path]::GetTempPath()).TrimEnd('\', '/')
$caseRoot = Join-Path $tempParent ('sms-relay-text-contract-' + [guid]::NewGuid().ToString('N'))
[void](New-Item -ItemType Directory -Path $caseRoot)
$caseRoot = (Resolve-Path -LiteralPath $caseRoot).Path
$utf8 = [Text.UTF8Encoding]::new($false, $true)
# Use code points so this test itself stays ASCII on Windows PowerShell 5.1.
$unicode = ([string][char]0x4E2D) + ([string][char]0x6587) + [char]10
$cases = @(
    @{ Name = 'ascii_source'; Bytes = $utf8.GetBytes("source`n"); AllowUnicode = $false; Error = '' },
    @{ Name = 'utf8_guide'; Bytes = $utf8.GetBytes($unicode); AllowUnicode = $true; Error = '' },
    @{ Name = 'ascii_gate_preserved'; Bytes = $utf8.GetBytes($unicode); AllowUnicode = $false; Error = 'ASCII text only' },
    @{ Name = 'ascii_guide'; Bytes = $utf8.GetBytes("guide`n"); AllowUnicode = $true; Error = '' },
    @{ Name = 'empty'; Bytes = [byte[]]@(); AllowUnicode = $true; Error = 'must not be empty' },
    @{ Name = 'bom'; Bytes = [byte[]]@(0xEF, 0xBB, 0xBF, 0x41, 10); AllowUnicode = $true; Error = 'without a BOM' },
    @{ Name = 'crlf'; Bytes = $utf8.GetBytes("guide`r`n"); AllowUnicode = $true; Error = 'LF line endings' },
    @{ Name = 'missing_final_lf'; Bytes = $utf8.GetBytes('guide'); AllowUnicode = $true; Error = 'end with LF' },
    @{ Name = 'invalid_utf8'; Bytes = [byte[]]@(0xC3, 0x28, 10); AllowUnicode = $true; Error = 'valid UTF-8' }
)
$passed = 0
try {
    foreach ($case in $cases) {
        $path = Join-Path $caseRoot ($case.Name + '.txt')
        [IO.File]::WriteAllBytes($path, $case.Bytes)
        $errorText = ''
        try {
            Assert-AsciiUtf8LfFile -Label $case.Name -Path $path -AllowUnicode:($case.AllowUnicode)
        } catch {
            $errorText = $_.Exception.Message
        }
        if ($case.Error -eq '') {
            if ($errorText -ne '') { throw "$($case.Name) unexpectedly failed: $errorText" }
        } elseif (-not $errorText.Contains($case.Error)) {
            throw "$($case.Name) did not reject the invalid fixture for the expected reason"
        }
        $passed++
    }
    $missingRejected = $false
    try {
        Assert-AsciiUtf8LfFile -Label 'absent' -Path (Join-Path $caseRoot 'missing.txt') -AllowUnicode
    } catch {
        $missingRejected = $_.Exception.Message.Contains('absent:')
    }
    if (-not $missingRejected) { throw 'Missing artifacts must still be rejected' }
    $passed++
} finally {
    # Delete only this test's resolved, uniquely named temporary directory.
    $resolved = (Resolve-Path -LiteralPath $caseRoot).Path
    if ((Split-Path -Parent $resolved) -ne $tempParent -or
        (Split-Path -Leaf $resolved) -notmatch '^sms-relay-text-contract-[0-9a-f]{32}$') {
        throw 'Refusing to clean an unexpected test directory'
    }
    Remove-Item -LiteralPath $resolved -Recurse -Force
}
Write-Output "PASS artifact_text_contract cases=$passed invalid_utf8_and_ascii_gates=preserved"
