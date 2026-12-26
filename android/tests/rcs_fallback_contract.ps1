$ErrorActionPreference = "Stop"

$androidRoot = Split-Path -Parent $PSScriptRoot
$mainRoot = Join-Path $androidRoot "app/src/main"
$srcRoot = Join-Path $mainRoot "java/io/smsrelay/collector"

function Require-Match([string]$Path, [string]$Pattern, [string]$Description) {
    if (-not (Test-Path -LiteralPath $Path)) { throw "Missing file: $Path" }
    $content = Get-Content -Raw -Encoding UTF8 -LiteralPath $Path
    if ($content -notmatch $Pattern) { throw "Missing contract '$Description' in $Path" }
}

function Require-NoMatch([string]$Path, [string]$Pattern, [string]$Description) {
    if (-not (Test-Path -LiteralPath $Path)) { throw "Missing file: $Path" }
    $content = Get-Content -Raw -Encoding UTF8 -LiteralPath $Path
    if ($content -match $Pattern) { throw "Forbidden contract '$Description' in $Path" }
}

$manifest = Join-Path $mainRoot "AndroidManifest.xml"
Require-Match $manifest 'android:name="\.RcsNotificationListenerService"' "manifest declares RCS notification listener"
Require-Match $manifest 'android:permission="android.permission\.BIND_NOTIFICATION_LISTENER_SERVICE"' "listener protected by signature permission"
Require-Match $manifest '<action android:name="android\.service\.notification\.NotificationListenerService" />' "listener service intent filter"
Require-Match $manifest '<data android:scheme="sms" />' "queries scoped to sms scheme without QUERY_ALL_PACKAGES"
Require-NoMatch $manifest 'android\.permission\.QUERY_ALL_PACKAGES' "no broad QUERY_ALL_PACKAGES permission"

$listener = Join-Path $srcRoot "RcsNotificationListenerService.kt"
Require-Match $listener 'RcsEnvironmentProbe\.messagingPackages\(appContext\)' "listener checks dynamic messaging package allowlist"
Require-Match $listener 'RcsFallbackSettings\.isNotifEnabled\(appContext\)' "listener honors user fallback switch"
Require-Match $listener 'RcsMessageCore\.shouldSkipNotification' "listener filters ongoing and summary notifications"
Require-Match $listener 'RcsMessageCore\.isRedactedOrMasked' "listener blocks redacted/masked bodies"
Require-Match $listener 'SmsCrossChannelDeduplicator\.checkAndMark' "listener deduplicates against SMS channels"
Require-Match $listener 'RcsMessageCore\.NOTIFICATION_SETTLE_DELAY_MS' "listener delays to let SMS broadcast win"
Require-Match $listener 'NotificationFreshnessGuard' "listener guards against notification replay on bind and bundle history"
Require-Match $listener 'markConnected' "listener baselines pre-existing shade notifications on connect"
Require-Match $listener 'isAlreadyInSmsInbox' "listener defers ordinary SMS present in inbox to broadcast with exact SIM"
Require-Match $listener 'bodiesRepresentSameMessage' "listener inbox cross-check matches rewritten notification summaries"
Require-Match $listener 'requestRebind' "listener requests rebind on disconnect"
Require-NoMatch $listener 'catch \(_:\s*(Throwable|Error)\)' "listener does not swallow fatal VM errors"
Require-NoMatch $listener '(Log\.|println|printStackTrace)' "listener never logs SMS content or tokens"

$payload = Join-Path $srcRoot "SmsRelayPayload.kt"
Require-Match $payload 'fun fromRcsNotification' "RCS payload factory exists"
Require-Match $payload 'source = "android_app"' "RCS payload uses enrolled android_app source"

$observer = Join-Path $srcRoot "SmsInboxObserverController.kt"
Require-Match $observer 'Telephony\.Sms\.Inbox\.CONTENT_URI' "observer watches system SMS inbox"
Require-Match $observer 'initializeCursorFromDb' "observer initializes cursor to current max id"
Require-Match $observer 'MAX_AGE_MS' "observer drops stale backup rows"
Require-Match $observer 'SmsCrossChannelDeduplicator\.checkAndMark' "observer deduplicates against broadcast"
Require-Match $observer 'KEY_LAST_ROW_ID, highestSeen' "observer persists cursor progress"
Require-NoMatch $observer '(Log\.|println|printStackTrace)' "observer never logs SMS content"

$probe = Join-Path $srcRoot "RcsEnvironmentProbe.kt"
$core = Join-Path $srcRoot "RcsMessageCore.kt"
Require-Match $probe 'Telephony\.Sms\.getDefaultSmsPackage' "probe uses public Telephony default SMS lookup"
Require-Match $probe 'RcsMessageCore\.SETTING_RULES' "probe reads shared setting rule table"
Require-Match $core 'pref_rcs_maap_enable' "rules include MIUI MAAP switch"
Require-Match $core 'pref_key_forbid_read_verification_code' "rules include ColorOS verification-code protection"
Require-Match $core 'switch_key_rcs_message' "rules include ColorOS RCS switch"
Require-Match $core 'CODE_TOKEN_DEDUP_WINDOW_MS' "core dedups rewritten summaries by code token within bounded window"
Require-Match $core 'fun extractCodeTokens' "core extracts code-relevant digit tokens ignoring years"
Require-Match (Join-Path $srcRoot "SmsCrossChannelDeduplicator.kt") 'tokenHashes' "deduplicator persists token hashes across process restarts"
Require-Match (Join-Path $srcRoot "RcsFallbackSettings.kt") 'getBoolean\(KEY_NOTIF_ENABLED, false\)' "notification fallback defaults OFF so SMS broadcast SIM/body stays authoritative"
Require-Match $probe 'RECEIVE_SENSITIVE_NOTIFICATIONS' "probe checks Android 15 sensitive notification op"
Require-Match $probe '"android:receive_sensitive_notifications"' "probe uses canonical OPSTR for AppOpsManager API (short shell name throws IllegalArgumentException)"
Require-Match $probe '\.setPackage\(pkg\)' "ROM settings intents scoped to target SMS package"

Write-Output "PASS: Android RCS and multi-channel fallback contract"
