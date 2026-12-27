package main

import (
	"context"
	"fmt"
	"os"
	"os/exec"
	"strconv"
	"strings"
	"testing"
	"time"
)

type realCommandExecutor struct{}

func (realCommandExecutor) Run(ctx context.Context, binary string, args ...string) ([]byte, error) {
	cmd := exec.CommandContext(ctx, binary, args...)
	out, err := cmd.CombinedOutput()
	if err != nil {
		return out, fmt.Errorf("%v: %s", err, strings.TrimSpace(string(out)))
	}
	return out, nil
}

func maskPhoneForTest(phone string) string {
	p := strings.TrimSpace(phone)
	if len(p) >= 7 {
		return p[:3] + "****" + p[len(p)-4:]
	}
	if p == "" {
		return "<empty>"
	}
	return "<short>"
}

// TestOnDeviceRealBuildEvent runs ONLY when RUN_ONDEVICE_SIM_TEST=1 as root on a device.
// It performs read-only content queries and calls the exact production buildEvent path.
func TestOnDeviceRealBuildEvent(t *testing.T) {
	if os.Getenv("RUN_ONDEVICE_SIM_TEST") != "1" {
		t.Skip("set RUN_ONDEVICE_SIM_TEST=1 on rooted device to run")
	}
	runner := contentProviderRunner{
		executor:      realCommandExecutor{},
		binary:        "/system/bin/content",
		dumpsysBinary: "/system/bin/dumpsys",
		userID:        0,
	}
	ctx, cancel := context.WithTimeout(context.Background(), 45*time.Second)
	defer cancel()

	profiles, err := runner.ListSIMProfiles(ctx)
	if err != nil {
		t.Fatalf("ListSIMProfiles failed: %v", err)
	}
	fmt.Printf("ACTIVE PROFILES COUNT: %d\n", len(profiles))
	for _, p := range profiles {
		slot, sub := -1, -1
		if p.SlotIndex != nil {
			slot = *p.SlotIndex
		}
		if p.SubscriptionID != nil {
			sub = *p.SubscriptionID
		}
		fmt.Printf("  ACTIVE slot=%d subId=%d simId=%v carrier=%s phone=%s\n",
			slot, sub, p.SIMID, p.CarrierName, maskPhoneForTest(p.PhoneNumber))
	}
	if len(profiles) == 0 {
		t.Fatal("expected active SIM profiles, got 0")
	}
	for _, p := range profiles {
		if p.SlotIndex == nil || *p.SlotIndex < 0 {
			t.Fatalf("historical profile (SlotIndex nil/negative) leaked into active list: %+v", p)
		}
		if p.PhoneNumber == "NULL" {
			t.Fatalf("literal NULL leaked as phone number: %+v", p)
		}
	}

	ids, err := runner.ListIDs(ctx, 0, false)
	if err != nil {
		t.Fatalf("ListIDs failed: %v", err)
	}
	var maxID int64
	for _, id := range ids {
		if id > maxID {
			maxID = id
		}
	}
	rows, err := runner.ReadRows(ctx, smsBatchProjection, "_id > ?", []string{strconv.FormatInt(maxID-30, 10)})
	if err != nil {
		t.Fatalf("ReadRows failed: %v", err)
	}
	reader := &providerReader{
		runner:      runner,
		fields:      runner,
		simProfiles: runner,
		stateDir:    "",
	}
	fmt.Printf("CHECKING %d recent inbox rows via production buildEvent (no SMS body printed):\n", len(rows))
	for _, row := range rows {
		rowID, _ := strconv.ParseInt(row["_id"], 10, 64)
		dateMs, _ := strconv.ParseInt(row["date"], 10, 64)
		ev := reader.buildEvent(ctx, rowID, row["address"], row["body"], dateMs, func(field string) (string, bool) {
			v, ok := row[field]
			return v, ok
		})
		slot := -1
		if ev.SIMSlot != nil {
			slot = *ev.SIMSlot
		}
		sub := -1
		if ev.Metadata.SubscriptionID != nil {
			sub = *ev.Metadata.SubscriptionID
		}
		sim := -1
		if ev.Metadata.SIMID != nil {
			sim = *ev.Metadata.SIMID
		}
		fmt.Printf("  row=%d raw_sub_id=%q raw_sim_id=%q -> out_slot=%d out_subId=%d out_simId=%d phone=%s carrier=%s\n",
			rowID, row["sub_id"], row["sim_id"], slot, sub, sim, maskPhoneForTest(ev.Metadata.PhoneNumber), ev.Metadata.CarrierName)
		if ev.Metadata.PhoneNumber == "NULL" {
			t.Fatalf("event %d leaked literal NULL phone", rowID)
		}
	}
}
