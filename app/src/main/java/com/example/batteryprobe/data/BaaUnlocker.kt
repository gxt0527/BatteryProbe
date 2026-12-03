package com.example.batteryprobe.data

import android.util.Base64
import com.example.batteryprobe.model.UnlockOutcome
import com.example.batteryprobe.model.UnlockState
import com.example.batteryprobe.root.RootShell
import org.json.JSONObject

/**
 * 「解除电池锁容」的部署器。
 *
 * 做两件事：
 *   1) 把电量计的循环计数 /sys/class/xm_power/fg_master/cyclecount 写成 60。
 *      这是 BAA 选档的唯一依据（配置里 sysfs_node.cyclecount 就指向它），写成 60 后
 *      系统永远落在第 1 档「新电池」；同时系统里看到的循环次数也一起变成 60。
 *   2) 再用 bind mount 把 /odm/etc/charger/BAA_config_<device>.json 盖成一份
 *      「各循环档位统一按 c0 电压充电」的载荷，然后让 BAA-charger 服务重读并下发内核。
 *      这一层是双保险：万一电量计把计数刷回真实值，充电参数仍按新电池走。
 *
 * 为什么不能用 Shizuku/shell：读 /odm 要过 SELinux，mount 要 CAP_SYS_ADMIN，都只有 root 能做。
 *
 * 为什么必须 nsenter -t 1 -m：只在当前 shell 的 namespace 里 mount，只有自己看得见；
 * HAL 和 BAA-charger 在 PID1 的 namespace，必须进同一个才读得到。
 *
 * 回滚：循环次数原值备份在 /data/local/tmp/baa_cycle_orig，关闭开关写回；
 * 配置分区是只读的（erofs + dm-verity），umount 即恢复原厂，不存在改坏刷不回来的情况。
 */
object BaaUnlocker {

    private const val CONFIG_DIR = "/odm/etc/charger"
    private const val PAYLOAD = "/data/local/tmp/baa_payload.json"
    private const val ORIGINAL = "/data/local/tmp/baa_orig.json"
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
     * 判断该路径上是否已有我们的 bind mount。
     *
     * 必须在 PID1 的 mount namespace 里查：app 进程的 ns 是 init 的 slave，
     * init 的挂载会单向传播进来（所以 app 自己看得到），但 app 里做的 umount
     * 不会回传出去。用 app 自己的 /proc/mounts 判断，会在「卸载后仍挂着」时
     * 误报为已卸载。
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

