package main

import (
	"context"
	"errors"
	"net"
	"net/http"
	"os"
	"path/filepath"
	"reflect"
	"runtime"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"
)

type scriptedCommandResult struct {
	raw []byte
	err error
}

type scriptedCommandExecutor struct {
	results []scriptedCommandResult
	calls   [][]string
}

func (executor *scriptedCommandExecutor) Run(_ context.Context, name string, args ...string) ([]byte, error) {
	call := append([]string{name}, args...)
	executor.calls = append(executor.calls, call)
	if len(executor.results) == 0 {
		return nil, errors.New("unexpected command call")
	}
	next := executor.results[0]
	executor.results = executor.results[1:]
	return next.raw, next.err
}

func TestParseContentRowsPreservesBodyDelimitersAndLineEndings(t *testing.T) {
	projection := []string{"_id", "address", "body", "date", "sub_id"}
	raw := []byte("Row: 0 _id=10, address=10690, body=验证码=482731, date=999, sub_id=8, 第一行\r\n第二行, key=x, date=1786863717139, sub_id=5\n" +
		"Row: 1 _id=11, address=10086, body=含)括号与, 分隔符, date=1786863717200, sub_id=null\n")
	rows, err := parseContentRows(raw, projection)
	if err != nil {
		t.Fatal(err)
	}
	if len(rows) != 2 {
		t.Fatalf("rows=%d", len(rows))
	}
	wantBody := "验证码=482731, date=999, sub_id=8, 第一行\r\n第二行, key=x"
	if rows[0]["body"] != wantBody || rows[0]["date"] != "1786863717139" || rows[0]["sub_id"] != "5" {
		t.Fatalf("row0=%q", rows[0])
	}
	if rows[1]["body"] != "含)括号与, 分隔符" || rows[1]["date"] != "1786863717200" || rows[1]["sub_id"] != "null" {
		t.Fatalf("row1=%q", rows[1])
	}

	if rows, err := parseContentRows([]byte("No result found.\n"), projection); err != nil || len(rows) != 0 {
		t.Fatalf("empty rows=%v err=%v", rows, err)
	}
	if _, err := parseContentRows([]byte("Exception: Invalid column\n"), projection); err == nil {
		t.Fatal("exception output was accepted")
	}
	if _, err := parseContentRecord("_id=1, body=a, tag=b, tag=c", []string{"_id", "body", "tag"}); err == nil {
		t.Fatal("ambiguous final string column was accepted")
	}
	ambiguous := "_id=10, address=106, body=a, date=999, sub_id=8, body=x, date=178, sub_id=5"
	if _, err := parseContentRecord(ambiguous, []string{"_id", "address", "body", "date", "sub_id"}); err == nil {
		t.Fatal("ambiguous address/body boundary was accepted")
	}
}

func TestContentProviderReadRowsFallsBackProjectionAndExpandsWhere(t *testing.T) {
	where := "_id IN (?, ?) AND address<>?"
	args := []string{"10", "20", "O'Reilly"}
	wantWhere := "_id IN (10, 20) AND address<>'O''Reilly'"
	wantBaseRaw := []byte("Row: 0 _id=10, address=106, body=hi=1, x, date=1786863717139\n")

	for _, firstFailure := range []scriptedCommandResult{
		{err: errors.New("unknown column slot_index")},
		{raw: []byte("java.lang.IllegalArgumentException: Invalid column slot_index\n")},
	} {
		executor := &scriptedCommandExecutor{results: []scriptedCommandResult{
			firstFailure,
			{raw: wantBaseRaw},
		}}
		runner := contentProviderRunner{executor: executor, binary: "/system/bin/content", userID: 10}
		rows, err := runner.ReadRows(context.Background(), smsBatchProjection, where, args)
		if err != nil {
			t.Fatal(err)
		}
		if len(rows) != 1 || rows[0]["body"] != "hi=1, x" || rows[0]["date"] != "1786863717139" {
			t.Fatalf("rows=%v", rows)
		}
		// First call tries full projection, second fetches base rows; remaining calls try
		// individual optional columns (sub_id, sim_id) independently without dropping base data.
		if len(executor.calls) < 2 || len(executor.calls) > 4 {
			t.Fatalf("calls=%d want 2..4", len(executor.calls))
		}
		fullCall := executor.calls[0]
		baseCall := executor.calls[1]
		wantFull := []string{
			"/system/bin/content", "query", "--uri", "content://sms/inbox", "--user", "10",
			"--projection", "_id,address,body,date,sub_id,subscription_id,sim_id",
			"--where", wantWhere,
		}
		wantBase := append([]string(nil), wantFull...)
		wantBase[7] = "_id,address,body,date"
		if !reflect.DeepEqual(fullCall, wantFull) || !reflect.DeepEqual(baseCall, wantBase) {
			t.Fatalf("calls=%v\nwantFull=%v\nwantBase=%v", executor.calls, wantFull, wantBase)
		}
	}

	executor := &scriptedCommandExecutor{results: []scriptedCommandResult{{err: errors.New("base failed")}}}
	runner := contentProviderRunner{executor: executor, binary: "/system/bin/content", userID: 0}
	if _, err := runner.ReadRows(context.Background(), smsBaseProjection, "_id=?", []string{"1"}); err == nil || len(executor.calls) != 1 {
		t.Fatalf("base failure should not loop: err=%v calls=%d", err, len(executor.calls))
	}
}

