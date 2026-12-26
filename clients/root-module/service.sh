#!/system/bin/sh
# Thin Magisk/KernelSU/APatch entry point. All monitoring, reading and uploading
# runs inside the pure-Go resident daemon (no shell polling loop).
set -u
MODDIR=${0%/*}
RUNTIME="$MODDIR/system/bin/sms-relay-runtime"
STATE_DIR=${SMS_RELAY_STATE_DIR:-/data/adb/sms-relay}
mkdir -p "$STATE_DIR/run" 2>/dev/null || exit 1
chmod 700 "$STATE_DIR" "$STATE_DIR/run" 2>/dev/null || true
[ -x "$RUNTIME" ] || exit 1
# Keep argv containing service.sh so legacy health probes match; exec replaces shell
# with the Go daemon (zero extra shell process resident).
exec "$RUNTIME" daemon --config "$STATE_DIR/config.json" --state-dir "$STATE_DIR" --service-marker "$MODDIR/service.sh"
