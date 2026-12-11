package com.example.batteryprobe.data

import android.util.Base64
import com.example.batteryprobe.model.UnlockOutcome
import com.example.batteryprobe.model.UnlockState
import com.example.batteryprobe.root.RootShell
import org.json.JSONObject

/**
 * 「解除电池锁容」的部署器 —— v1.0.1 起只做一件事。
 *
 * 唯一动作：把电量计的循环计数 /sys/class/xm_power/fg_master/cyclecount 写成 60。
 * 这是 BAA 选档的唯一依据（配置里 sysfs_node.cyclecount 就指向它），写成 60 后系统永远
 * 落在第 1 档「新电池」，满充截止电压回到 4535mV（普通档 4485mV，4 档最低 4425mV），
 * 系统里显示的循环次数也一起变成 60。
 *
 * 为什么不再改配置文件（v1.0.0 的做法已废除）：
 *   v1.0.0 还会用 bind mount 把「各档统一取 c0」的载荷盖在
 *   /odm/etc/charger/BAA_config_<device>.json 上，作为「电量计把计数刷回真实值」的双保险。
 *   但 OS4.0.10 的内核模块 mca_smart_charge 有空指针缺陷：HAL 重启时并发 ioctl 会崩在
 *   smart_charge_ioctl+0x24（ldr x8,[x0] ; ldr x19,[x8,#0x690] → 访问 0x690），随即
 *   Kernel panic + msm_watchdog 咬死、整机重启（现场见 /data/vendor/diag/last_kmsg）。
 *   实测开启/关闭时那对服务的状态切换是唯一的触发窗口，而载荷对电压提升没有任何额外
 *   贡献（cyclecount 改成 60 本身就把档位切到了第 1 档）。所以 v1.0.1 把改配置这一层整个
 *   删掉：不写 /odm、不 mount、不 umount，从根上不制造那个状态切换。
 *
 * 为什么还必须让服务重跑一次（[reloadService]）：
 *   内核的 mca_smart_charge 只在 HAL 启动时读一遍配置 —— dmesg 里 smart_charge_file_open /
 *   cal_checksum 与 init 的 service start 严格一一对应，长时间充电也不会重读。所以改完
 *   循环次数必须让它重跑一次，否则内核里还是旧档位的参数表。
 *   BAA-charger 虽然标了 oneshot，实际会以 background 身份长期驻留（实测单次 26s ~ 1808s），
 *   因此这里不做 v1.0.0 那种 `ctl.stop` + `sleep(700)` + `ctl.start`，而是按状态直接
 *   `ctl.restart` / `ctl.start`，一条命令内完成 —— 实测 kill→start 只隔 0.7ms，
 *   而 v1.0.0 是 700ms 以上的空窗。
 *
 * 为什么必须 root：读 /odm 要过 SELinux，写 fg 计数与 setprop ctl.* 要 uid=0。
 *
 * 回滚：循环次数原值备份在 /data/local/tmp/baa_cycle_orig，关闭开关写回。
 * 配置文件从头到尾没被改过，也不存在「改坏刷不回来」的情况。
 */
object BaaUnlocker {

    private const val SERVICE = "BAA-charger"

    /** 电量计的循环计数节点：BAA 的 sysfs_node.cyclecount 指向它，mode 664，root 可写 */
    private const val FG_CYCLE = "/sys/class/xm_power/fg_master/cyclecount"

    /** 系统实际展示给 App 的那个属性（0444 只读，靠电量计同步，写不进去） */
    private const val PS_CYCLE = "/sys/class/power_supply/battery/cycle_count"

    /** 循环次数原值备份（纯数字一行），恢复原厂时按它写回 */
    private const val CYCLE_BACKUP = "/data/local/tmp/baa_cycle_orig"

    /** 解锁后写入的循环次数：60 次 → 落在 BAA 第 1 档（1-100）新电池区间 */
    const val TARGET_CYCLE = 60