type batchScanTestRunner struct {
	ids            []int64
	rows           []map[string]string
	batchErr       error
	fields         map[int64]map[string][]byte
	batchCalls     int
	readFieldCalls int
	gotProjection  []string
}

func (runner *batchScanTestRunner) ListIDs(context.Context, int64, bool) ([]int64, error) {
	return append([]int64(nil), runner.ids...), nil
}

func (runner *batchScanTestRunner) ListIDsSince(context.Context, int64) ([]int64, error) {
	return append([]int64(nil), runner.ids...), nil
}

func (runner *batchScanTestRunner) ReadRows(
	_ context.Context,
	projection []string,
	_ string,
	_ []string,
) ([]map[string]string, error) {
	runner.batchCalls++
	runner.gotProjection = append([]string(nil), projection...)
	return runner.rows, runner.batchErr
}

func (runner *batchScanTestRunner) ReadField(_ context.Context, id int64, field string) ([]byte, error) {
	runner.readFieldCalls++
	values, ok := runner.fields[id]
	if !ok {
		return nil, os.ErrNotExist
	}
	value, ok := values[field]
	if !ok {
		return nil, os.ErrNotExist
	}
	return []byte("Row: 0 " + field + "=" + string(value) + "\n"), nil
}

func TestProviderScanUsesBatchAndFallsBackWithoutPartialSpool(t *testing.T) {
	fullRows := []map[string]string{
		{"_id": "102", "address": "106", "body": "second, body=x", "date": "1786863717200", "sub_id": "5"},
		{"_id": "101", "address": "10086", "body": "first=1, date=2", "date": "1786863717100", "sub_id": "5"},
	}
	fieldRows := map[int64]map[string][]byte{}
	for _, row := range fullRows {
		id, _ := strconv.ParseInt(row["_id"], 10, 64)
		fieldRows[id] = map[string][]byte{
			"_id": []byte(row["_id"]), "address": []byte(row["address"]),
			"body": []byte(row["body"]), "date": []byte(row["date"]), "sub_id": []byte(row["sub_id"]),
		}
	}

	t.Run("batch-success", func(t *testing.T) {
		dir := t.TempDir()
		cursorPath := filepath.Join(dir, "provider.cursor")
		if err := writeProviderCursor(cursorPath, providerCursor{ReceivedAtMillis: 1786863717000, RowID: 100}); err != nil {
			t.Fatal(err)
		}
		runner := &batchScanTestRunner{ids: []int64{102, 101}, rows: fullRows, fields: fieldRows}
		reader := providerReader{runner: runner, fields: runner, cursorPath: cursorPath}
		spool := filepath.Join(dir, "spool")
		if err := reader.scan(context.Background(), spool, "new_only"); err != nil {
			t.Fatal(err)
		}
		if runner.batchCalls != 1 || runner.readFieldCalls != 0 {
			t.Fatalf("batch=%d field=%d", runner.batchCalls, runner.readFieldCalls)
		}
		if !reflect.DeepEqual(runner.gotProjection, smsBatchProjection) {
			t.Fatalf("projection=%v", runner.gotProjection)
		}
		entries, err := os.ReadDir(spool)
		if err != nil || len(entries) != 2 {
			t.Fatalf("entries=%d err=%v", len(entries), err)
		}
		cursor, err := readProviderCursor(cursorPath)
		if err != nil || cursor.RowID != 102 || cursor.ReceivedAtMillis != 1786863717200 {
			t.Fatalf("cursor=%+v err=%v", cursor, err)
		}
	})

	fallbackCases := []struct {
		name string
		rows []map[string]string
		err  error
	}{
		{name: "batch-error", err: errors.New("batch failed")},
		{name: "row-count-mismatch", rows: fullRows[:1]},
		{name: "malformed-date", rows: []map[string]string{
			{"_id": "101", "address": "10086", "body": "first", "date": "bad"},
			{"_id": "102", "address": "106", "body": "second", "date": "1786863717200"},
		}},
	}
	for _, testCase := range fallbackCases {
		t.Run(testCase.name, func(t *testing.T) {
			dir := t.TempDir()
			cursorPath := filepath.Join(dir, "provider.cursor")
			if err := writeProviderCursor(cursorPath, providerCursor{ReceivedAtMillis: 1786863717000, RowID: 100}); err != nil {
				t.Fatal(err)
			}
			runner := &batchScanTestRunner{
				ids: []int64{102, 101}, rows: testCase.rows, batchErr: testCase.err, fields: fieldRows,
			}
			reader := providerReader{runner: runner, fields: runner, cursorPath: cursorPath}
			spool := filepath.Join(dir, "spool")
			if err := reader.scan(context.Background(), spool, "new_only"); err != nil {
				t.Fatal(err)
			}
			if runner.batchCalls != 1 || runner.readFieldCalls == 0 {
				t.Fatalf("batch=%d field=%d", runner.batchCalls, runner.readFieldCalls)
			}
			entries, err := os.ReadDir(spool)
			if err != nil || len(entries) != 2 {
				t.Fatalf("fallback entries=%d err=%v", len(entries), err)
			}
		})
	}
}

