package main

import (
	"context"
	"fmt"
	"regexp"
	"strconv"
	"strings"
	"time"
)

type batchFieldRunner interface {
	ReadRows(ctx context.Context, projection []string, where string, args []string) ([]map[string]string, error)
}

var (
	smsBatchProjection = []string{
		"_id", "address", "body", "date", "sub_id", "subscription_id", "sim_id",
	}
	smsBaseProjection      = []string{"_id", "address", "body", "date"}
	contentColumnNameRegex = regexp.MustCompile(`^[A-Za-z_][A-Za-z0-9_]*$`)
	contentRowHeaderRegex  = regexp.MustCompile(`(?m)^Row: [0-9]+ `)
)

func (runner contentProviderRunner) ReadRows(
	ctx context.Context,
	projection []string,
	where string,
	args []string,
) ([]map[string]string, error) {
	rows, err := runner.queryRows(ctx, projection, where, args)
	if err == nil || !projectionHasSIMOptionalColumns(projection) {
		return rows, err
	}
	// Never drop sub_id just because sim_id is missing (ColorOS), nor drop sim_id just because
	// subscription_id/slot_index is missing (MIUI). Try small candidate projections until one
	// succeeds on this ROM's sms table.
	candidates := [][]string{
		smsBaseProjection, // merged with per-column lookups below when multi-column fallback runs
	}
	_ = candidates
	baseRows, baseErr := runner.queryRows(ctx, smsBaseProjection, where, args)
	if baseErr != nil {
		return nil, err
	}
	// Query sub_id and sim_id separately so a missing column never drops the other one.
	// Reuse the base rows map and merge by _id; stop early once rows are non-empty and
	// every fetched optional column query failed only if we have nothing more to try.
	baseByID := make(map[string]map[string]string, len(baseRows))
	for _, row := range baseRows {
		baseByID[row["_id"]] = row
	}
	for _, col := range []string{"sub_id", "sim_id"} {
		if !containsColumn(projection, col) {
			continue
		}
		extraRows, extraErr := runner.queryRows(ctx, []string{"_id", col}, where, args)
		if extraErr != nil {
			continue
		}
		for _, extra := range extraRows {
			if target, exists := baseByID[extra["_id"]]; exists {
				target[col] = extra[col]
			}
		}
	}
	// Check whether any rows matched baseRows count; if queryRows for extras returned fewer rows
	// (shouldn't happen with same where), it is still safe since we only attach matching _id keys.
	return baseRows, nil
}

func containsColumn(projection []string, want string) bool {
	for _, c := range projection {
		if c == want {
			return true
		}
	}
	return false
}

func (runner contentProviderRunner) queryRows(
	ctx context.Context,
	projection []string,
	where string,
	selectionArgs []string,
) ([]map[string]string, error) {
	if len(projection) == 0 {
		return nil, fmt.Errorf("empty projection")
	}
	for _, column := range projection {
		if !contentColumnNameRegex.MatchString(column) {
			return nil, fmt.Errorf("invalid projection column")
		}
	}
	expandedWhere, err := expandContentWhere(where, selectionArgs)
	if err != nil {
		return nil, err
	}
	commandArgs := []string{
		"query", "--uri", "content://sms/inbox", "--user", strconv.Itoa(runner.userID),
		"--projection", strings.Join(projection, ","),
	}
	if expandedWhere != "" {
		commandArgs = append(commandArgs, "--where", expandedWhere)
	}
	raw, err := runner.executor.Run(ctx, runner.binary, commandArgs...)
	if err != nil {
		return nil, err
	}
	return parseContentRows(raw, projection)
}

func projectionHasSIMOptionalColumns(projection []string) bool {
	for _, column := range projection {
		switch column {
		case "slot_index", "sub_id", "subscription_id", "sim_id":
			return true
		}
	}
	return false
}