    /** OTA 后目录可能变，按优先级扫一遍 */
    private val searchDirs = listOf(
        "/odm/etc/charger",
        "/vendor/etc/charger",
        "/my_product/etc/charger",
        "/system_ext/etc/charger",
        "/product/etc/charger",
        "/system/etc/charger",
    )

    // ---------------- 基础探测 ----------------

    fun device(): String =
        RootShell.exec("getprop ro.product.device").stdout.trim().ifBlank { "unknown" }

    /** 定位本机型的 BAA 配置文件，找不到返回 null */
    fun locateTarget(dev: String): String? {
        for (dir in searchDirs) {
            val p = "$dir/BAA_config_$dev.json"
            if (RootShell.exists(p)) return p
        }
        // 机型代号对不上时，退而求其次用目录里唯一那份
        for (dir in searchDirs) {
            val out = RootShell.exec("ls $dir/BAA_config_*.json 2>/dev/null | grep -v common | head -2").stdout
                .lineSequence().map { it.trim() }.filter { it.isNotBlank() }.toList()
            if (out.size == 1) return out[0]
        }
        return null
    }

    /**
     * 判断该路径上是否还挂着 v1.0.0 遗留的载荷。
     *
     * 必须在 PID1 的 mount namespace 里查：app 进程的 ns 是 init 的 slave，
     * init 的挂载会单向传播进来（所以 app 自己看得到），但 app 里做的 umount
     * 不会回传出去。用 app 自己的 /proc/mounts 判断，会在「卸载后仍挂着」时误报为已卸载。
     */
    fun isMounted(target: String): Boolean {
        val n = RootShell.exec("nsenter -t 1 -m -- grep -cF ' $target ' /proc/mounts 2>/dev/null")
            .stdout.trim().lineSequence().lastOrNull()?.trim()
        return (n?.toIntOrNull() ?: 0) > 0
    }

    /** 在 PID1 namespace 里卸载（普通 umount 失败时用 lazy 兜底） */
    private fun umountInPid1(target: String, lazy: Boolean = false): RootShell.ExecResult {
        val flag = if (lazy) "-l " else ""
        return RootShell.exec("nsenter -t 1 -m -- umount $flag${RootShell.quote(target)} 2>&1")
    }

    /**
     * 清掉旧版本遗留的载荷挂载。
     *
     * v1.0.0 会把载荷 bind mount 到配置路径上，重启即消失。但升级后如果没重启，
     * 残留的挂载会让「读配置算电压」读到我们自己那份载荷，所以开/关时顺手清一次。
     * 这里只 umount，不重启任何服务 —— 不触碰那个会崩的 ioctl 路径。
     */
    private fun purgeStaleMount(target: String): Boolean {
        if (!isMounted(target)) return true
        umountInPid1(target)
        if (isMounted(target)) umountInPid1(target, lazy = true)
        return !isMounted(target)
    }

    private fun base64ToText(b64: String): String {
        if (b64.isBlank()) return ""
        return runCatching { String(Base64.decode(b64, Base64.DEFAULT), Charsets.UTF_8) }.getOrDefault("")
    }

    /**
     * 只读地取配置原文（绝不写）。
     *
     * 用 PID1 的视图读：HAL 与内核看到的就是这一份，保证显示出来的档位/电压是真实的。
     */
    private fun readConfigText(target: String): String {
        val b64 = RootShell.exec(
            "nsenter -t 1 -m -- base64 ${RootShell.quote(target)} 2>/dev/null | tr -d '\\n\\r'",
        ).stdout.trim()
        return base64ToText(b64)
    }

    // ---------------- 循环次数（电量计 FG 计数） ----------------

    /**
     * 读当前循环次数。
     *
     * 优先读 fg_master/cyclecount：BAA 就是拿它选档，且它可写；
     * power_supply/battery/cycle_count 是只读属性，由电量计周期同步，作为兜底。
     */
    fun readCycle(): Int? {
        RootShell.exec("cat $FG_CYCLE 2>/dev/null").stdout.trim().toIntOrNull()?.let { return it }
        return RootShell.exec("cat $PS_CYCLE 2>/dev/null").stdout.trim().toIntOrNull()
    }