func TestSIMProfilesDiskCacheTTLPermissionsAndCorruptionRecovery(t *testing.T) {
	dir := t.TempDir()
	clock := time.UnixMilli(1700000000000)
	simRunner := &fakeSIMProfileRunner{profiles: []simProfile{{
		SlotIndex: intPtrForTest(0), SubscriptionID: intPtrForTest(5), CarrierName: "carrier",
	}}}
	newReader := func() providerReader {
		return providerReader{
			stateDir: dir, cursorPath: filepath.Join(dir, "provider.cursor"),
			simProfiles: simRunner, now: func() time.Time { return clock },
		}
	}
	first := newReader()
	profiles, err := first.loadSIMProfiles(context.Background())
	if err != nil || len(profiles) != 1 || simRunner.calls != 1 {
		t.Fatalf("first load profiles=%v calls=%d err=%v", profiles, simRunner.calls, err)
	}
	cachePath := filepath.Join(dir, simProfilesCacheFileName)
	info, err := os.Stat(cachePath)
	if err != nil {
		t.Fatal(err)
	}
	if runtime.GOOS != "windows" && info.Mode().Perm() != 0o600 {
		t.Fatalf("cache mode=%o", info.Mode().Perm())
	}

	second := newReader()
	if _, err := second.loadSIMProfiles(context.Background()); err != nil || simRunner.calls != 1 {
		t.Fatalf("disk cache miss calls=%d err=%v", simRunner.calls, err)
	}
	clock = clock.Add(61 * time.Second)
	if _, err := second.loadSIMProfiles(context.Background()); err != nil || simRunner.calls != 2 {
		t.Fatalf("expired cache calls=%d err=%v", simRunner.calls, err)
	}

	clock = clock.Add(61 * time.Second)
	if err := os.WriteFile(cachePath, []byte("{broken"), 0o600); err != nil {
		t.Fatal(err)
	}
	third := newReader()
	if _, err := third.loadSIMProfiles(context.Background()); err != nil || simRunner.calls != 3 {
		t.Fatalf("corrupt cache recovery calls=%d err=%v", simRunner.calls, err)
	}
	entries, err := os.ReadDir(dir)
	if err != nil {
		t.Fatal(err)
	}
	for _, entry := range entries {
		if strings.HasPrefix(entry.Name(), ".sim-cache-") {
			t.Fatalf("temporary cache file leaked: %s", entry.Name())
		}
	}
}

func intPtrForTest(value int) *int { return &value }

