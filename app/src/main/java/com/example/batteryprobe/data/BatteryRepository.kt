package com.example.batteryprobe.data

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import com.example.batteryprobe.model.BatterySnapshot
import com.example.batteryprobe.root.RootShell
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 电池读数。
 *
 * 数据来源分两层：
 *   1. ACTION_BATTERY_CHANGED 的 sticky 广播（BatteryManager）——普通应用权限即可，
 *      给 level / voltage / temperature / status / health。
 *   2. sysfs（需要 root）——charge_full、charge_full_design、cycle_count、qmax，
 *      这些是 system_server 之外才有的细节，也是判断「锁容」效果的依据。
 *
 * 没有 root 时只显示第 1 层，不报错。
 */
object BatteryRepository {

    private const val BAT = "/sys/class/power_supply/battery"
    private const val FG = "/sys/class/xm_power/fg_master"

    private fun now(): String = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())

    private fun mapStatus(raw: Int): String = when (raw) {
        BatteryManager.BATTERY_STATUS_CHARGING -> "充电中"
        BatteryManager.BATTERY_STATUS_DISCHARGING -> "放电中"
        BatteryManager.BATTERY_STATUS_NOT_CHARGING -> "未充电"
        BatteryManager.BATTERY_STATUS_FULL -> "已充满"
        else -> "未知"
    }

    /** µV/µAh → mV/mAh；不同内核单位不统一，按数量级判断 */
    private fun microToMilli(raw: Double): Int =
        if (kotlin.math.abs(raw) > 100_000) (raw / 1000).toInt() else raw.toInt()

    fun readSnapshot(context: Context): BatterySnapshot {
        val bm = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager

        // ---- 第 1 层：系统广播 ----
        var pct: Int? = null
        var mv: Int? = null
        var tempC: Float? = null
        var status = ""
        runCatching {
            val i = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            if (i != null) {
                val level = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
                val scale = i.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
                if (level >= 0 && scale > 0) pct = level * 100 / scale
                i.getIntExtra(BatteryManager.EXTRA_VOLTAGE, -1).takeIf { it > 0 }?.let { mv = it }
                i.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
                    .takeIf { it != Int.MIN_VALUE && it >= -300 }?.let { tempC = it / 10f }
                status = mapStatus(i.getIntExtra(BatteryManager.EXTRA_STATUS, -1))
            }
        }
        // 广播失败时退回 BatteryManager 查询（API 21+）
        if (pct == null) pct = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)?.takeIf { it in 0..100 }

        // ---- 第 2 层：sysfs（root）----
        var cycle: Int? = null
        var design: Int? = null
        var full: Int? = null
        var currentMa: Int? = null
        var source = if (pct != null) "系统广播" else "无数据"

        if (RootShell.rootReady) {
            // 合成一条命令：每个 cat 一次 su 的话要 5 个进程、几百毫秒，页面刷新会明显卡顿
            val out = RootShell.exec(
                "echo CC=\$(cat $FG/cyclecount 2>/dev/null); " +
                    "echo CY=\$(cat $BAT/cycle_count 2>/dev/null); " +
                    "echo DS=\$(cat $BAT/charge_full_design 2>/dev/null); " +
                    "echo FL=\$(cat $BAT/charge_full 2>/dev/null); " +
                    "echo CU=\$(cat $BAT/current_now 2>/dev/null)",
            ).stdout
            fun field(key: String): String =
                out.lineSequence().firstOrNull { it.startsWith("$key=") }
                    ?.substringAfter('=')?.trim().orEmpty()

            cycle = field("CC").toIntOrNull() ?: field("CY").toIntOrNull()
            val d = field("DS").toDoubleOrNull()
            val f = field("FL").toDoubleOrNull()
            if (d != null && d > 0) design = microToMilli(d)
            if (f != null && f > 0) full = microToMilli(f)
            field("CU").toDoubleOrNull()?.let { currentMa = microToMilli(it) }
            if (cycle != null || full != null) source = "sysfs + 广播"
        }

        val health = if (design != null && full != null && design > 0) full.toFloat() / design * 100f else null

        return BatterySnapshot(
            time = now(),
            capacityPct = pct,
            voltageMv = mv,
            currentMa = currentMa,
            temperatureC = tempC,
            cycleCount = cycle,
            designMah = design,
            fullMah = full,
            healthPct = health,
            status = status,
            source = source,
        )
    }
}
