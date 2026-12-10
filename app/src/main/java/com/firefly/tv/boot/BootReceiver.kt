package com.firefly.tv.boot

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.firefly.tv.ui.MainActivity

/**
 * 开机自启（`BOOT_COMPLETED`）。
 * 不再声明 `CATEGORY_HOME` 抢主屏，避免被设为默认桌面后无法操作电视原系统和其他应用。
 */
class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        val launch = Intent(context, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { context.startActivity(launch) }
    }
}
