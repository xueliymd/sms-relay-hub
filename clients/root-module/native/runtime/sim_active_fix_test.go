package main

import (
	"context"
	"strings"
	"testing"
)

type fakeSIMExecutor struct {
	isubRaw []byte
	rows    map[string][]byte
	calls   int
}

func (f *fakeSIMExecutor) Run(ctx context.Context, binary string, args ...string) ([]byte, error) {
	f.calls++
	if len(args) > 0 && args[0] == "isub" {
		return f.isubRaw, nil
	}
	proj := ""
	for i, a := range args {
		if a == "--projection" && i+1 < len(args) {
			proj = args[i+1]
		}
	}
	if b, ok := f.rows[proj]; ok {
		return b, nil
	}
	return nil, &testSimErr{msg: "no such column for projection " + proj}
}

type testSimErr struct{ msg string }

func (e *testSimErr) Error() string { return e.msg }

func TestListSIMProfilesOnlyActiveSIMsMIUI(t *testing.T) {
	exec := &fakeSIMExecutor{
		isubRaw: []byte(`SubscriptionController:
 defaultSubId=5
 sSlotIndexToSubId[0]: subIds=0=[6]
 sSlotIndexToSubId[1]: subIds=1=[5]
 ActiveSubInfoList:
  {id=6 iccId=111 simSlotIndex=0 carrierName=中国电信 mNumber=[****] displayName=中国电信}
  {id=5 iccId=222 simSlotIndex=1 carrierName=中国电信 mNumber=[****] displayName=中国电信}
 ActiveSubInfoList in the DB:
  {id=5 iccId=222 simSlotIndex=1 carrierName=中国电信 mNumber=[****]}
  {id=1 iccId=333 simSlotIndex=-1 carrierName=中国移动 mNumber=[****]}
2026-12-26 - Active subscription info list changed. [{id=4 simSlotIndex=0 carrierName=中国联通}]
`),
		rows: map[string][]byte{
			"_id,sim_id,number,carrier_name": []byte("Row: 0 _id=1, sim_id=-1, number=13800000001, carrier_name=中国移动\n" +
				"Row: 1 _id=2, sim_id=-1, number=13800000002, carrier_name=中国联通\n" +
				"Row: 2 _id=5, sim_id=1, number=18100000005, carrier_name=中国电信\n" +
				"Row: 3 _id=6, sim_id=0, number=18100000006, carrier_name=中国电信\n"),
		},
	}
	runner := contentProviderRunner{executor: exec, binary: "/system/bin/content", dumpsysBinary: "/system/bin/dumpsys", userID: 0}
	profiles, err := runner.ListSIMProfiles(context.Background())
	if err != nil {
		t.Fatal(err)
	}
	if len(profiles) != 2 {
		t.Fatalf("expected only 2 active SIMs, got %d: %+v", len(profiles), profiles)
	}
	for _, p := range profiles {
		if p.SlotIndex == nil || p.SubscriptionID == nil {
			t.Fatalf("missing slot/subId: %+v", p)
		}
		if (*p.SubscriptionID == 5 && p.PhoneNumber != "18100000005") ||
			(*p.SubscriptionID == 6 && p.PhoneNumber != "18100000006") {
			t.Fatalf("wrong phone number mapping: %+v", p)
		}
	}
	// MIUI sms row has sub_id=-1, sim_id=5 -> must resolve to slot 1, subId 5, phone of SIM5
	snap, ok := chooseSIMSnapshot(profiles, nil, intPtrValue(5), nil)
	if !ok || snap.SlotIndex == nil || *snap.SlotIndex != 1 || snap.PhoneNumber != "18100000005" {
		t.Fatalf("MIUI sim_id=5 resolution failed: %+v ok=%v", snap, ok)
	}
}

