package com.example.batteryprobe.root

import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Root 通道：通过 KernelSU / Magisk 的 su 以 uid=0 执行命令。
 *
 * 「解除电池锁容」必须走这条路：
 *   - 读 /odm 的配置要 root（shell 被 SELinux 拒绝）
 *   - 写 /sys/class/xm_power/fg_master/cyclecount 与 setprop ctl.* 要 root
 * 所以本应用不再保留 Shizuku(shell) 通道 —— shell 做不了这些事。
 */
object RootShell {

    data class ExecResult(
        val stdout: String,
        val stderr: String,
        val exitCode: Int,
    ) {
        val ok: Boolean get() = exitCode == 0
    }

    private val suCandidates = listOf("su", "/system/bin/su", "/system/xbin/su", "/debug_ramdisk/su")

    private const val TIMEOUT_SECONDS = 60L

    @Volatile
    var rootReady: Boolean = false
        private set

    fun invalidate() {
        rootReady = false
    }

    fun detect(): Boolean {
        // 只验证 uid=0 不够：KernelSU 未完全激活时会出现「su 进程能起、子命令却没真正跑」的
        // 假阳性，UI 会显示「Root 已就绪」但每个 cat 都读不到。这里顺带验证能读 /data/adb
        // （只有 root 域可读）——两项都过才算真的可用。
        val r = exec("id -u 2>/dev/null; [ -r /data/adb ] && echo __ROOT_OK__")
        val lines = r.stdout.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        val ok = r.exitCode == 0 && lines.firstOrNull() == "0" && lines.contains("__ROOT_OK__")
        rootReady = ok
        return ok
    }

    fun identity(): String {
        val id = exec("id -u").stdout.trim()
        val ctx = exec("id -Z 2>/dev/null").stdout.trim()
        return "uid=$id${if (ctx.isNotBlank()) " · $ctx" else ""}"
    }

    fun exec(command: String): ExecResult {
        var lastError = ""
        for (su in suCandidates) {
            try {
                return runOnce(su, command)
            } catch (e: java.io.IOException) {
                lastError = e.message ?: "IOException"
            } catch (t: Throwable) {
                return ExecResult("", t.message ?: "su 执行异常", -1)
            }
        }
        return ExecResult("", "找不到 su（$lastError）", -1)
    }

    private fun runOnce(su: String, command: String): ExecResult {
        val p = ProcessBuilder(su, "-c", command).start()
        try {
            p.outputStream.close()
        } catch (_: Throwable) {
        }

        // 必须并发消费 stdout/stderr：输出超过管道缓冲区（约 64KB）时，
        // 先 waitFor 再读会双向阻塞成死锁。这里读取的是 24KB 级配置，风险不高，
        // 但保持这个写法规避将来读大文件（如 128KB 的 BAA_config_final.json）时的坑。
        var out = ""
        var err = ""
        val t1 = thread(name = "su-out") { out = p.inputStream.bufferedReader().use { it.readText() } }
        val t2 = thread(name = "su-err") { err = p.errorStream.bufferedReader().use { it.readText() } }

        val done = p.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS)
        if (!done) {
            p.destroyForcibly()
            t1.join(500)
            t2.join(500)
            return ExecResult("", "su 等待授权超时（${TIMEOUT_SECONDS}s，请在 KernelSU 中授权本应用）", -124)
        }
        t1.join(3000)
        t2.join(3000)
        return ExecResult(out, err, p.exitValue())
    }

    // ---------------- 文件读写 ----------------

    /** 单引号包裹并转义内部单引号，避免路径/内容里的特殊字符被 shell 解释 */
    fun quote(s: String): String = "'" + s.replace("'", "'\\''") + "'"

    fun exists(path: String): Boolean =
        exec("[ -f ${quote(path)} ] && echo Y || echo N").stdout.trim() == "Y"

    /**
     * 读文件内容。
     * 用 base64 中转而不是直接 cat：BAA 载荷是「BAA_ENC: + base64」单行 ASCII，
     * 直接 cat 会被 shell 的换行/尾部空白处理破坏；base64 中转保证字节级一致。
     */
    fun readFileBase64(path: String): String {
        val r = exec("base64 ${quote(path)} 2>/dev/null | tr -d '\\n\\r'")
        if (!r.ok) return ""
        return r.stdout.trim()
    }

    /**
     * 写文本文件：截断 + 分段 printf 追加。
     *
     * 为什么分段：单条 sh -c 的参数受 ARG_MAX 限制，24KB 载荷直接拼进一条命令
     * 在部分 shell 上会 E2BIG。按 2000 字符切块，每块一条 printf。
     * 内容本身只有 base64 字符（A-Za-z0-9+/=）和前缀 "BAA_ENC:"，单引号包裹后无需额外转义。
     */
    fun writeTextFile(path: String, content: String): ExecResult {
        val q = quote(path)
        val sb = StringBuilder()
        sb.append(": > ").append(q).append(" || exit 1; ")
        content.chunked(2000).forEach { chunk ->
            sb.append("printf '%s' ").append(quote(chunk)).append(" >> ").append(q).append(" || exit 1; ")
        }
        return exec(sb.toString())
    }

    fun fileSize(path: String): Long =
        exec("stat -c %s ${quote(path)} 2>/dev/null").stdout.trim().toLongOrNull() ?: -1L

    fun sha256(path: String): String =
        exec("sha256sum ${quote(path)} 2>/dev/null").stdout.trim().substringBefore(' ')

    fun selinuxLabel(path: String): String =
        exec("stat -c %C ${quote(path)} 2>/dev/null").stdout.trim()
}
