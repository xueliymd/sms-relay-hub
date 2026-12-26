#!/system/bin/sh

set -u
umask 077

STATE_DIR=${SMS_RELAY_STATE_DIR:-/data/adb/sms-relay}
RUN_DIR=$STATE_DIR/run
CONFIG_PATH=${SMS_RELAY_CONFIG_PATH:-$STATE_DIR/config.json}
LOCK_FILE=${SMS_RELAY_LOCK_FILE:-/data/adb/sms-relay.worker.lock}
LOCK_DIR=${SMS_RELAY_LOCK_DIR:-${LOCK_FILE}.d}
WORKER_PID_PATH=$RUN_DIR/worker.pid
SERVICE_PATH=${SMS_RELAY_SERVICE_PATH:-${0%/*}/service.sh}
DISABLED_MARKER=$STATE_DIR/disabled
WAIT_SECONDS=${SMS_RELAY_WAIT_SECONDS:-30}
MODDIR=${0%/*}
if [ -n "${SMS_RELAY_RUNTIME:-}" ]; then
    RUNTIME=$SMS_RELAY_RUNTIME
elif [ -x "$MODDIR/system/bin/sms-relay-runtime" ]; then
    RUNTIME=$MODDIR/system/bin/sms-relay-runtime
else
    RUNTIME=/data/adb/modules/sms-relay-root/system/bin/sms-relay-runtime
fi
WEB_ADDRESS=127.0.0.1:35000
WEB_URL_FILE=$RUN_DIR/web.url
WEB_TOKEN_FILE=$RUN_DIR/web.token

fail() {
    printf '%s\n' "$1" >&2
    exit 1
}

for dependency in mkdir rm mv sleep cat tr; do
    command -v "$dependency" >/dev/null 2>&1 || fail "missing_dependency"
done

[ -x "$RUNTIME" ] || fail "runtime_unavailable"

mkdir -p "$STATE_DIR" "$RUN_DIR" >/dev/null 2>&1 || fail "state_unavailable"

write_disabled_marker() {
    marker_tmp=$STATE_DIR/.disabled.$$
    : > "$marker_tmp" || fail "state_unavailable"
    if ! mv -f "$marker_tmp" "$DISABLED_MARKER" >/dev/null 2>&1; then
        rm -f "$marker_tmp" >/dev/null 2>&1 || true
        fail "state_unavailable"
    fi
    worker_pid_value=$(cat "$RUN_DIR/worker.pid" 2>/dev/null || true)
    case "$worker_pid_value" in
        ''|*[!0-9]*) ;;
        *) kill -TERM "$worker_pid_value" >/dev/null 2>&1 || true; kill -USR1 "$worker_pid_value" >/dev/null 2>&1 || true ;;
    esac
}

# Probe the actual worker lock. A successful non-blocking flock means no
# service process currently owns the lock; the descriptor is then released.
worker_lock_is_free() {
    if ! command -v flock >/dev/null 2>&1; then
        directory_lock_is_free
        return $?
    fi
    exec 9>"$LOCK_FILE" || return 1
    flock_error=$RUN_DIR/.flock-error.$$
    if flock -n 9 2>"$flock_error"; then
        rm -f "$flock_error" >/dev/null 2>&1 || true
        flock -u 9 >/dev/null 2>&1 || true
        exec 9>&-
        return 0
    fi
    flock_status=$?
    exec 9>&-
    flock_detail=$(cat "$flock_error" 2>/dev/null || true)
    rm -f "$flock_error" >/dev/null 2>&1 || true
    case "$flock_detail" in
        *"Bad file descriptor"*|*"Invalid argument"*)
            directory_lock_is_free
            return $?
            ;;
    esac
    if [ "$flock_status" = 127 ]; then
        directory_lock_is_free
        return $?
    fi
    return 1
}

directory_lock_is_free() {
    if mkdir "$LOCK_DIR" 2>/dev/null; then
        rmdir "$LOCK_DIR" >/dev/null 2>&1 || true
        return 0
    fi
    stale_pid=$(cat "$LOCK_DIR/pid" 2>/dev/null || true)
    case "$stale_pid" in
        ''|*[!0-9]*) stale_lock=1 ;;
        *)
            if kill -0 "$stale_pid" >/dev/null 2>&1 && worker_pid_is_service "$stale_pid"; then
                return 1
            fi
            stale_lock=1
            ;;
    esac
    [ "${stale_lock:-0}" = 1 ] || return 1
    rm -rf "$LOCK_DIR" >/dev/null 2>&1 || return 1
    if mkdir "$LOCK_DIR" 2>/dev/null; then
        rmdir "$LOCK_DIR" >/dev/null 2>&1 || true
        return 0
    fi
    return 1
}

worker_pid() {
    [ -f "$WORKER_PID_PATH" ] || return 1
    worker_pid_value=$(cat "$WORKER_PID_PATH" 2>/dev/null || true)
    case "$worker_pid_value" in
        ''|*[!0-9]*) return 1 ;;
    esac
    printf '%s\n' "$worker_pid_value"
}

worker_pid_is_service() {
    worker_pid_value=$1
    if [ -r "/proc/$worker_pid_value/cmdline" ]; then
        worker_cmdline=$(tr '\000' ' ' < "/proc/$worker_pid_value/cmdline" 2>/dev/null || true)
        case "$worker_cmdline" in
            *service.sh*) return 0 ;;
            *) return 1 ;;
        esac
    fi
    # Some recovery shells do not expose /proc. The PID liveness check still
    # prevents the APatch/KernelSU action from relying on a shell FD probe.
    return 0
}

worker_is_running() {
    worker_pid_value=$(worker_pid) || return 1
    kill -0 "$worker_pid_value" >/dev/null 2>&1 || return 1
    worker_pid_is_service "$worker_pid_value"
}

wait_for_worker_exit() {
    wait_count=0
    while [ "$wait_count" -lt "$WAIT_SECONDS" ]; do
        if [ -f "$WORKER_PID_PATH" ]; then
            if ! worker_is_running; then
                rm -f "$WORKER_PID_PATH" >/dev/null 2>&1 || true
                return 0
            fi
        elif worker_lock_is_free; then
            return 0
        fi
        sleep 1
        wait_count=$((wait_count + 1))
    done
    if [ -f "$WORKER_PID_PATH" ]; then
        ! worker_is_running
    else
        worker_lock_is_free
    fi
}

start_worker() {
    if worker_is_running; then
        printf '%s\n' "enabled"
        return 0
    fi
    rm -f "$WORKER_PID_PATH" >/dev/null 2>&1 || true
    rm -f "$DISABLED_MARKER" >/dev/null 2>&1 || fail "state_unavailable"
    [ -f "$SERVICE_PATH" ] || fail "service_unavailable"
    if command -v setsid >/dev/null 2>&1; then
        setsid sh "$SERVICE_PATH" </dev/null >/dev/null 2>&1 &
    else
        sh "$SERVICE_PATH" </dev/null >/dev/null 2>&1 &
    fi
    wait_count=0
    while [ "$wait_count" -lt 5 ]; do
        if worker_is_running; then
            printf '%s\n' "enabled"
            return 0
        fi
        sleep 1
        wait_count=$((wait_count + 1))
    done
    fail "start_pending"
}

open_web_console() {
    if command -v setsid >/dev/null 2>&1; then
        setsid "$RUNTIME" web \
            --config "$CONFIG_PATH" \
            --state-dir "$STATE_DIR" \
            --listen "$WEB_ADDRESS" \
            --service "$SERVICE_PATH" </dev/null >/dev/null 2>&1 &
    elif command -v nohup >/dev/null 2>&1; then
        nohup "$RUNTIME" web \
            --config "$CONFIG_PATH" \
            --state-dir "$STATE_DIR" \
            --listen "$WEB_ADDRESS" \
            --service "$SERVICE_PATH" </dev/null >/dev/null 2>&1 &
    else
        "$RUNTIME" web \
            --config "$CONFIG_PATH" \
            --state-dir "$STATE_DIR" \
            --listen "$WEB_ADDRESS" \
            --service "$SERVICE_PATH" </dev/null >/dev/null 2>&1 &
    fi
    web_pid=$!
    token=
    wait_count=0
    while [ "$wait_count" -lt 5 ]; do
        token=$("$RUNTIME" web-token --state-dir "$STATE_DIR" 2>/dev/null || true)
        [ -n "$token" ] && break
        if ! kill -0 "$web_pid" >/dev/null 2>&1; then
            # A second click may have raced an existing console. Its token is
            # still valid if the existing process owns the listener.
            token=$("$RUNTIME" web-token --state-dir "$STATE_DIR" 2>/dev/null || true)
            [ -n "$token" ] && break
            fail "web_unavailable"
        fi
        sleep 1
        wait_count=$((wait_count + 1))
    done
    [ -n "$token" ] || fail "web_unavailable"
    command -v am >/dev/null 2>&1 || fail "missing_dependency"
    if ! am start -a android.intent.action.VIEW -d "http://$WEB_ADDRESS/#$token" >/dev/null 2>&1; then
        if ! am start --user 0 -a android.intent.action.VIEW -c android.intent.category.BROWSABLE -f 0x10000000 -d "http://$WEB_ADDRESS/#$token" >/dev/null 2>&1; then
            printf '%s\n' "web_open_failed" >&2
            printf '%s\n' "本机控制台地址: http://$WEB_ADDRESS/" >&2
            printf '%s\n' "完整链接文件:   $WEB_URL_FILE (执行 cat \"$WEB_URL_FILE\" 查看带令牌链接)" >&2
            printf '%s\n' "配置文件路径:   $CONFIG_PATH" >&2
            printf '%s\n' "配置目录路径:   $STATE_DIR" >&2
            printf '%s\n' "未跳转文件管理器，请手动复制上方 http 地址到浏览器打开。" >&2
            exit 1
        fi
    fi
    printf '%s\n' "web_opened"
}

service_status_value() {
    if [ -e "$DISABLED_MARKER" ]; then
        printf '%s\n' "disabled"
    elif [ ! -f "$CONFIG_PATH" ]; then
        printf '%s\n' "not_configured"
    elif [ -f "$WORKER_PID_PATH" ] && worker_is_running; then
        printf '%s\n' "enabled"
    elif [ ! -f "$WORKER_PID_PATH" ] && ! worker_lock_is_free; then
        printf '%s\n' "enabled"
    elif [ -f "$WORKER_PID_PATH" ]; then
        printf '%s\n' "worker_stopped"
    else
        printf '%s\n' "worker_stopped"
    fi
}

print_paths_summary() {
    printf '%s\n' "============================================================"
    printf '%s\n' "  SMS Relay Root 转发 · 目录与控制台地址"
    printf '%s\n' "============================================================"
    printf '  配置目录：        %s\n' "$STATE_DIR"
    printf '  配置文件：        %s\n' "$CONFIG_PATH"
    printf '  控制台地址文件：  %s\n' "$WEB_URL_FILE"
    printf '  本机控制台地址：  http://%s/\n' "$WEB_ADDRESS"
    printf '  当前服务状态：    %s\n' "$(service_status_value)"
    printf '%s\n' "------------------------------------------------------------"
    printf '%s\n' "  不自动跳转第三方文件管理器（避免部分机型点击闪退）。"
    printf '%s\n' "  请复制上面的绝对路径，到 MT 管理器 / Root 文件管理器手动打开；"
    printf '%s\n' "  或在浏览器手动输入本机控制台地址，完整链接见 web.url 文件。"
    printf '%s\n' "============================================================"
}

print_redacted_file() {
    sed \
        -e 's/\("hmac_secret"[[:space:]]*:[[:space:]]*"\)[^"]*"/\1******"/g' \
        -e 's/\("mqtt_password"[[:space:]]*:[[:space:]]*"\)[^"]*"/\1******"/g' \
        -e 's/\("token"[[:space:]]*:[[:space:]]*"\)[^"]*"/\1******"/g' \
        -e '80q' "$1" 2>/dev/null || true
}

inspect_manual_path() {
    view_target=$1
    case "$view_target" in
        \"*\") view_target=${view_target#\"}; view_target=${view_target%\"} ;;
    esac
    while [ "${#view_target}" -gt 1 ] && [ "${view_target%/}" != "$view_target" ]; do
        view_target=${view_target%/}
    done
    [ -n "$view_target" ] || view_target=$STATE_DIR
    case "$view_target" in
        /*) ;;
        *)
            printf '请输入以 / 开头的绝对路径（例如 %s）：%s\n' "$STATE_DIR" "$view_target" >&2
            return 1
            ;;
    esac
    if [ -d "$view_target" ]; then
        printf '目录存在：%s\n' "$view_target"
        printf '可手动输入到文件管理器的目录地址：%s\n' "$view_target"
        ls -la "$view_target" 2>/dev/null || ls "$view_target" 2>/dev/null || true
        return 0
    fi
    if [ -f "$view_target" ]; then
        printf '文件存在：%s\n' "$view_target"
        ls -l "$view_target" 2>/dev/null || true
        case "$view_target" in
            *.json)
                printf '%s\n' '文件内容预览（密钥/令牌字段已打码，最多 80 行）：'
                print_redacted_file "$view_target"
                ;;
            *)
                printf '如需查看完整链接或令牌，请在 Root 终端执行：cat "%s"\n' "$view_target"
                ;;
        esac
        return 0
    fi
    printf '路径不存在或当前不可读：%s\n' "$view_target" >&2
    return 1
}

copy_value_hint() {
    copy_label=$1
    copy_value=$2
    if command -v termux-clipboard-set >/dev/null 2>&1; then
        if printf '%s' "$copy_value" | termux-clipboard-set >/dev/null 2>&1; then
            printf '已复制到剪贴板（%s）：%s\n' "$copy_label" "$copy_value"
            return 0
        fi
    fi
    printf '请长按复制下面的%s（在支持复制的终端中选中即可）：\n' "$copy_label"
    printf '%s\n' "$copy_value"
    return 0
}

menu_read() {
    menu_prompt=$1
    printf '%s' "$menu_prompt" >&2
    menu_rc=1
    menu_input=
    if [ -r /dev/tty ] && [ -t 0 ]; then
        IFS= read -r menu_input < /dev/tty
        menu_rc=$?
    else
        IFS= read -r menu_input
        menu_rc=$?
    fi
    [ "$menu_rc" -eq 0 ] || return 1
    printf '%s' "$menu_input"
}

run_menu() {
    print_paths_summary
    while :; do
        printf '%s\n' "" "请选择操作序号（输入 q 或直接回车退出）："
        printf '%s\n' \
            "  1) 启动本机 Web 控制台并用浏览器打开（仅 http 链接）" \
            "  2) 重新显示配置目录 / 配置文件 / web.url 地址说明" \
            "  3) 手动输入目录或文件绝对路径查看（不跳转文件管理器）" \
            "  4) 复制目录地址（Termux 自动复制，否则打印供长按复制）" \
            "  5) 启动 / 恢复短信转发" \
            "  6) 停止短信转发（保留配置与队列）" \
            "  7) 刷新当前服务状态" \
            "  0) 退出"
        menu_choice=$(menu_read "请输入序号 [0-7/q]: ") || {
            printf '\n%s\n' "未检测到交互输入，已正常退出菜单（退出码 0）。"
            return 0
        }
        case "$menu_choice" in
            1)
                ( open_web_console ) || printf '%s\n' "控制台未能自动打开，请按上方提示手动复制地址。"
                ;;
            2)
                print_paths_summary
                ;;
            3)
                menu_path=$(menu_read "请输入目录或文件绝对路径（直接回车默认 $STATE_DIR）：") || {
                    printf '\n%s\n' "输入结束，已退出菜单。"
                    return 0
                }
                ( inspect_manual_path "${menu_path:-$STATE_DIR}" ) || true
                ;;
            4)
                menu_which=$(menu_read "输入要复制的目标（1=配置目录，2=配置文件，3=web.url 路径，默认 1）：") || {
                    printf '\n%s\n' "输入结束，已退出菜单。"
                    return 0
                }
                case "${menu_which:-1}" in
                    2) copy_value_hint "配置文件路径" "$CONFIG_PATH" ;;
                    3) copy_value_hint "控制台地址文件路径" "$WEB_URL_FILE" ;;
                    *) copy_value_hint "配置目录路径" "$STATE_DIR" ;;
                esac
                ;;
            5)
                ( start_worker ) || printf '%s\n' "启动未完成，请稍后重试或执行 action.sh status 查看状态。"
                ;;
            6)
                (
                    write_disabled_marker
                    if wait_for_worker_exit; then
                        printf '%s\n' "disabled"
                    else
                        printf '%s\n' "stop_pending"
                    fi
                ) || true
                ;;
            7)
                printf '当前服务状态：%s\n' "$(service_status_value)"
                ;;
            0|q|Q|"")
                printf '%s\n' "已退出菜单。"
                return 0
                ;;
            *)
                printf '无法识别的输入：%s（请输入 0-7 或 q）\n' "$menu_choice"
                ;;
        esac
    done
}

case "${1:-web}" in
    web|console)
        open_web_console
        ;;
    start|enable)
        # A current worker is tracked by PID. Legacy installs without a PID
        # file still use one final lock probe for upgrade compatibility.
        if [ ! -f "$WORKER_PID_PATH" ] && ! worker_lock_is_free; then
            printf '%s\n' "start_pending" >&2
            exit 1
        fi
        start_worker
        ;;
    stop|disable)
        write_disabled_marker
        if ! wait_for_worker_exit; then
            printf '%s\n' "stop_pending" >&2
            exit 1
        fi
        printf '%s\n' "disabled"
        ;;
    revoke)
        write_disabled_marker
        if ! wait_for_worker_exit; then
            printf '%s\n' "revoke_pending" >&2
            exit 1
        fi
        printf '%s\n' "credential_revocation_required"
        ;;
    rotate)
        printf '%s\n' "credential_rotation_requires_stop" >&2
        exit 1
        ;;
    status)
        service_status_value
        ;;
    menu|ui)
        run_menu
        ;;
    paths|info)
        print_paths_summary
        ;;
    view|open-path)
        view_arg=${2:-}
        if [ -z "$view_arg" ] && [ -t 0 ]; then
            view_arg=$(menu_read "请输入目录或文件绝对路径（默认 $STATE_DIR）：") || view_arg=
            printf '\n'
        fi
        inspect_manual_path "${view_arg:-$STATE_DIR}"
        ;;
    *)
        printf '%s\n' "usage_error" >&2
        exit 1
        ;;
esac