func TestParseDumpsysFieldBoundarySafe(t *testing.T) {
	line := ` subIds=0=[6] id=6 cardId=8986 simSlotIndex=0 carrierName=中国电信`
	if v, ok := parseDumpsysField(line, "id"); !ok || v != "6" {
		t.Fatalf("expected id=6, got %q ok=%v", v, ok)
	}
	if v, ok := parseDumpsysField(line, "simSlotIndex"); !ok || v != "0" {
		t.Fatalf("expected simSlotIndex=0, got %q ok=%v", v, ok)
	}
}

func TestModernAndroidActiveSubscriptionsOnly(t *testing.T) {
	raw := []byte(`SubscriptionManagerService:
Logical SIM slot sub id mapping:
  Logical SIM slot 0: subId=2
  Logical SIM slot 1: subId=3
Active subscriptions:
  [SubscriptionInfoInternal: id=2 iccId=aaa simSlotIndex=0 portIndex=0 displayName=中国联通1 carrierName=中国联通 number=[****] numberFromIms=13100000001]
  [SubscriptionInfoInternal: id=3 iccId=bbb simSlotIndex=1 portIndex=0 displayName=中国电信2 carrierName=中国电信 number=[****] numberFromIms=18900000002]
  [SubscriptionInfoInternal: id=1 iccId=ccc simSlotIndex=-1 portIndex=-1 displayName=历史电信 carrierName=中国电信 number=[****]]
`)
	p := parseDumpsysSubscriptionProfiles(raw)
	if len(p) != 2 {
		t.Fatalf("expected 2 active, got %d: %+v", len(p), p)
	}
	p = mergeSIMProfiles(p, nil)
	enrichActiveNumbersFromDumpsys(raw, p)
	if p[0].PhoneNumber != "13100000001" || p[1].PhoneNumber != "18900000002" {
		t.Fatalf("expected IMS numbers enriched: %+v", p)
	}
}

func TestReadRowsColorOSKeepsSubIDWhenSimIDMissing(t *testing.T) {
	exec := &fakeSIMExecutor{
		rows: map[string][]byte{
			"_id,address,body,date": []byte("Row: 0 _id=10, address=10086, body=hello, date=1700000000000\n"),
			"_id,sub_id":            []byte("Row: 0 _id=10, sub_id=3\n"),
		},
	}
	runner := contentProviderRunner{executor: exec, binary: "/system/bin/content", userID: 0}
	rows, err := runner.ReadRows(context.Background(), smsBatchProjection, "date>=?", []string{"1"})
	if err != nil {
		t.Fatalf("unexpected error: %v", err)
	}
	if len(rows) != 1 || rows[0]["sub_id"] != "3" {
		t.Fatalf("sub_id lost: %+v", rows)
	}
	if _, exists := rows[0]["sim_id"]; exists {
		t.Fatalf("sim_id should not exist on ColorOS: %+v", rows)
	}
	if strings.Contains(smsBaseProjectionStr(), "sim_id") {
		t.Fatal("base projection must not include sim_id")
	}
}

func smsBaseProjectionStr() string { return strings.Join(smsBaseProjection, ",") }

func TestSingleActiveSIMFallbackOnlyWhenOneCard(t *testing.T) {
	one := []simProfile{{SlotIndex: intPtrValue(0), SubscriptionID: intPtrValue(2), PhoneNumber: "13811112222", CarrierName: "移动"}}
	snap, ok := resolveSIMWithSingleActiveFallback(one, nil, nil, nil)
	if !ok || snap.PhoneNumber != "13811112222" || *snap.SlotIndex != 0 {
		t.Fatalf("single active SIM fallback failed: %+v", snap)
	}
	two := []simProfile{
		{SlotIndex: intPtrValue(0), SubscriptionID: intPtrValue(2)},
		{SlotIndex: intPtrValue(1), SubscriptionID: intPtrValue(3)},
	}
	if _, ok := resolveSIMWithSingleActiveFallback(two, nil, nil, nil); ok {
		t.Fatal("dual active SIM must NOT guess single fallback")
	}
}
