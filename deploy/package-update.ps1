param(
    [string]$Output = "deploy/dist/sms-relay-hub-update.zip",
    [ValidateRange(1, 2)]
    [int]$ReleaseHistory = 1
)

$ErrorActionPreference = 'Stop'
$packageScript = Join-Path $PSScriptRoot 'package.ps1'
# A server update is complete without carrying superseded client binaries.
& $packageScript -Output $Output -ReleaseHistory $ReleaseHistory