func TestSharedAndroidHTTPTransportAndTLSConfig(t *testing.T) {
	first := newAndroidHTTPClient(time.Second)
	second := newAndroidHTTPClient(2 * time.Second)
	if first.Transport != second.Transport || first.Timeout != time.Second || second.Timeout != 2*time.Second {
		t.Fatal("HTTP clients do not share transport or lost per-client timeout")
	}
	transport, ok := first.Transport.(*http.Transport)
	if !ok {
		t.Fatalf("transport type=%T", first.Transport)
	}
	if transport.MaxIdleConns != 32 || transport.MaxIdleConnsPerHost != 16 ||
		transport.IdleConnTimeout != 10*time.Minute || !transport.ForceAttemptHTTP2 {
		t.Fatalf("transport pool config=%+v", transport)
	}
	if transport.TLSClientConfig == nil || transport.TLSClientConfig.ClientSessionCache == nil ||
		transport.TLSClientConfig.RootCAs == nil {
		t.Fatal("TLS session cache or root CAs missing")
	}
}

func TestDNSIPCacheAndDialCaching(t *testing.T) {
	var lookupCalls atomic.Int32
	cache := newDNSIPCache(time.Minute, func(_ context.Context, host string) ([]string, error) {
		lookupCalls.Add(1)
		if host == "fail.test" {
			return nil, errors.New("dns failed")
		}
		return []string{"127.0.0.1", "127.0.0.1"}, nil
	})
	ctx := context.Background()
	if _, err := cache.resolve(ctx, "ok.test"); err != nil {
		t.Fatal(err)
	}
	got, ok := cache.cached("ok.test", time.Now())
	if !ok || len(got) != 2 {
		t.Fatalf("cached=%v ok=%v", got, ok)
	}
	got[0] = "192.0.2.1"
	again, _ := cache.cached("ok.test", time.Now())
	if again[0] != "127.0.0.1" {
		t.Fatal("cached slice was aliased")
	}
	for attempt := 0; attempt < 2; attempt++ {
		if _, err := cache.resolve(ctx, "fail.test"); err == nil {
			t.Fatal("DNS failure unexpectedly succeeded")
		}
	}
	if lookupCalls.Load() != 3 {
		t.Fatalf("lookup calls=%d want=3 (1 positive + 2 uncached failures)", lookupCalls.Load())
	}

	listener, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer listener.Close()
	var acceptWG sync.WaitGroup
	acceptWG.Add(1)
	go func() {
		defer acceptWG.Done()
		for index := 0; index < 2; index++ {
			conn, acceptErr := listener.Accept()
			if acceptErr != nil {
				return
			}
			_ = conn.Close()
		}
	}()

	previousCache := androidDialIPCache
	var dialLookups atomic.Int32
	androidDialIPCache = newDNSIPCache(time.Minute, func(_ context.Context, _ string) ([]string, error) {
		dialLookups.Add(1)
		return []string{"127.0.0.1"}, nil
	})
	t.Cleanup(func() { androidDialIPCache = previousCache })

	_, port, err := net.SplitHostPort(listener.Addr().String())
	if err != nil {
		t.Fatal(err)
	}
	for index := 0; index < 2; index++ {
		conn, err := dialAndroidNetwork(ctx, "tcp", net.JoinHostPort("cache-dial.test", port))
		if err != nil {
			t.Fatal(err)
		}
		_ = conn.Close()
	}
	acceptWG.Wait()
	if dialLookups.Load() != 1 {
		t.Fatalf("dial DNS lookups=%d want=1", dialLookups.Load())
	}
}

func TestParseAndroidDNSProperties(t *testing.T) {
	raw := []byte("[net.dns2]: [119.29.29.29]\r\n[net.dns1]: [223.5.5.5]\n[net.dns3]: [223.5.5.5]\n" +
		"[net.dns4]: [127.0.0.1]\n[net.dns5]: [8.8.8.8]\nwifi.dns1: [1.1.1.1]\n")
	got := parseAndroidDNSProperties(raw)
	want := []string{"223.5.5.5:53", "119.29.29.29:53"}
	if !reflect.DeepEqual(got, want) {
		t.Fatalf("dns=%v want=%v", got, want)
	}
	if len(parseAndroidDNSProperties([]byte("[net.dns1]: [127.0.0.1]\n"))) != 0 {
		t.Fatal("loopback-only DNS should trigger default fallback")
	}
}