    /** 改动前的原始循环次数（备份文件），没备份过返回 null */
    fun readCycleOriginal(): Int? =
        RootShell.exec("cat $CYCLE_BACKUP 2>/dev/null").stdout.trim().toIntOrNull()

    /**
     * 写循环次数。
     *
     * 只能写 fg_master/cyclecount —— power_supply 那个属性是 0444，内核在 open 阶段就拒了。
     * 写完立刻读回校验：这个节点有 store 回调，写成功会同时改掉系统里显示的循环次数。
     */
    private fun writeCycle(value: Int): Boolean {
        RootShell.exec("echo $value > $FG_CYCLE 2>&1")
        if (readCycle() == value) return true
        // 极少数 ROM 只把可写节点放在 power_supply 下，再试一次
        RootShell.exec("echo $value > $PS_CYCLE 2>&1")
        return readCycle() == value
    }

    /**
     * 备份原始循环次数：只在没有备份、且当前值看起来是「没改过的真实值」时才写。
     * 阈值用 TARGET_CYCLE：已经被人改成 60 之类的小数字时不能拿它当原值，
     * 否则恢复原厂会恢复成 60。
     */
    private fun ensureCycleBackup(current: Int?) {
        if (readCycleOriginal() != null) return
        if (current != null && current > TARGET_CYCLE) {
            RootShell.exec("echo $current > $CYCLE_BACKUP; chmod 644 $CYCLE_BACKUP")
        }
    }

    // ---------------- 状态 ----------------

    fun state(): UnlockState {
        if (!RootShell.detect()) {
            return UnlockState(rooted = false, note = "未获取 Root —— 解锁需要 uid=0（KernelSU / Magisk）")
        }
        val dev = device()
        val target = locateTarget(dev)
            ?: return UnlockState(
                rooted = true, device = dev,
                note = "未找到 BAA 配置文件，这个 ROM 可能没有电池抗老化策略",
            )

        // 旧版遗留挂载：只报告 + 在开/关时清理，不在读取状态时动它（读也可能被 HAL 持有 fd）
        val stale = isMounted(target)
        val cycleBackupReady = readCycleOriginal() != null

        val text = readConfigText(target)
        val cycle = readCycle()
        val cycleOrig = readCycleOriginal()
        val patched = cycle != null && when {
            cycleOrig != null -> cycle < cycleOrig
            else -> cycle <= TARGET_CYCLE
        }

        if (text.isBlank()) {
            return UnlockState(
                rooted = true, device = dev, targetPath = target, staleMount = stale,
                cycleBackupReady = cycleBackupReady, cycleCount = cycle, cycleOriginal = cycleOrig,
                cycleTarget = TARGET_CYCLE, cyclePatched = patched,
                note = "读取配置失败（SELinux 或权限异常），但循环计数仍可写入",
            )
        }

        val root = runCatching { JSONObject(BaaCodec.decrypt(text)) }.getOrNull()
            ?: return UnlockState(
                rooted = true, device = dev, targetPath = target, staleMount = stale,
                cycleBackupReady = cycleBackupReady, cycleCount = cycle, cycleOriginal = cycleOrig,
                cycleTarget = TARGET_CYCLE, cyclePatched = patched,
                note = "配置解密失败，格式与预期不符（可能不是小米 BAA 载荷）",
            )

        // 当前档位按「现在的循环次数」定位（解锁后就是第 1 档）；
        // 原厂电压按「原始循环次数」定位，否则解锁状态下 4535→4535 比不出提升量
        val now = BaaCodec.describe(root, cycle)
            ?: return UnlockState(
                rooted = true, device = dev, targetPath = target, staleMount = stale,
                cycleBackupReady = cycleBackupReady, cycleCount = cycle, cycleOriginal = cycleOrig,
                cycleTarget = TARGET_CYCLE, cyclePatched = patched,
                note = "配置里没有 cyclecount 档位表",
            )
        val baseline = BaaCodec.describe(root, cycleOrig ?: cycle) ?: now

        return UnlockState(
            rooted = true,
            staleMount = stale,
            device = dev,
            targetPath = target,
            supported = true,
            slots = now.slotCount,
            slotIndex = now.slotIndex,
            slotRange = now.slotRange,
            cycleCount = cycle,
            cycleOriginal = cycleOrig,
            cycleTarget = TARGET_CYCLE,
            cyclePatched = patched,
            factoryVterm = baseline.factoryVterm,
            unlockedVterm = now.unlockedVterm,
            tempRange = now.tempRange,
            cycleBackupReady = cycleBackupReady,
        )
    }