func expandContentWhere(where string, args []string) (string, error) {
	if where == "" {
		if len(args) != 0 {
			return "", fmt.Errorf("selection args without where")
		}
		return "", nil
	}
	var builder strings.Builder
	builder.Grow(len(where) + len(args)*8)
	inQuote := false
	argIndex := 0
	for index := 0; index < len(where); index++ {
		current := where[index]
		if current == '\'' {
			builder.WriteByte(current)
			if inQuote && index+1 < len(where) && where[index+1] == '\'' {
				builder.WriteByte('\'')
				index++
				continue
			}
			inQuote = !inQuote
			continue
		}
		if current == '?' && !inQuote {
			if argIndex >= len(args) {
				return "", fmt.Errorf("too few selection args")
			}
			builder.WriteString(contentSelectionLiteral(args[argIndex]))
			argIndex++
			continue
		}
		builder.WriteByte(current)
	}
	if inQuote || argIndex != len(args) {
		return "", fmt.Errorf("selection args do not match where placeholders")
	}
	return builder.String(), nil
}

func contentSelectionLiteral(value string) string {
	if _, err := strconv.ParseInt(value, 10, 64); err == nil {
		return value
	}
	return "'" + strings.ReplaceAll(value, "'", "''") + "'"
}

func parseContentRows(raw []byte, projection []string) ([]map[string]string, error) {
	if len(projection) == 0 {
		return nil, fmt.Errorf("empty projection")
	}
	seenColumns := make(map[string]bool, len(projection))
	for _, column := range projection {
		if !contentColumnNameRegex.MatchString(column) || seenColumns[column] {
			return nil, fmt.Errorf("invalid projection")
		}
		seenColumns[column] = true
	}
	trimmed := strings.TrimSpace(string(raw))
	if trimmed == "" || trimmed == "No result found." {
		return []map[string]string{}, nil
	}

	text := stripOneLineEnding(string(raw))
	headers := contentRowHeaderRegex.FindAllStringIndex(text, -1)
	if len(headers) == 0 || headers[0][0] != 0 {
		return nil, fmt.Errorf("unexpected content rows output")
	}
	rows := make([]map[string]string, 0, len(headers))
	for index, header := range headers {
		expectedPrefix := "Row: " + strconv.Itoa(index) + " "
		if text[header[0]:header[1]] != expectedPrefix {
			return nil, fmt.Errorf("non-sequential content row header")
		}
		end := len(text)
		if index+1 < len(headers) {
			end = headers[index+1][0]
		}
		record := stripOneLineEnding(text[header[1]:end])
		row, err := parseContentRecord(record, projection)
		if err != nil {
			return nil, err
		}
		rows = append(rows, row)
	}
	return rows, nil
}

func stripOneLineEnding(value string) string {
	if strings.HasSuffix(value, "\r\n") {
		return value[:len(value)-2]
	}
	if strings.HasSuffix(value, "\n") {
		return value[:len(value)-1]
	}
	return value
}

func parseContentRecord(record string, projection []string) (map[string]string, error) {
	lastColumn := projection[len(projection)-1]
	if isStrictContentIntColumn(lastColumn) && strings.HasSuffix(record, ")") {
		record = record[:len(record)-1]
	}
	prefix := projection[0] + "="
	if !strings.HasPrefix(record, prefix) {
		return nil, fmt.Errorf("unexpected first content column")
	}

	solutions := make([]map[string]string, 0, 1)
	budget := 4096
	overflow := false
	current := make(map[string]string, len(projection))
	current[projection[0]] = ""

	var visit func(columnIndex, valueStart int)
	visit = func(columnIndex, valueStart int) {
		if budget <= 0 {
			overflow = true
			return
		}
		if len(solutions) > 1 || overflow {
			return
		}
		budget--
		column := projection[columnIndex]
		if columnIndex == len(projection)-1 {
			value := record[valueStart:]
			if !validContentColumnValue(column, value) {
				return
			}
			row := make(map[string]string, len(projection))
			for key, existing := range current {
				row[key] = existing
			}
			row[column] = value
			solutions = append(solutions, row)
			return
		}

		marker := ", " + projection[columnIndex+1] + "="
		searchFrom := valueStart
		candidates := 0
		for {
			relative := strings.Index(record[searchFrom:], marker)
			if relative < 0 {
				break
			}
			boundary := searchFrom + relative
			searchFrom = boundary + len(marker)
			candidates++
			if candidates > 64 {
				overflow = true
				return
			}
			value := record[valueStart:boundary]
			if !validContentColumnValue(column, value) {
				continue
			}
			current[column] = value
			visit(columnIndex+1, searchFrom)
			if len(solutions) > 1 || overflow {
				return
			}
		}
	}
	visit(0, len(prefix))
	if overflow || len(solutions) != 1 {
		return nil, fmt.Errorf("ambiguous or invalid content row")
	}
	return solutions[0], nil
}

