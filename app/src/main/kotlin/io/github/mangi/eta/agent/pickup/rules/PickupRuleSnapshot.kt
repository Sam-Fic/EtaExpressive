// 取码规则回滚快照：Agent 工具每次写规则前保存一份「文本包 + 定位词包」。
// 设置页「恢复上次模型修改」读取它，覆盖当前两套规则。
// 快照只在工具层使用，不进 SimpleRuleRuntime；读写失败不影响主流程。

package io.github.mangi.eta.agent.pickup.rules

import android.content.Context
import android.util.Log
import org.json.JSONObject
import java.io.File

object PickupRuleSnapshot {
    private const val TAG = "PickupRuleSnapshot"
    private const val FILE_NAME = "agent_rules_prev.json"

    fun file(context: Context): File = File(context.filesDir, "rules/$FILE_NAME")

    fun exists(context: Context): Boolean = file(context).exists()

    fun write(
        context: Context,
        textPack: SimpleRulePack,
        wordPack: PickupWordRulePack,
    ): Boolean = runCatching {
        val target = file(context)
        target.parentFile?.mkdirs()
        val temp = File(target.parentFile, "$FILE_NAME.tmp")
        temp.writeText(
            JSONObject()
                .put("saved_at", System.currentTimeMillis())
                .put("text", textPack.toJson())
                .put("words", wordPack.toJson())
                .toString(2),
        )
        if (!temp.renameTo(target)) {
            target.writeText(temp.readText())
            temp.delete()
        }
        true
    }.getOrElse {
        Log.w(TAG, "规则快照写入失败", it)
        false
    }

    /** 读取快照；文件不存在或损坏时返回 null。 */
    fun read(context: Context): Pair<SimpleRulePack, PickupWordRulePack>? = runCatching {
        val json = JSONObject(file(context).readText())
        val text = SimpleRulePack.fromJson(json.getJSONObject("text"), validate = false)
        val words = PickupWordRulePack.fromJson(json.getJSONObject("words"))
        text to words
    }.getOrElse {
        Log.w(TAG, "规则快照读取失败", it)
        null
    }
}