package io.smsrelay.collector

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PermissionQuickSpecTest {
    @Test
    fun `brand profile maps oneplus oppo xiaomi vivo huawei honor samsung dynamically`() {
        assertEquals(PermissionQuickSpec.BRAND_OPPO, PermissionQuickSpec.autostartBrandProfile("OnePlus", "OnePlus"))
        assertEquals(PermissionQuickSpec.BRAND_OPPO, PermissionQuickSpec.autostartBrandProfile("OPPO", "PJZ110"))
        assertEquals(PermissionQuickSpec.BRAND_OPPO, PermissionQuickSpec.autostartBrandProfile("realme", "RMX"))
        assertEquals(PermissionQuickSpec.BRAND_XIAOMI, PermissionQuickSpec.autostartBrandProfile("Xiaomi", "Redmi"))
        assertEquals(PermissionQuickSpec.BRAND_XIAOMI, PermissionQuickSpec.autostartBrandProfile("POCO", "POCO"))
        assertEquals(PermissionQuickSpec.BRAND_VIVO, PermissionQuickSpec.autostartBrandProfile("vivo", "iQOO"))
        assertEquals(PermissionQuickSpec.BRAND_HUAWEI, PermissionQuickSpec.autostartBrandProfile("HUAWEI", "HUAWEI"))
        assertEquals(PermissionQuickSpec.BRAND_HONOR, PermissionQuickSpec.autostartBrandProfile("HONOR", "HONOR"))
        assertEquals(PermissionQuickSpec.BRAND_SAMSUNG, PermissionQuickSpec.autostartBrandProfile("samsung", "SM-S928B"))
        assertEquals(PermissionQuickSpec.BRAND_GENERIC, PermissionQuickSpec.autostartBrandProfile("Google", "Pixel 9"))
        assertEquals(PermissionQuickSpec.BRAND_GENERIC, PermissionQuickSpec.autostartBrandProfile(null, null))
    }

    @Test
    fun `autostart candidates and guide texts exist for oem brands`() {
        for (profile in listOf(
            PermissionQuickSpec.BRAND_XIAOMI,
            PermissionQuickSpec.BRAND_OPPO,
            PermissionQuickSpec.BRAND_VIVO,
            PermissionQuickSpec.BRAND_HUAWEI,
        )) {
            assertTrue(PermissionQuickSpec.autostartCandidates(profile).isNotEmpty(), profile)
            assertTrue(PermissionQuickSpec.autostartGuideText(profile).contains("去开启"), profile)
        }
        assertTrue(PermissionQuickSpec.autostartCandidates(PermissionQuickSpec.BRAND_GENERIC).isEmpty())
        assertTrue(PermissionQuickSpec.autostartGuideText(PermissionQuickSpec.BRAND_GENERIC).isNotBlank())
    }

    @Test
    fun `checklist summary separates core missing from optional enhancements`() {
        val allOk = listOf(
            PermissionQuickSpec.ChecklistEntry(PermissionQuickSpec.PERM_SMS, "短信", true, "已开启"),
            PermissionQuickSpec.ChecklistEntry(PermissionQuickSpec.PERM_OVERLAY, "悬浮窗", false, "未允许", optional = true),
        )
        assertTrue(PermissionQuickSpec.checklistSummary(allOk).contains("核心权限已就绪"))

        val coreMissing = listOf(
            PermissionQuickSpec.ChecklistEntry(PermissionQuickSpec.PERM_SMS, "短信权限", false, "未开启"),
        )
        assertTrue(PermissionQuickSpec.checklistSummary(coreMissing).contains("待开启（1 项）：短信权限"))

        val ready = listOf(
            PermissionQuickSpec.ChecklistEntry(PermissionQuickSpec.PERM_SMS, "短信权限", true, "已开启"),
        )
        assertTrue(PermissionQuickSpec.checklistSummary(ready).contains("均已就绪"))
    }

    @Test
    fun `runtime batches keep phone group together and never straddle groups`() {
        val batches = PermissionQuickSpec.buildFullRuntimeBatches(35)
        val phoneBatch = batches.first { "android.permission.READ_PHONE_STATE" in it }
        assertTrue("android.permission.ANSWER_PHONE_CALLS" in phoneBatch)
        assertTrue("android.permission.READ_CALL_LOG" in phoneBatch)
        assertTrue("android.permission.READ_PHONE_NUMBERS" in phoneBatch)
        assertTrue("android.permission.POST_NOTIFICATIONS" !in phoneBatch)
        assertEquals(1, batches.count { "android.permission.ANSWER_PHONE_CALLS" in it })

        val flat = batches.flatten()
        assertEquals(flat.size, flat.toSet().size, "no permission should appear in two batches")
        assertTrue("android.permission.RECEIVE_SMS" in flat)
        assertTrue("android.permission.RECORD_AUDIO" in flat)

        val sdk32 = PermissionQuickSpec.buildFullRuntimeBatches(32)
        assertTrue(sdk32.flatten().none { it == "android.permission.POST_NOTIFICATIONS" })
        assertTrue(sdk32.flatten().contains("android.permission.READ_EXTERNAL_STORAGE"))
    }

    @Test
    fun `voice batches cover answer call and microphone`() {
        val voice = PermissionQuickSpec.buildVoicePermissionBatches(34).flatten()
        assertTrue("android.permission.ANSWER_PHONE_CALLS" in voice)
        assertTrue("android.permission.RECORD_AUDIO" in voice)
        assertTrue("android.permission.READ_MEDIA_AUDIO" in voice)
        assertEquals(false, PermissionQuickSpec.shouldPromptBatch(voice) { true })
        assertEquals(true, PermissionQuickSpec.shouldPromptBatch(voice) { it != "android.permission.RECORD_AUDIO" })
    }
}