func isStrictContentIntColumn(column string) bool {
	return column == "_id" || column == "date"
}

func validContentColumnValue(column, value string) bool {
	switch column {
	case "_id", "date":
		parsed, err := strconv.ParseInt(value, 10, 64)
		return err == nil && parsed >= 0
	case "slot_index", "sub_id", "subscription_id", "sim_id":
		if value == "" || value == "null" {
			return true
		}
		_, err := strconv.ParseInt(value, 10, 64)
		return err == nil
	default:
		return true
	}
}

type eventWithID struct {
	id    int64
	event smsEvent
	when  int64
}

func (reader *providerReader) readScanEvents(
	ctx context.Context,
	ids []int64,
	cursor providerCursor,
	watermarkOK bool,
) ([]eventWithID, error) {
	if events, ok := reader.readBatchScanEvents(ctx, ids, cursor, watermarkOK); ok {
		return events, nil
	}
	events := make([]eventWithID, 0, len(ids))
	for _, id := range ids {
		event, err := reader.readEvent(ctx, id)
		if err != nil {
			return nil, err
		}
		when, err := time.Parse(time.RFC3339Nano, event.ReceivedAt)
		if err != nil {
			return nil, err
		}
		events = append(events, eventWithID{id: id, event: event, when: when.UnixMilli()})
	}
	return events, nil
}

func (reader *providerReader) readBatchScanEvents(
	ctx context.Context,
	ids []int64,
	cursor providerCursor,
	watermarkOK bool,
) ([]eventWithID, bool) {
	if len(ids) == 0 {
		return []eventWithID{}, true
	}
	var batch batchFieldRunner
	if reader.fields != nil {
		batch, _ = reader.fields.(batchFieldRunner)
	}
	if batch == nil && reader.runner != nil {
		batch, _ = reader.runner.(batchFieldRunner)
	}
	if batch == nil {
		return nil, false
	}

	var where string
	var args []string
	if watermarkOK {
		where = "(date>? OR (date=? AND _id>?))"
		args = []string{
			strconv.FormatInt(cursor.ReceivedAtMillis, 10),
			strconv.FormatInt(cursor.ReceivedAtMillis, 10),
			strconv.FormatInt(cursor.RowID, 10),
		}
	} else {
		where = "date>=?"
		args = []string{strconv.FormatInt(cursor.ReceivedAtMillis, 10)}
	}

	rows, err := batch.ReadRows(ctx, append([]string(nil), smsBatchProjection...), where, args)
	if err != nil || len(rows) != len(ids) {
		return nil, false
	}

	wanted := make(map[int64]bool, len(ids))
	for _, id := range ids {
		if wanted[id] {
			return nil, false
		}
		wanted[id] = true
	}
	seen := make(map[int64]bool, len(ids))
	events := make([]eventWithID, 0, len(rows))
	for _, row := range rows {
		rowIDText, hasID := row["_id"]
		if !hasID {
			return nil, false
		}
		rowID, err := strconv.ParseInt(rowIDText, 10, 64)
		if err != nil || !wanted[rowID] || seen[rowID] {
			return nil, false
		}
		sender, hasSender := row["address"]
		body, hasBody := row["body"]
		dateText, hasDate := row["date"]
		if !hasSender || !hasBody || !hasDate {
			return nil, false
		}
		dateMillis, err := strconv.ParseInt(dateText, 10, 64)
		if err != nil || dateMillis < 0 {
			return nil, false
		}
		seen[rowID] = true
		event := reader.buildEvent(ctx, rowID, sender, body, dateMillis, func(field string) (string, bool) {
			value, ok := row[field]
			return value, ok
		})
		events = append(events, eventWithID{id: rowID, event: event, when: dateMillis})
	}
	if len(seen) != len(ids) {
		return nil, false
	}
	return events, true
}