    // ---------------- 开关 ----------------

    /**
     * 打开开关：备份循环原值 → 写 60 → 让 BAA 重读策略。
     *
     * 全过程不写任何系统文件、不 mount/umount 配置路径（只清理 v1.0.0 的遗留挂载）。
     */
    fun enable(): UnlockOutcome {
        if (!RootShell.detect()) {
            return UnlockOutcome(false, "没有 Root", "解锁需要 uid=0。请先在 KernelSU 中授权本应用。")
        }
        val dev = device()
        val target = locateTarget(dev)
            ?: return UnlockOutcome(false, "找不到配置", "本 ROM 没有 BAA_config_$dev.json，无锁容策略可解。")

        // 1) 清掉 v1.0.0 遗留的载荷挂载（只 umount，不重启服务）
        val cleaned = purgeStaleMount(target)

        // 2) 读一份配置只为「报告提升量」，读不到也不影响解锁（循环计数才是唯一开关）
        val slotText = runCatching {
            val rootObj = JSONObject(BaaCodec.decrypt(readConfigText(target)))
            val now = BaaCodec.describe(rootObj, readCycle())
            val orig = BaaCodec.describe(rootObj, readCycleOriginal() ?: readCycle())
            if (now != null && orig != null) "第 ${orig.slotIndex} 档 ${orig.factoryVterm} mV → " +
                "第 ${now.slotIndex} 档 ${now.unlockedVterm} mV" else null
        }.getOrNull()

        // 3) 循环次数：写 60，BAA 才会认定这是「新电池第 1 档」。
        //    这一步同时改掉系统里显示的循环次数（两个节点读同一份电量计数据）。
        val cycleBefore = readCycle()
        if (cycleBefore == null) {
            return UnlockOutcome(
                false, "读不到循环次数",
                "无法读取 $FG_CYCLE，写不了也就无法解锁。可尝试重启手机后再试。",
                detail = "target=$target",
            )
        }
        ensureCycleBackup(cycleBefore)
        val cycleWritten = writeCycle(TARGET_CYCLE)
        val cycleAfter = readCycle()
        val cycleLine = "循环 $cycleBefore → ${cycleAfter ?: "?"}（目标 $TARGET_CYCLE）" +
            (if (cycleWritten) " ✓" else " ✗ 写入未生效")

        if (!cycleWritten) {
            if (cycleBefore > TARGET_CYCLE) writeCycle(cycleBefore)
            return UnlockOutcome(
                false, "循环写入失败",
                "电量计不接受新的循环次数，策略仍是原档位。已把计数写回原值。",
                detail = "$cycleLine\nnode=$FG_CYCLE",
            )
        }

        // 4) 让 BAA 重读策略并下发内核
        val svc = reloadService()

        return UnlockOutcome(
            true, "已解除锁容",
            "循环次数已改为 $TARGET_CYCLE，BAA 按第 1 档（新电池）充电。" +
                (slotText?.let { "满充截止 $it。" } ?: "") +
                "温度窗口保持原厂，配置文件未做任何修改。",
            detail = buildString {
                append(cycleLine).append('\n')
                slotText?.let { append("档位：").append(it).append('\n') }
                append("旧版挂载：").append(if (cleaned) "已清除/无" else "仍有残留，建议重启一次").append('\n')
                append("服务：").append(svc)
            },
        )
    }

