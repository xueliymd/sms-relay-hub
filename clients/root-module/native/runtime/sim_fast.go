package main

import (
	"context"
	"strconv"
	"strings"
)

// listSIMProfilesFast reads telephony/siminfo in ONE content process using only
// columns that exist across AOSP/MIUI/ColorOS SIM tables. Optional ROM columns
// (slot_index / subscription_id) are queried separately only if needed and never
// mixed into the base projection: MIUI returns "No result found." for the whole
// query when a single projected column is missing.
func (runner contentProviderRunner) listSIMProfilesFast(ctx context.Context) ([]simProfile, error) {
	columns := []string{"_id", "sim_id", "number", "carrier_name"}
	raw, err := runner.executor.Run(
		ctx,
		runner.binary,
		"query", "--uri", "content://telephony/siminfo", "--user", strconv.Itoa(runner.userID),
		"--projection", strings.Join(columns, ","),
	)
	if err != nil {
		return runner.listSIMProfilesFromProvider(ctx)
	}
	rows, err := parseContentRows(raw, columns)
	if err != nil {
		return runner.listSIMProfilesFromProvider(ctx)
	}
	profiles := make([]simProfile, 0, len(rows))
	for _, row := range rows {
		profile := simProfile{
			SubscriptionID: parseNonNegativeInt(strings.TrimSpace(row["_id"])),
			SIMID:          parseNonNegativeInt(strings.TrimSpace(row["sim_id"])),
		}
		if profile.SIMID != nil && *profile.SIMID <= 1 {
			slot := *profile.SIMID
			profile.SlotIndex = &slot
		}
		phone := strings.TrimSpace(row["number"])
		if phone != "" && !strings.EqualFold(phone, "null") {
			profile.PhoneNumber = phone
		}
		profile.CarrierName = strings.TrimSpace(row["carrier_name"])
		profiles = append(profiles, profile)
	}
	return profiles, nil
}
