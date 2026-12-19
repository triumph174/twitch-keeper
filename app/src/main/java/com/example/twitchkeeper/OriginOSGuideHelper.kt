package com.example.twitchkeeper

import android.annotation.SuppressLint
import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationManagerCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder

/**
 * vivo / iQOO OriginOS 后台保活引导工具类
 * 仅依赖现有 AndroidX / Material 库，无第三方依赖。
 */
object OriginOSGuideHelper {

    /**
     * 弹出 OriginOS 必开保活设置引导对话框
     */
    fun showGuideDialog(activity: Activity) {
        if (activity.isFinishing || activity.isDestroyed) return

        val density = activity.resources.displayMetrics.density
        val pad = (20 * density).toInt()
        val gap = (10 * density).toInt()

        val batteryIgnored = isIgnoringBatteryOptimizations(activity)
        val notifyEnabled = isNotificationEnabled(activity)

        val scrollView = ScrollView(activity)
        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, (12 * density).toInt(), pad, (8 * density).toInt())
        }

        val intro = TextView(activity).apply {
            text = "为保证 iQOO / vivo OriginOS 后台挂机不被查杀，请逐项确认以下设置："
            textSize = 14f
            setPadding(0, 0, 0, gap)
        }
        container.addView(intro)

        // 1. 电池优化白名单（实时检测）
        addGuideItem(
            context = activity,
            parent = container,
            title = "1. 电池优化白名单  ${if (batteryIgnored) "[已开启]" else "[未开启]"}",
            desc = "避免系统 Doze 机制休眠网络与定时器。",
            btnText = if (batteryIgnored) "查看电池优化" else "一键加入白名单"
        ) {
            openBatteryWhitelist(activity)
        }

        // 2. 允许后台高耗电
        addGuideItem(
            context = activity,
            parent = container,
            title = "2. 允许后台高耗电",
            desc = "路径：设置 → 电池 → 后台耗电管理 → 搜“TwitchKeeper”→ 允许后台高耗电。（注：安卓系统禁止第三方 App 自动滚动系统设置列表）",
            btnText = "跳转后台耗电管理"
        ) {
            openHighPowerSettings(activity)
        }

        // 3. 允许自启动
        addGuideItem(
            context = activity,
            parent = container,
            title = "3. 允许自启动",
            desc = "路径：i管家 → 应用管理 → 权限管理 → 自启动 → 搜索并开启“TwitchKeeper”。",
            btnText = "跳转自启动管理"
        ) {
            openAutoStartSettings(activity)
        }

        // 4. 通知权限（实时检测）
        addGuideItem(
            context = activity,
            parent = container,
            title = "4. 通知权限  ${if (notifyEnabled) "[已开启]" else "[未开启]"}",
            desc = "确保常驻前台服务通知不被关闭，降低被系统清理的概率。",
            btnText = "跳转通知设置"
        ) {
            openNotificationSettings(activity)
        }

        // 5. 多任务卡片加锁（手动操作提示）
        val lockTitle = TextView(activity).apply {
            text = "5. 多任务卡片加锁（需手动操作）"
            textSize = 15f
            setPadding(0, gap, 0, (4 * density).toInt())
            paint.isFakeBoldText = true
        }
        val lockDesc = TextView(activity).apply {
            text = "打开系统多任务后台，找到本应用卡片，向下滑动（或点右上角菜单）点击“锁定”，防止一键清理时被关闭。"
            textSize = 13f
            setPadding(0, 0, 0, gap)
        }
        container.addView(lockTitle)
        container.addView(lockDesc)

        scrollView.addView(container)

        MaterialAlertDialogBuilder(activity)
            .setTitle("OriginOS 保活设置向导")
            .setView(scrollView)
            .setPositiveButton("我知道了", null)
            .setNeutralButton("应用详情") { _, _ ->
                openAppDetails(activity)
            }
            .show()
    }

    private fun addGuideItem(
        context: Context,
        parent: LinearLayout,
        title: String,
        desc: String,
        btnText: String,
        onClick: () -> Unit
    ) {
        val density = context.resources.displayMetrics.density
        val titleView = TextView(context).apply {
            text = title
            textSize = 15f
            paint.isFakeBoldText = true
            setPadding(0, (8 * density).toInt(), 0, (2 * density).toInt())
        }
        val descView = TextView(context).apply {
            text = desc
            textSize = 13f
            setPadding(0, 0, 0, (4 * density).toInt())
        }
        val button = MaterialButton(context).apply {
            text = btnText
            isAllCaps = false
            setOnClickListener { onClick() }
        }
        parent.addView(titleView)
        parent.addView(descView)
        parent.addView(button)
    }

    /**
     * 实时检测是否已加入系统电池优化白名单
     */
    fun isIgnoringBatteryOptimizations(context: Context): Boolean {
        return try {
            val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
            pm.isIgnoringBatteryOptimizations(context.packageName)
        } catch (_: Exception) {
            false
        }
    }

    /**
     * 实时检测通知权限是否开启
     */
    fun isNotificationEnabled(context: Context): Boolean {
        return try {
            NotificationManagerCompat.from(context).areNotificationsEnabled()
        } catch (_: Exception) {
            false
        }
    }

    /**
     * 1. 请求加入电池优化白名单，失败时兜底到电池优化列表/应用详情
     */
    @SuppressLint("BatteryLife")
    fun openBatteryWhitelist(context: Context) {
        val pkg = context.packageName
        val candidates = listOf(
            Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                data = Uri.parse("package:$pkg")
            },
            Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
            buildAppDetailsIntent(pkg)
        )
        launchWithFallback(
            context,
            candidates,
            "请手动前往：设置 → 电池 → 后台耗电管理"
        )
    }

    /**
     * 2. 跳转 vivo / iQOO 后台高耗电管理（多级兜底）
     */
    fun openHighPowerSettings(context: Context) {
        val pkg = context.packageName
        val candidates = listOf(
            // vivo / iQOO 后台高耗电管理页（附带包名参数供支持的 ROM 定位）
            Intent().apply {
                component = ComponentName(
                    "com.vivo.abe",
                    "com.vivo.applicationbehaviorengineer.ui.ExcessivePowerManagerActivity"
                )
                putPackageHints(this, pkg)
            },
            Intent().apply {
                component = ComponentName(
                    "com.iqoo.powersaving",
                    "com.iqoo.powersaving.PowerSavingManagerActivity"
                )
                putPackageHints(this, pkg)
            },
            Intent().apply {
                component = ComponentName(
                    "com.vivo.permissionmanager",
                    "com.vivo.permissionmanager.activity.BgStartUpManagerActivity"
                )
                putPackageHints(this, pkg)
            },
            Intent(Intent.ACTION_POWER_USAGE_SUMMARY),
            Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
            buildAppDetailsIntent(pkg)
        )
        launchWithFallback(
            context,
            candidates,
            "请手动前往：设置 → 电池 → 后台耗电管理 → 搜 TwitchKeeper"
        )
    }

    /**
     * 3. 跳转 vivo / iQOO 自启动管理（多级兜底）
     */
    fun openAutoStartSettings(context: Context) {
        val pkg = context.packageName
        val candidates = listOf(
            // 新版 OriginOS / i管家 权限管理
            Intent().apply {
                component = ComponentName(
                    "com.vivo.permissionmanager",
                    "com.vivo.permissionmanager.activity.BgStartUpManagerActivity"
                )
                putPackageHints(this, pkg)
            },
            Intent().apply {
                component = ComponentName(
                    "com.vivo.permissionmanager",
                    "com.vivo.permissionmanager.activity.PurviewTabActivity"
                )
                putPackageHints(this, pkg)
            },
            // 旧版 i管家 自启动
            Intent().apply {
                component = ComponentName(
                    "com.iqoo.secure",
                    "com.iqoo.secure.ui.phoneoptimize.AddWhiteListActivity"
                )
                putPackageHints(this, pkg)
            },
            Intent().apply {
                component = ComponentName(
                    "com.iqoo.secure",
                    "com.iqoo.secure.ui.phoneoptimize.BgStartUpManager"
                )
                putPackageHints(this, pkg)
            },
            buildAppDetailsIntent(pkg)
        )
        launchWithFallback(
            context,
            candidates,
            "请手动前往：i管家 → 应用管理 → 权限管理 → 自启动 → 搜 TwitchKeeper"
        )
    }

    private fun putPackageHints(intent: Intent, pkg: String) {
        intent.putExtra("packagename", pkg)
        intent.putExtra("package", pkg)
        intent.putExtra(Intent.EXTRA_PACKAGE_NAME, pkg)
    }

    /**
     * 4. 跳转应用通知设置
     */
    fun openNotificationSettings(context: Context) {
        val pkg = context.packageName
        val candidates = mutableListOf<Intent>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            candidates.add(
                Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                    putExtra(Settings.EXTRA_APP_PACKAGE, pkg)
                }
            )
        }
        candidates.add(buildAppDetailsIntent(pkg))
        launchWithFallback(
            context,
            candidates,
            "请手动前往：设置 → 应用与权限 → 本应用 → 通知"
        )
    }

    /**
     * 打开当前应用详情页
     */
    fun openAppDetails(context: Context) {
        launchWithFallback(
            context,
            listOf(buildAppDetailsIntent(context.packageName)),
            "无法打开应用详情，请手动进入系统设置"
        )
    }

    private fun buildAppDetailsIntent(pkg: String): Intent {
        return Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.parse("package:$pkg")
        }
    }

    private fun launchWithFallback(
        context: Context,
        intents: List<Intent>,
        fallbackTip: String
    ) {
        for (intent in intents) {
            try {
                if (context !is Activity) {
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(intent)
                return
            } catch (_: Exception) {
                // 当前组件不存在或无权限导出，继续尝试下一个兜底 Intent
            }
        }
        try {
            Toast.makeText(context, fallbackTip, Toast.LENGTH_LONG).show()
        } catch (_: Exception) {
        }
    }
}
