package main

type simProfile struct {
	SlotIndex      *int
	SIMID          *int
	SubscriptionID *int
	PhoneNumber    string
	CarrierName    string
}

type simSnapshot struct {
	SlotIndex      *int
	SIMID          *int
	SubscriptionID *int
	PhoneNumber    string
	CarrierName    string
}

func chooseSIMSnapshot(profiles []simProfile, subscriptionID *int, simID *int, slotIndex *int) (simSnapshot, bool) {
	// 1. Explicit subscription id (sub_id column >= 0) is authoritative.
	if subscriptionID != nil {
		match := func(profile simProfile) bool {
			return profile.SubscriptionID != nil && *profile.SubscriptionID == *subscriptionID
		}
		if snapshot, ok := selectSIMMatches(profiles, match); ok {
			return snapshot, true
		}
	}
	if simID != nil {
		// MIUI stores subscription_id in sms.sim_id (e.g. 5/6) while siminfo.sim_id is 0/1.
		// Therefore match ACTIVE subscription IDs before physical slot indices, and only
		// consider active SIMs (profiles passed here contain ONLY current active SIMs).
		matchSub := func(profile simProfile) bool {
			return profile.SubscriptionID != nil && *profile.SubscriptionID == *simID
		}
		if snapshot, ok := selectSIMMatches(profiles, matchSub); ok {
			return snapshot, true
		}
		matchSimID := func(profile simProfile) bool {
			return profile.SIMID != nil && *profile.SIMID == *simID
		}
		if snapshot, ok := selectSIMMatches(profiles, matchSimID); ok {
			return snapshot, true
		}
		matchSlot := func(profile simProfile) bool {
			return profile.SlotIndex != nil && *profile.SlotIndex == *simID
		}
		if snapshot, ok := selectSIMMatches(profiles, matchSlot); ok {
			return snapshot, true
		}
	}
	if slotIndex != nil {
		match := func(profile simProfile) bool {
			return profile.SlotIndex != nil && *profile.SlotIndex == *slotIndex
		}
		if snapshot, ok := selectSIMMatches(profiles, match); ok {
			return snapshot, true
		}
	}
	return simSnapshot{}, false
}

func selectSIMMatches(profiles []simProfile, match func(simProfile) bool) (simSnapshot, bool) {
	var selected *simProfile
	phone := ""
	for index := range profiles {
		profile := profiles[index]
		if !match(profile) {
			continue
		}
		if profile.PhoneNumber != "" {
			if phone != "" && phone != profile.PhoneNumber {
				return simSnapshot{}, false
			}
			phone = profile.PhoneNumber
		}
		if selected == nil || (selected.PhoneNumber == "" && profile.PhoneNumber != "") {
			copy := profile
			selected = &copy
		}
	}
	if selected == nil {
		return simSnapshot{}, false
	}
	return simSnapshot{
		SlotIndex:      selected.SlotIndex,
		SIMID:          selected.SIMID,
		SubscriptionID: selected.SubscriptionID,
		PhoneNumber:    phone,
		CarrierName:    selected.CarrierName,
	}, true
}

// resolveSIMWithSingleActiveFallback resolves from hints first, and only when the device
// currently has EXACTLY ONE active SIM fills identity from that single active SIM. It never
// guesses across 2+ active SIMs.
func resolveSIMWithSingleActiveFallback(profiles []simProfile, subscriptionID *int, simID *int, slotIndex *int) (simSnapshot, bool) {
	if snapshot, ok := chooseSIMSnapshot(profiles, subscriptionID, simID, slotIndex); ok {
		return snapshot, true
	}
	var valid []simProfile
	for _, p := range profiles {
		if p.SlotIndex != nil && *p.SlotIndex >= 0 {
			valid = append(valid, p)
		}
	}
	if len(valid) == 1 {
		return selectSIMMatches(valid, func(simProfile) bool { return true })
	}
	return simSnapshot{}, false
}
