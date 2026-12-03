package com.example.batteryprobe.data

import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * 小米 BAA（Battery Anti-Aging）载荷的编解码与改值。
 *
 * 格式（逆向自 libbaa_common.so，全机型通用、无签名、无验签）：
 *
 *     "BAA_ENC:" + base64( iv[16] || AES-128-CBC-PKCS7(json) )
 *
 * 密钥固定为 b"michargerbattery"。因为没有任何签名校验，HAL 只是解密后当 JSON 解析，
 * 所以可以任意改值后重新加密回写。
 *
 * 策略结构（以 popsicle 为例）：
 *   BasedOnCC-VolDown / vendor_id_3 / CN-battery / cyclecount[4]
 *     每个元素是一档，含 jeita-term-para.{normal,FFC}[].vterm（满充截止电压 mV）
 *     以及 wire / wireless 的 {normal,FFC}[].step[].mV（CC-CV 分步台阶）
 *   档位由 cyclecount_index_map（min/max/idx）按循环次数映射。
 *
 * 「解除锁容」= 把 c1/c2/c3 的 vterm 与台阶统一抬到 c0 的水平，只升不降。
 * 温度窗口（temp-min / temp-max）一个字都不动。
 */
object BaaCodec {

    private const val MAGIC = "BAA_ENC:"
    private val KEY = "michargerbattery".toByteArray(Charsets.US_ASCII)

    fun isEncrypted(text: String): Boolean = text.trimStart().startsWith(MAGIC)

