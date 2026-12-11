package com.example.batteryprobe.model

/** 一次电池读数的快照 */
data class BatterySnapshot(
    val time: String = "",
    val capacityPct: Int? = null,
    val voltageMv: Int? = null,
    val currentMa: Int? = null,
    val temperatureC: Float? = null,
    val cycleCount: Int? = null,
    val designMah: Int? = null,
    val fullMah: Int? = null,
    val healthPct: Float? = null,
    val status: String = "",
    val source: String = "",
)

/**
 * 「解除电池锁容」开关的当前状态。
 *
 * 原理回顾：小米 BAA（Battery Anti-Aging）策略按循环次数分档，档位越高满充截止电压越低
 * （popsicle 4 档：c0 4535mV → c3 4425mV）。
 *
 * v1.0.1 起解锁只做一件事：把电量计循环计数
 * （/sys/class/xm_power/fg_master/cyclecount）改成 60，BAA 永远落在第 1 档「新电池」，
 * 系统里显示的循环次数也一起变成 60。
 * 配置文件一个字不动 —— v1.0.0 用 bind mount 盖载荷的做法已废除，
 * 因为 4.0.10 内核的 mca_smart_charge 在 HAL 重启并发 ioctl 时会空指针崩溃重启。
 */
data class UnlockState(
    val rooted: Boolean = false,
    /** 是否检测到 v1.0.0 遗留的载荷挂载（重启即消失；开/关时会自动清理） */
    val staleMount: Boolean = false,
    val device: String = "",
    val targetPath: String = "",
    /** 是否成功解析到配置（找不到配置说明这个 ROM 没有 BAA） */
    val supported: Boolean = false,
    val slots: Int = 0,
    /** 当前循环次数对应的档位，1-based */
    val slotIndex: Int = 0,
    val slotRange: String = "",
    val cycleCount: Int? = null,
    /** 改动前的原始循环次数（从备份读；没有备份时为 null） */
    val cycleOriginal: Int? = null,
    /** 本次解锁写入的目标循环次数 */
    val cycleTarget: Int = 60,
    /** 电量计里的循环次数是否已被改成目标值 */
    val cyclePatched: Boolean = false,
    /** 当前档位原厂的满充截止电压（按原始循环次数算） */
    val factoryVterm: Int? = null,
    /** 解锁后（统一按 c0 档）的截止电压 */
    val unlockedVterm: Int? = null,
    /** 温度窗口，保持原厂不变 */
    val tempRange: String = "",
    /** 是否已备份循环次数原值（有才能安全回滚） */
    val cycleBackupReady: Boolean = false,
    val note: String = "",
) {
    /** 解锁能多充进的电压差（mV） */
    val gainMv: Int?
        get() {
            val f = factoryVterm ?: return null
            val u = unlockedVterm ?: return null
            return u - f
        }
}

/** 一次开关操作的结果 */
data class UnlockOutcome(
    val ok: Boolean,
    val title: String,
    val message: String,
    /** 证据行：挂载命令/服务状态/校验结果，失败时用来定位 */
    val detail: String = "",
)
