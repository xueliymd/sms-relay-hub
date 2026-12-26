package main

import (
	"context"
	"encoding/json"
	"os"
	"os/exec"
	"regexp"
	"strconv"
	"strings"
	"time"
)

// Root RCS / 5G dynamic environment probe.
//
// Root module reads the system SMS store (content://sms/inbox and mmssms.db); it is not an
// Android BroadcastReceiver and does not listen to SMS_RECEIVED. On many ROMs 5G messages still
// land in SMS store as normal SMS rows (Root module forwards them normally). When MAAP / RCS /
// free-network-SMS routes messages purely over IP without writing SMS rows, Root cannot see them
// in mmssms.db — this probe detects the actual per-ROM keys so users know what to turn off.

const rootRCSProbeCoverageNote = "Root 模块读取系统短信库（content://sms/inbox 增量与 mmssms.db 游标），不是监听短信广播。开启 5G 消息后若运营商仍下发普通 SMS 并写入短信库，Root 模块可正常秒级监控；纯 RCS/MAAP 只走数据网络且不写入短信库时 Root 模块从库里读不到，需关闭下方检测出的开启项，或在该机配合安卓采集端 App（非纯 Root 场景）的通知兜底。"

type rcsCommandRunner func(ctx context.Context, name string, args ...string) (string, error)

type rcsProbeRule struct {
	Key        string
	Label      string
	Kind       string // "rcs_channel" or "verify_protection"
	Namespaces []string
}

type rcsSettingObservation struct {
	Key        string `json:"key"`
	Namespace  string `json:"namespace"`
	Label      string `json:"label"`
	Kind       string `json:"kind"`
	Value      int    `json:"value"`
	Enabled    bool   `json:"enabled"`
	FixCommand string `json:"fix_command"`
}

type rcsProbeReport struct {
	GeneratedAt       string                  `json:"generated_at"`
	Brand             string                  `json:"brand"`
	Manufacturer      string                  `json:"manufacturer"`
	Model             string                  `json:"model"`
	SDK               int                     `json:"sdk"`
	AndroidRelease    string                  `json:"android_release"`
	ROMFamily         string                  `json:"rom_family"`
	DefaultSMSPackage string                  `json:"default_sms_package"`
	MonitorMode       string                  `json:"monitor_mode"`
	Observations      []rcsSettingObservation `json:"observations"`
	EnabledRisks      []rcsSettingObservation `json:"enabled_risks"`
	Warnings          []string                `json:"warnings"`
	SuggestedFixes    []string                `json:"suggested_fixes"`
	CoverageNote      string                  `json:"coverage_note"`
}

var rootRCSProbeRules = []rcsProbeRule{
	{Key: "pref_rcs_maap_enable", Label: "MAAP 行业 5G 消息/Chatbot", Kind: "rcs_channel", Namespaces: []string{"system", "secure"}},
	{Key: "pref_rcs_enable", Label: "RCS / 5G 消息主开关", Kind: "rcs_channel", Namespaces: []string{"system", "secure"}},
	{Key: "switch_key_rcs_message", Label: "5G 消息 / 网络消息开关", Kind: "rcs_channel", Namespaces: []string{"system", "secure"}},
	{Key: "rcs_enable_cm", Label: "移动 RCS 通道", Kind: "rcs_channel", Namespaces: []string{"system", "secure"}},
	{Key: "pref_free_network_sms_enable", Label: "免费网络短信", Kind: "rcs_channel", Namespaces: []string{"system", "secure"}},
	{Key: "free_network_sms_switch", Label: "免费网络短信", Kind: "rcs_channel", Namespaces: []string{"system", "secure"}},
	{Key: "rcs_switch", Label: "增强信息 / RCS", Kind: "rcs_channel", Namespaces: []string{"system", "secure", "global"}},
	{Key: "hw_rcs_switch", Label: "增强信息 / RCS", Kind: "rcs_channel", Namespaces: []string{"system", "secure", "global"}},
	{Key: "pref_key_forbid_read_verification_code", Label: "禁止读取验证码保护", Kind: "verify_protection", Namespaces: []string{"system", "secure"}},
	{Key: "sms_verify_code_protect", Label: "验证码安全保护", Kind: "verify_protection", Namespaces: []string{"system", "secure"}},
	{Key: "key_sms_verify_code_protect", Label: "验证码安全保护", Kind: "verify_protection", Namespaces: []string{"system", "secure"}},
}

