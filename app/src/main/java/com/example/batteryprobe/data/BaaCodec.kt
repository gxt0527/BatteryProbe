package com.example.batteryprobe.data

import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * 小米 BAA（Battery Anti-Aging）载荷的解码与档位解读。
 *
 * 格式（逆向自 libbaa_common.so，全机型通用、无签名、无验签）：
 *
 *     "BAA_ENC:" + base64( iv[16] || AES-128-CBC-PKCS7(json) )
 *
 * 密钥固定为 b"michargerbattery"。因为没有任何签名校验，HAL 只是解密后当 JSON 解析，
 * 所以理论上可以任意改值后重新加密回写 —— 但那正是 v1.0.0 崩溃的源头，v1.0.1 已废除。
 *
 * 策略结构（以 popsicle 为例）：
 *   BasedOnCC-VolDown / vendor_id_3 / CN-battery / cyclecount[4]
 *     每个元素是一档，含 jeita-term-para.{normal,FFC}[].vterm（满充截止电压 mV）
 *     以及 wire / wireless 的 {normal,FFC}[].step[].mV（CC-CV 分步台阶）
 *   档位由 cyclecount_index_map（min/max/idx）按循环次数映射。
 *
 * 「解除锁容」本身靠把循环次数写成 60（落到第 1 档）实现，见 [BaaUnlocker]。
 * 本类现在只做**只读**用途：解密配置、判断当前/原厂档位与电压，供界面展示。
 * 温度窗口（temp-min / temp-max）一个字都不动，配置文件也从不回写。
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