    /** 关闭开关：循环次数写回原值 → 让 BAA 重读策略，回到原厂档位 */
    fun disable(): UnlockOutcome {
        if (!RootShell.detect()) {
            return UnlockOutcome(false, "没有 Root", "恢复原厂需要 uid=0。")
        }
        val target = locateTarget(device())
            ?: return UnlockOutcome(false, "找不到配置", "无法定位 BAA 配置文件。")

        val orig = readCycleOriginal()
        val cycleNow = readCycle()
        val cleaned = purgeStaleMount(target)

        var cycleOk = true
        val cycleLine: String = if (orig != null) {
            val already = cycleNow == orig
            cycleOk = if (already) true else writeCycle(orig)
            "循环 ${cycleNow ?: "?"} → ${readCycle() ?: "?"}（原值 $orig）" +
                (if (cycleOk) " ✓" else " ✗ 写回失败")
        } else if (cycleNow != null && cycleNow <= TARGET_CYCLE) {
            cycleOk = false
            "循环 $cycleNow：没有原值备份，无法自动恢复（重刷/手动写 $FG_CYCLE 可还原）"
        } else {
            "循环 ${cycleNow ?: "?"}：本来就是原值，未改动"
        }

        val svc = reloadService()

        return UnlockOutcome(
            cycleOk,
            if (cycleOk) "已恢复原厂" else "循环未恢复",
            if (cycleOk) "循环次数已回到原值，BAA 按真实循环档位降压充电。$cycleLine"
            else "策略已按当前循环次数重算，但原值写回失败。$cycleLine",
            detail = buildString {
                append("服务：").append(svc).append('\n')
                append("旧版挂载：").append(if (cleaned) "已清除/无" else "仍有残留，建议重启一次").append('\n')
                append("备份：$CYCLE_BACKUP")
            },
        )
    }

    /**
     * 让 BAA 重新读一遍策略并下发内核。
     *
     * 内核的 mca_smart_charge 只在 HAL 启动时读配置（dmesg 里 smart_charge_file_open /
     * smart_charge_cal_checksum 与 init 的 service start 一一对应），所以必须重跑一次，
     * 否则内核里仍是旧档位的参数表 —— 循环次数改了，实际充电电压不会变。
     *
     * BAA-charger 标了 oneshot，但会长期驻留（实测 26s ~ 1808s），所以按当前状态选
     * restart / start，一条 sh 命令内完成。比起 v1.0.0 的 stop + sleep(700) + start，
     * 这里 init 内部的 kill→start 只隔约 0.7ms，把「服务不在」的空窗压掉了三个数量级。
     */
    private fun reloadService(): String {
        val r = RootShell.exec(
            "st=\$(getprop init.svc.$SERVICE); " +
                "case \"\$st\" in running) setprop ctl.restart $SERVICE ;; *) setprop ctl.start $SERVICE ;; esac; " +
                "sleep 2; echo \"svc=\$(getprop init.svc.$SERVICE)\"",
        )
        val out = (r.stdout + r.stderr).trim()
        val svcLine = out.lineSequence().lastOrNull { it.startsWith("svc=") }?.removePrefix("svc=")
        if (!svcLine.isNullOrBlank()) return "$SERVICE 已重启（state=$svcLine）"

        // 这个 ROM 可能没有 BAA-charger，退回重启主 HAL（会让系统短暂重连 HAL）
        RootShell.exec("setprop ctl.restart batteryantiaging 2>&1")
        Thread.sleep(1200)
        val st2 = RootShell.exec("getprop init.svc.batteryantiaging").stdout.trim()
        return "BAA-charger 无响应，已重启 batteryantiaging（${st2.ifBlank { "?" }}）"
    }

    /** 内核是否真的读到了配置并下发参数（有则说明生效） */
    fun kernelEvidence(): String {
        val r = RootShell.exec(
            "dmesg 2>/dev/null | grep -iE 'smart_charge_file_open|cal checksum|handle_baa_data' | tail -6",
        )
        return (r.stdout + r.stderr).trim()
    }
}