var rootPackageNamePattern = regexp.MustCompile(`^[A-Za-z_][A-Za-z0-9_]*(\.[A-Za-z_][A-Za-z0-9_]*)+$`)

func resolveSystemTool(primary string, fallback string) string {
	if info, err := os.Stat(primary); err == nil && !info.IsDir() {
		return primary
	}
	return fallback
}

func defaultRCSCommandRunner(ctx context.Context, name string, args ...string) (string, error) {
	out, err := exec.CommandContext(ctx, name, args...).CombinedOutput()
	return string(out), err
}

func probeRCSWithRunner(parent context.Context, run rcsCommandRunner, now time.Time) rcsProbeReport {
	ctx, cancel := context.WithTimeout(parent, 20*time.Second)
	defer cancel()

	settingsBin := resolveSystemTool("/system/bin/settings", "settings")
	getpropBin := resolveSystemTool("/system/bin/getprop", "getprop")
	cmdBin := resolveSystemTool("/system/bin/cmd", "cmd")

	runShort := func(name string, args ...string) string {
		if ctx.Err() != nil {
			return ""
		}
		subCtx, subCancel := context.WithTimeout(ctx, 2500*time.Millisecond)
		defer subCancel()
		out, err := run(subCtx, name, args...)
		if err != nil && strings.TrimSpace(out) == "" {
			return ""
		}
		return strings.TrimSpace(out)
	}
	getProp := func(key string) string {
		v := runShort(getpropBin, key)
		if strings.EqualFold(v, "null") {
			return ""
		}
		return v
	}

	brand := getProp("ro.product.brand")
	manufacturer := getProp("ro.product.manufacturer")
	model := getProp("ro.product.model")
	release := getProp("ro.build.version.release")
	sdkText := getProp("ro.build.version.sdk")
	sdk, _ := strconv.Atoi(sdkText)
	miuiVer := getProp("ro.miui.ui.version.name")
	oplusVer := getProp("ro.build.version.oplusrom")
	if oplusVer == "" {
		oplusVer = getProp("ro.oplus.image.system.version")
	}
	emuiVer := getProp("ro.build.version.emui")
	vivoVer := getProp("ro.vivo.os.version")

	romFamily := detectROMFamily(brand, manufacturer, miuiVer, oplusVer, emuiVer, vivoVer)
	defaultSMS := probeDefaultSMSPackage(getProp("persist.sys.default_sms_pkg"), runShort(settingsBin, "get", "secure", "sms_default_application"), runShort(cmdBin, "package", "resolve-activity", "--brief", "-a", "android.intent.action.SENDTO", "-d", "sms:"))

	report := rcsProbeReport{
		GeneratedAt:       now.UTC().Format(time.RFC3339),
		Brand:             brand,
		Manufacturer:      manufacturer,
		Model:             model,
		SDK:               sdk,
		AndroidRelease:    release,
		ROMFamily:         romFamily,
		DefaultSMSPackage: defaultSMS,
		MonitorMode:       "短信库监听（content://sms/inbox 增量 + mmssms.db 游标，非广播监听）",
		Observations:      make([]rcsSettingObservation, 0),
		EnabledRisks:      make([]rcsSettingObservation, 0),
		Warnings:          make([]string, 0),
		SuggestedFixes:    make([]string, 0),
		CoverageNote:      rootRCSProbeCoverageNote,
	}

	seenFix := make(map[string]bool)
	seenKeyLabel := make(map[string]bool)
	for _, rule := range rootRCSProbeRules {
		for _, namespace := range rule.Namespaces {
			raw := runShort(settingsBin, "get", namespace, rule.Key)
			lower := strings.ToLower(raw)
			if raw == "" || lower == "null" || strings.Contains(raw, "\n") {
				continue
			}
			var value int
			var ok bool
			switch lower {
			case "true":
				value, ok = 1, true
			case "false":
				value, ok = 0, true
			default:
				value, ok = parseStrictInt(raw)
			}
			if !ok {
				continue
			}
			enabled := value > 0
			fix := "settings put " + namespace + " " + rule.Key + " 0"
			obs := rcsSettingObservation{
				Key:        rule.Key,
				Namespace:  namespace,
				Label:      rule.Label,
				Kind:       rule.Kind,
				Value:      value,
				Enabled:    enabled,
				FixCommand: fix,
			}
			report.Observations = append(report.Observations, obs)
			if enabled {
				report.EnabledRisks = append(report.EnabledRisks, obs)
				// Avoid duplicate fix lines when two keys point to same switch label.
				fixKey := namespace + "|" + rule.Key
				if !seenFix[fixKey] {
					seenFix[fixKey] = true
					report.SuggestedFixes = append(report.SuggestedFixes, fix)
				}
				labelKey := rule.Kind + "|" + rule.Label + "|" + rule.Key
				if !seenKeyLabel[labelKey] {
					seenKeyLabel[labelKey] = true
					switch rule.Kind {
					case "verify_protection":
						report.Warnings = append(report.Warnings, rule.Label+"已开启（"+rule.Key+"="+strconv.Itoa(value)+"，可能拦截或打码第三方/Root 读取的验证码）")
					default:
						if rule.Key == "pref_rcs_maap_enable" {
							report.Warnings = append(report.Warnings, "MAAP 行业 5G 消息仍开启（即使 5G 消息主开关已关，运营商/商户 1069 验证码仍可能走它且不写短信库）")
						} else {
							report.Warnings = append(report.Warnings, rule.Label+"已开启（"+namespace+"."+rule.Key+"="+strconv.Itoa(value)+"）")
						}
					}
				}
			}
			break // first namespace that exposes this key wins
		}
	}
	return report
}