    private fun base64ToText(b64: String): String {
        if (b64.isBlank()) return ""
        return runCatching { String(Base64.decode(b64, Base64.DEFAULT), Charsets.UTF_8) }.getOrDefault("")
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

    /**
     * 读「原厂」载荷文本。
     *
     * 已挂载时必须从备份读 —— 此时 /odm 那条路径读到的是我们自己的载荷，
     * 拿它当原厂会把自己二次加工（电压再也降不回去）。
     */
    private fun readOriginalText(target: String, mounted: Boolean): String {
        return if (mounted) {
            if (RootShell.exists(ORIGINAL)) base64ToText(RootShell.readFileBase64(ORIGINAL)) else ""
        } else {
            // 用 PID1 的视图读：app 的 ns 是 init 的 slave，卸载事件虽会传播过来，
            // 但读「原厂」这一步太关键，宁可多一层 nsenter 保证看到的就是 HAL 看到的
            val b64 = RootShell.exec(
                "nsenter -t 1 -m -- base64 ${RootShell.quote(target)} 2>/dev/null | tr -d '\\n\\r'",
            ).stdout.trim()
            base64ToText(b64)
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

        val mounted = isMounted(target)
        val text = readOriginalText(target, mounted)
        val backupReady = RootShell.exists(ORIGINAL)

        if (text.isBlank()) {
            return UnlockState(
                rooted = true, device = dev, targetPath = target, mounted = mounted,
                backupReady = backupReady,
                note = if (mounted) "已挂载，但原厂备份丢失，无法计算基准电压（建议关闭开关后重试）"
                else "读取配置失败（SELinux 或权限异常）",
            )
        }

        val cycle = readCycle()
        val cycleOrig = readCycleOriginal()

        val root = runCatching { JSONObject(BaaCodec.decrypt(text)) }.getOrNull()
            ?: return UnlockState(
                rooted = true, device = dev, targetPath = target, mounted = mounted,
                backupReady = backupReady, cycleCount = cycle,
                note = "配置解密失败，格式与预期不符（可能不是小米 BAA 载荷）",
            )

        // 当前档位按「现在的循环次数」定位（解锁后就是第 1 档）；
        // 原厂电压按「原始循环次数」定位，否则解锁状态下 4485→4485 比不出提升量
        val now = BaaCodec.describe(root, cycle)
            ?: return UnlockState(
                rooted = true, device = dev, targetPath = target, mounted = mounted,
                backupReady = backupReady, cycleCount = cycle,
                note = "配置里没有 cyclecount 档位表",
            )
        val baseline = BaaCodec.describe(root, cycleOrig ?: cycle) ?: now
        val patched = cycle != null && when {
            cycleOrig != null -> cycle < cycleOrig
            else -> cycle <= TARGET_CYCLE
        }

        return UnlockState(
            rooted = true,
            mounted = mounted,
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
            backupReady = backupReady,
        )
    }

    // ---------------- 开关 ----------------

    /** 打开开关：备份 → 改循环次数 → 生成载荷 → bind mount → 重启服务 */
    fun enable(): UnlockOutcome {
        if (!RootShell.detect()) {
            return UnlockOutcome(false, "没有 Root", "解锁需要 uid=0。请先在 KernelSU 中授权本应用。")
        }
        val dev = device()
        val target = locateTarget(dev)
            ?: return UnlockOutcome(false, "找不到配置", "本 ROM 没有 $CONFIG_DIR/BAA_config_$dev.json")

        // 1) 已挂载先撤掉，保证接下来读到的是真正的原厂文件
        if (isMounted(target)) {
            umountInPid1(target)
            if (isMounted(target)) umountInPid1(target, lazy = true)
            if (isMounted(target)) {
                return UnlockOutcome(
                    false, "旧挂载撤不掉",
                    "上一层载荷仍挂在配置路径上（可能有进程持有 fd）。重启手机后重试最稳。",
                    detail = "target=$target",
                )
            }
        }

        // 2) 读原厂并做备份（备份是关闭开关的基准，必须是真的原厂）
        val origText = readOriginalText(target, mounted = false)
        if (origText.isBlank()) {
            return UnlockOutcome(false, "读取配置失败", "拿不到原厂载荷，可能是 SELinux 拒绝或文件不存在。", detail = "target=$target")
        }
        if (!BaaCodec.isEncrypted(origText)) {
            return UnlockOutcome(
                false, "配置格式不匹配",
                "该文件不是 BAA_ENC 加密格式，本工具无法处理（可能是已解密版本或另一套策略）。",
                detail = "head=" + origText.take(32),
            )
        }
        RootShell.writeTextFile(ORIGINAL, origText)

        // 3) 解密 → 拉平档位（可能已经没有可抬的，那就只改循环次数）
        val rootObj = runCatching { JSONObject(BaaCodec.decrypt(origText)) }.getOrElse {
            return UnlockOutcome(false, "解密失败", it.message ?: "未知错误", detail = "size=${origText.length}")
        }
        val report = BaaCodec.flattenAllSlots(rootObj)

        // 3.5) 循环次数：写 60 次，BAA 才会认定这是「新电池第 1 档」。
        //      这一步同时改掉系统里显示的循环次数（两个节点读同一份电量计数据）。
        val cycleBefore = readCycle()
        ensureCycleBackup(cycleBefore)
        val cycleWritten = writeCycle(TARGET_CYCLE)
        val cycleAfter = readCycle()
        val cycleLine = "循环 ${cycleBefore ?: "?"} → ${cycleAfter ?: "?"}（目标 $TARGET_CYCLE）" +
            (if (cycleWritten) " ✓" else " ✗ 写入未生效")

        if (report.total == 0) {
            // 电压本来就一致：这次只改循环次数，BAA 重算后就落在第 1 档
            val svc = restartService()
            return UnlockOutcome(
                cycleWritten,
                if (cycleWritten) "已解除锁容" else "循环写入失败",
                if (cycleWritten)
                    "配置里各档电压本来就一致，本次只把循环次数改为 $TARGET_CYCLE，BAA 已切到第 1 档。"
                else "配置无需改电压，但循环次数没能写入，策略仍按原档位。",
                detail = "$cycleLine\n服务：$svc",
            )
        }

        val newPayload = BaaCodec.encrypt(rootObj.toString())

        // 4) 落地载荷文件
        val w = RootShell.writeTextFile(PAYLOAD, newPayload)
        if (!w.ok) {
            if (cycleBefore != null && cycleBefore > TARGET_CYCLE) writeCycle(cycleBefore)
            return UnlockOutcome(false, "写入载荷失败", "无法写入 $PAYLOAD", detail = w.stderr.take(300))
        }
        // 权限 / 属主 / SELinux 标签必须与目标文件完全一致，否则 HAL 静默读不到（不报错）
        val label = RootShell.selinuxLabel(target)
        RootShell.exec(
            "chmod 644 ${RootShell.quote(PAYLOAD)}; " +
                "chown 0:0 ${RootShell.quote(PAYLOAD)}; " +
                (if (label.isNotBlank()) "chcon ${RootShell.quote(label)} ${RootShell.quote(PAYLOAD)}" else "true"),
        )

        // 5) 进 PID1 的 mount namespace 挂载
        val m = RootShell.exec(
            "nsenter -t 1 -m -- mount -o bind ${RootShell.quote(PAYLOAD)} ${RootShell.quote(target)} 2>&1",
        )
        if (!m.ok) {
            val err = (m.stderr + m.stdout).trim()
            // 挂载失败就把循环计数撤回去，不留「循环改了但电压没改」的半状态
            if (cycleBefore != null && cycleBefore > TARGET_CYCLE) writeCycle(cycleBefore)
            return UnlockOutcome(
                false, "挂载失败",
                if (err.contains("Permission denied", true))
                    "SELinux 拒绝了 mount。可临时 setenforce 0 后重试（本次开机有效，重启自动恢复）。"
                else "bind mount 没有成功，详见下方证据。",
                detail = "rc=${m.exitCode} ${err.take(300)}",
            )
        }

        // 6) 校验：内容必须逐字节一致，否则立刻撤销，不留半挂载
        //    同样在 PID1 里比，确保校验的是 HAL 真正会读到的那份
        val same = RootShell.exec(
            "nsenter -t 1 -m -- cmp -s ${RootShell.quote(PAYLOAD)} ${RootShell.quote(target)} && echo Y || echo N",
        ).stdout.trim().endsWith("Y")
        if (!same) {
            umountInPid1(target)
            if (cycleBefore != null && cycleBefore > TARGET_CYCLE) writeCycle(cycleBefore)
            return UnlockOutcome(false, "校验不一致", "挂载后读到的内容与载荷不同，已自动撤销。", detail = "payload=$PAYLOAD")
        }

        // 7) 让 BAA-charger 重读配置：它是 oneshot + --charger，解析后经 ioctl 把参数下发内核
        val svc = restartService()

        return UnlockOutcome(
            true, "已解除锁容",
            "循环次数改为 $TARGET_CYCLE，各档位统一按第 1 档电压充电（+${(report.vtermChanges)} 处 vterm / ${report.stepChanges} 处台阶）。" +
                "温度窗口保持原厂，未做放宽。重启手机后自动恢复。",
            detail = buildString {
                append(cycleLine).append('\n')
                append("vterm 改动 ${report.vtermChanges} 处 · 台阶 ${report.stepChanges} 处 · 档位 ${report.slotCount}\n")
                append("label=$label\n")
                append("服务：$svc")
            },
        )
    }

    /** 关闭开关：恢复循环次数 → 撤挂载 → 重启服务，回到原厂策略 */
    fun disable(): UnlockOutcome {
        if (!RootShell.detect()) {
            return UnlockOutcome(false, "没有 Root", "恢复原厂需要 uid=0。")
        }
        val target = locateTarget(device())
            ?: return UnlockOutcome(false, "找不到配置", "无法定位 BAA 配置文件。")

        // 1) 循环次数写回原值。
        //    这一步必须独立于挂载：重启后 bind mount 会消失，但电量计里的计数不会自己回去。
        val orig = readCycleOriginal()
        val cycleNow = readCycle()
        var cycleOk = true
        val cycleLine: String = if (orig != null) {
            cycleOk = writeCycle(orig)
            "循环 ${cycleNow ?: "?"} → ${readCycle() ?: "?"}（原值 $orig）" + if (cycleOk) " ✓" else " ✗ 写回失败"
        } else if (cycleNow != null && cycleNow <= TARGET_CYCLE) {
            cycleOk = false
            "循环 $cycleNow：没有原值备份，无法自动恢复（重刷/手动写 $FG_CYCLE 可还原）"
        } else {
            "循环 ${cycleNow ?: "?"}：本来就是原值，未改动"
        }

        // 2) 撤挂载
        if (!isMounted(target)) {
            restartService()
            return UnlockOutcome(
                cycleOk,
                if (cycleOk) "已恢复原厂" else "挂载已清，循环未恢复",
                "当前没有挂载载荷，配置是原厂文件。$cycleLine",
                detail = "备份：$ORIGINAL",
            )
        }

        val r = umountInPid1(target)
        var still = isMounted(target)
        if (still) {
            // HAL 持有 fd 时普通 umount 会 EBUSY，用 lazy 兜底
            umountInPid1(target, lazy = true)
            still = isMounted(target)
        }

        val svc = restartService()

        return if (still) {
            UnlockOutcome(
                false, "撤销失败",
                "载荷仍挂在 $target 上，可能需要重启手机才能彻底恢复。",
                detail = "rc=${r.exitCode} ${(r.stderr + r.stdout).trim().take(200)}\n$cycleLine\n服务：$svc",
            )
        } else {
            UnlockOutcome(
                cycleOk,
                if (cycleOk) "已恢复原厂" else "挂载已撤，循环未恢复",
                "载荷已卸载，BAA 策略回到按循环档位降压。$cycleLine",
                detail = "服务：$svc\n备份保留在 $ORIGINAL 与 $CYCLE_BACKUP",
            )
        }
    }

    /** 重启 BAA-charger 并返回诊断信息 */
    private fun restartService(): String {
        RootShell.exec("setprop ctl.stop $SERVICE 2>&1")
        Thread.sleep(700)
        RootShell.exec("setprop ctl.start $SERVICE 2>&1")
        Thread.sleep(1500)
        val st = RootShell.exec("getprop init.svc.$SERVICE").stdout.trim()
        if (st.isBlank()) {
            // 这个 ROM 可能没有 BAA-charger，退回重启主 HAL（会让系统短暂重连 HAL）
            RootShell.exec("setprop ctl.restart batteryantiaging 2>&1")
            Thread.sleep(1200)
            val st2 = RootShell.exec("getprop init.svc.batteryantiaging").stdout.trim()
            return "BAA-charger 不存在，已重启 batteryantiaging（${st2.ifBlank { "?" }}）"
        }
        return "$SERVICE=${st.ifBlank { "?" }}"
    }

    /** 内核是否真的收到了新参数（有则说明下发成功） */
    fun kernelEvidence(): String {
        val r = RootShell.exec(
            "dmesg 2>/dev/null | grep -iE 'handle_baa_data|cal checksum|prebuildSpecBlobCache' | tail -6",
        )
        return (r.stdout + r.stderr).trim()
    }
}