    /** 解密；非加密格式原样返回（部分 ROM 的 common 配置是明文） */
    fun decrypt(text: String): String {
        val t = text.trim()
        if (!isEncrypted(t)) return t
        val body = Base64.decode(t.substring(t.indexOf(MAGIC) + MAGIC.length).trim(), Base64.DEFAULT)
        require(body.size > 17) { "载荷长度异常（${body.size} 字节）" }
        val iv = body.copyOfRange(0, 16)
        val ct = body.copyOfRange(16, body.size)
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(KEY, "AES"), IvParameterSpec(iv))
        return String(cipher.doFinal(ct), Charsets.UTF_8)
    }

    /** 加密；每次用随机 IV，所以同样的明文每次密文都不同（这是正常的） */
    fun encrypt(plain: String): String {
        val iv = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(KEY, "AES"), IvParameterSpec(iv))
        val ct = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        return MAGIC + Base64.encodeToString(iv + ct, Base64.NO_WRAP)
    }

    // ---------------- 结构遍历 ----------------

    /** 递归收集所有名为 cyclecount 的数组（不同 ROM 层级深度不同，不能写死路径） */
    private fun collectCycleArrays(node: Any?, out: MutableList<JSONArray>) {
        when (node) {
            is JSONObject -> {
                val it = node.keys()
                val keys = ArrayList<String>()
                while (it.hasNext()) keys.add(it.next())
                for (k in keys) {
                    val v = node.opt(k)
                    if (k == "cyclecount" && v is JSONArray) out.add(v)
                    else collectCycleArrays(v, out)
                }
            }

            is JSONArray -> {
                for (i in 0 until node.length()) collectCycleArrays(node.opt(i), out)
            }
        }
    }

    /** 拉平结果，用于向用户报告改了多少、提升多少 */
    data class FlattenReport(
        val vtermChanges: Int = 0,
        val stepChanges: Int = 0,
        val slotCount: Int = 0,
    ) {
        val total: Int get() = vtermChanges + stepChanges
    }

    /**
     * 把所有非首档的截止电压与充电台阶抬到首档（c0）水平。
     *
     * 只升不降：目标值取 max(本档现值, c0 值)。这样即使某个 ROM 的 c0 反而更低
     * （少见，但存在），也不会把电压压下去。
     */
    fun flattenAllSlots(root: JSONObject): FlattenReport {
        val arrays = mutableListOf<JSONArray>()
        collectCycleArrays(root, arrays)
        var vterm = 0
        var step = 0
        var slots = 0

        for (arr in arrays) {
            if (arr.length() < 2) continue
            val base = arr.optJSONObject(0) ?: continue
            slots = maxOf(slots, arr.length())

            // jeita-term-para：决定最终截止电压（CV 阶段目标）
            val baseJeita = base.optJSONObject("jeita-term-para")
            for (i in 1 until arr.length()) {
                val slot = arr.optJSONObject(i) ?: continue
                val jeita = slot.optJSONObject("jeita-term-para") ?: continue
                for (kind in arrayOf("normal", "FFC")) {
                    vterm += liftVterm(baseJeita?.optJSONArray(kind), jeita.optJSONArray(kind))
                }
                // wire / wireless：CC-CV 分步台阶，两个都要抬，否则实际充电会卡在低台阶
                for (channel in arrayOf("wire", "wireless")) {
                    step += liftSteps(base.optJSONObject(channel), slot.optJSONObject(channel))
                }
            }
        }
        return FlattenReport(vterm, step, slots)
    }

    /** 按索引对齐抬 vterm；只改 vterm 字段，元素内其它键（temp-min/temp-max）原样保留 */
    private fun liftVterm(baseArr: JSONArray?, targetArr: JSONArray?): Int {
        if (baseArr == null || targetArr == null) return 0
        var n = 0
        for (i in 0 until minOf(baseArr.length(), targetArr.length())) {
            val b = baseArr.optJSONObject(i)?.optInt("vterm", -1) ?: continue
            val t = targetArr.optJSONObject(i) ?: continue
            val old = t.optInt("vterm", -1)
            if (b > 0 && old >= 0 && b > old) {
                t.put("vterm", b)
                n++
            }
        }
        return n
    }

    /** 按索引对齐抬 step[].mV */
    private fun liftSteps(baseCh: JSONObject?, targetCh: JSONObject?): Int {
        if (baseCh == null || targetCh == null) return 0
        var n = 0
        for (kind in arrayOf("normal", "FFC")) {
            val bArr = baseCh.optJSONArray(kind) ?: continue
            val tArr = targetCh.optJSONArray(kind) ?: continue
            for (k in 0 until minOf(bArr.length(), tArr.length())) {
                val bStep = bArr.optJSONObject(k)?.optJSONArray("step") ?: continue
                val tStep = tArr.optJSONObject(k)?.optJSONArray("step") ?: continue
                for (m in 0 until minOf(bStep.length(), tStep.length())) {
                    val bv = bStep.optJSONObject(m)?.optInt("mV", -1) ?: -1
                    val tObj = tStep.optJSONObject(m) ?: continue
                    val ov = tObj.optInt("mV", -1)
                    if (bv > 0 && ov >= 0 && bv > ov) {
                        tObj.put("mV", bv)
                        n++
                    }
                }
            }
        }
        return n
    }

    // ---------------- 档位与电压信息 ----------------

    data class SlotInfo(
        val slotCount: Int,
        val slotIndex: Int,        // 1-based
        val slotRange: String,
        val factoryVterm: Int,
        val unlockedVterm: Int,
        val tempRange: String,
    )

    /** 从策略里取出「当前循环次数在哪个档、该档多少电压、解锁后多少电压」 */
    fun describe(root: JSONObject, cycleCount: Int?): SlotInfo? {
        val arrays = mutableListOf<JSONArray>()
        collectCycleArrays(root, arrays)
        val arr = arrays.firstOrNull { it.length() >= 1 } ?: return null

        val slots = arr.length()
        val baseVterm = topVterm(arr.optJSONObject(0)) ?: return null

        // 档位映射：找 cyclecount_index_map，按 min<=cycle<=max 定位
        var idx = 1
        var range = "1-∞"
        val map = findIndexMap(root)
        if (map != null && cycleCount != null) {
            for (i in 0 until map.length()) {
                val e = map.optJSONObject(i) ?: continue
                val min = e.optInt("min", 0)
                val max = e.optInt("max", Int.MAX_VALUE)
                if (cycleCount in min..max) {
                    idx = e.optInt("idx", idx)
                    range = if (max == Int.MAX_VALUE) "$min+" else "$min-$max"
                    break
                }
            }
        }
        val slotObj = arr.optJSONObject((idx - 1).coerceIn(0, slots - 1))
        val factory = topVterm(slotObj) ?: baseVterm

        return SlotInfo(
            slotCount = slots,
            slotIndex = idx,
            slotRange = range,
            factoryVterm = factory,
            unlockedVterm = baseVterm,
            tempRange = tempRange(slotObj ?: arr.optJSONObject(0)),
        )
    }

    /** 某一档 normal 路径上的最高截止电压 */
    private fun topVterm(slot: JSONObject?): Int? {
        val normal = slot?.optJSONObject("jeita-term-para")?.optJSONArray("normal") ?: return null
        var max = -1
        for (i in 0 until normal.length()) {
            val v = normal.optJSONObject(i)?.optInt("vterm", -1) ?: -1
            if (v > max) max = v
        }
        return if (max > 0) max else null
    }

    private fun tempRange(slot: JSONObject?): String {
        val normal = slot?.optJSONObject("jeita-term-para")?.optJSONArray("normal") ?: return ""
        var lo = Int.MAX_VALUE
        var hi = Int.MIN_VALUE
        for (i in 0 until normal.length()) {
            val e = normal.optJSONObject(i) ?: continue
            val a = e.optInt("temp-min", Int.MAX_VALUE)
            val b = e.optInt("temp-max", Int.MIN_VALUE)
            if (a < lo) lo = a
            if (b > hi) hi = b
        }
        return if (lo != Int.MAX_VALUE && hi != Int.MIN_VALUE) "$lo~$hi℃" else ""
    }

    private fun findIndexMap(node: Any?): JSONArray? {
        when (node) {
            is JSONObject -> {
                val v = node.opt("cyclecount_index_map")
                if (v is JSONArray && v.length() > 0) return v
                val it = node.keys()
                val keys = ArrayList<String>()
                while (it.hasNext()) keys.add(it.next())
                for (k in keys) findIndexMap(node.opt(k))?.let { return it }
            }

            is JSONArray -> {
                for (i in 0 until node.length()) findIndexMap(node.opt(i))?.let { return it }
            }
        }
        return null
    }
}