func detectROMFamily(brand, manufacturer, miuiVer, oplusVer, emuiVer, vivoVer string) string {
	b := strings.ToLower(brand + " " + manufacturer)
	switch {
	case strings.TrimSpace(miuiVer) != "":
		return "MIUI / HyperOS"
	case strings.TrimSpace(oplusVer) != "" || strings.Contains(b, "oppo") || strings.Contains(b, "oneplus") || strings.Contains(b, "realme"):
		return "ColorOS / OxygenOS"
	case strings.TrimSpace(emuiVer) != "" || strings.Contains(b, "huawei") || strings.Contains(b, "honor"):
		return "EMUI / HarmonyOS / MagicOS"
	case strings.TrimSpace(vivoVer) != "" || strings.Contains(b, "vivo") || strings.Contains(b, "iqoo"):
		return "OriginOS / FuntouchOS"
	case strings.Contains(b, "samsung"):
		return "Samsung OneUI"
	default:
		return "Android / AOSP"
	}
}

func probeDefaultSMSPackage(settingsValue, secureValue, cmdOutput string) string {
	candidates := []string{settingsValue, secureValue}
	lines := strings.Split(cmdOutput, "\n")
	for idx := len(lines) - 1; idx >= 0; idx-- {
		line := strings.TrimSpace(lines[idx])
		if strings.Contains(line, "/") {
			candidates = append(candidates, strings.SplitN(line, "/", 2)[0])
		}
	}
	for _, c := range candidates {
		c = strings.TrimSpace(c)
		if c == "" || strings.EqualFold(c, "null") || c == "android" || c == "com.android.internal.app" {
			continue
		}
		if len(c) <= 150 && rootPackageNamePattern.MatchString(c) {
			return c
		}
	}
	return ""
}

func parseStrictInt(raw string) (int, bool) {
	s := strings.TrimSpace(raw)
	if s == "" {
		return 0, false
	}
	n, err := strconv.ParseInt(s, 10, 32)
	if err != nil {
		return 0, false
	}
	return int(n), true
}

func runRootRCSProbe(ctx context.Context) rcsProbeReport {
	return probeRCSWithRunner(ctx, defaultRCSCommandRunner, time.Now())
}

func marshalRCSProbeJSON(report rcsProbeReport) string {
	data, err := json.MarshalIndent(report, "", "  ")
	if err != nil {
		return "{}"
	}
	return string(data)
}
