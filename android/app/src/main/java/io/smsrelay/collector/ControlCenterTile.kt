package io.smsrelay.collector

import android.app.Activity
import android.app.StatusBarManager
import android.content.ComponentName
import android.content.Context
import android.content.SharedPreferences
import android.graphics.drawable.Icon
import android.os.Build
import android.view.View
import android.widget.TextView
import android.widget.Toast

internal object ControlCenterTile {
    private const val PREFS = "relay_qs_tile_prefs"
    private const val ADDED = "qs_tile_added"

    fun recordPlacement(context: Context, added: Boolean) {
        val settings = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (settings.contains(ADDED) && settings.getBoolean(ADDED, false) == added) return
        settings.edit().putBoolean(ADDED, added).apply()
    }

    fun placementLabel(added: Boolean?): String = when (added) {
        null -> "尚未收到系统的磁贴添加确认"
        true -> "上次系统确认：磁贴已添加"
        false -> "上次系统确认：磁贴已移除"
    }

    // The editor can finish after the activity has already regained focus. Listen only
    // while this view is attached; neither a preview nor closing the guide is confirmation.
    fun bindPlacement(view: TextView) {
        val prefs = view.context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val observer = object : View.OnAttachStateChangeListener, SharedPreferences.OnSharedPreferenceChangeListener {
            private fun render() {
                val added = if (prefs.contains(ADDED)) prefs.getBoolean(ADDED, false) else null
                view.text = placementLabel(added)
            }

            override fun onSharedPreferenceChanged(sharedPreferences: SharedPreferences, key: String?) {
                if (key == ADDED || key == null) render()
            }

            override fun onViewAttachedToWindow(v: View) {
                prefs.registerOnSharedPreferenceChangeListener(this)
                render()
            }

            override fun onViewDetachedFromWindow(v: View) {
                prefs.unregisterOnSharedPreferenceChangeListener(this)
            }
        }
        view.addOnAttachStateChangeListener(observer)
        if (view.isAttachedToWindow) observer.onViewAttachedToWindow(view)
    }

    fun subtitle(sdk: Int, release: String): String =
        if (sdk >= Build.VERSION_CODES.TIRAMISU) "Android $release · 由系统确认添加"
        else "Android $release · 需要在控制中心手动添加"

    fun buttonLabel(sdk: Int): String =
        if (sdk >= Build.VERSION_CODES.TIRAMISU) "添加到控制中心" else "查看手动添加步骤"

    fun requestAdd(activity: Activity, showGuide: (ModernDialog) -> Unit) {
        if (activity.isFinishing || activity.isDestroyed) return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            showGuide(guide(activity, "Android ${Build.VERSION.RELEASE} 不支持应用弹出添加框。关闭说明不会添加磁贴。"))
            return
        }

        try {
            val manager = activity.getSystemService(StatusBarManager::class.java)
            if (manager == null) {
                showGuide(guide(activity, "系统状态栏服务暂不可用。"))
                return
            }
            manager.requestAddTileService(
                ComponentName(activity, RelayTileService::class.java),
                "Relay短信转发",
                Icon.createWithResource(activity, R.drawable.ic_relay_tile),
                activity.mainExecutor,
            ) { result ->
                val added = result == StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED ||
                    result == StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED
                if (added) recordPlacement(activity, true)
                if (activity.isFinishing || activity.isDestroyed) return@requestAddTileService
                when (result) {
                    StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED,
                    StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED -> {
                        val text = if (result == StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED) {
                            "磁贴已添加到控制中心"
                        } else {
                            "控制中心已有此磁贴"
                        }
                        Toast.makeText(activity, text, Toast.LENGTH_SHORT).show()
                    }
                    StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_NOT_ADDED ->
                        Toast.makeText(activity, "本次未添加磁贴", Toast.LENGTH_SHORT).show()
                    StatusBarManager.TILE_ADD_REQUEST_ERROR_REQUEST_IN_PROGRESS -> Unit
                    StatusBarManager.TILE_ADD_REQUEST_ERROR_APP_NOT_IN_FOREGROUND ->
                        Toast.makeText(activity, "请回到应用后再试", Toast.LENGTH_SHORT).show()
                    else -> showGuide(guide(activity, "系统无法使用添加弹窗，请手动添加。"))
                }
            }
        } catch (_: RuntimeException) {
            showGuide(guide(activity, "系统未能打开添加窗口，请手动添加。"))
        }
    }

    fun guideSteps(xiaomi: Boolean): String {
        val editor = if (xiaomi) {
            "从屏幕右上角下拉打开控制中心，点右上角「编辑」图标（快捷设置编辑器）。旧版控制中心从屏幕顶部下拉两次再点「编辑」。"
        } else {
            "从屏幕顶部下拉两次展开全部快捷开关，点「编辑」或铅笔图标。"
        }
        val addAction = if (xiaomi) {
            "2. 在下面「未添加开关」区域找到「Relay」（图标下方文字以 Relay 开头）。点它右上角的「＋」小圆标——不要只点图标中间，也不要长按往下拖（MIUI 不支持从未添加区拖出）。"
        } else {
            "2. 在下方候选/未添加列表找到「Relay短信转发」，点「＋」或按系统提示长按拖入上方已添加区域。"
        }
        val saveAction = if (xiaomi) {
            "3. 确认「Relay」出现在上面「已添加开关」后，点右上角「完成」保存（点返回键或关闭编辑页不一定会保存）。再重新下拉控制中心确认它还在。"
        } else {
            "3. 点「完成」或按系统提示保存。重新展开控制中心，检查磁贴是否还在。"
        }
        return "1. $editor\n\n" +
            "$addAction\n\n" +
            saveAction
    }

    private fun guide(activity: Activity, reason: String): ModernDialog {
        val brand = PermissionQuickSpec.autostartBrandProfile(Build.MANUFACTURER, Build.BRAND)
        return ModernDialog(activity, "手动添加控制中心磁贴", reason).apply {
            addText(guideSteps(brand == PermissionQuickSpec.BRAND_XIAOMI))
            addButton("知道了") {}
        }
    }
}
