package cn.spw.kugou.lite.sidecar

import cn.spw.kugou.lite.diag.Diag

/**
 * 酷狗账号听歌偏好设置（/user/preference、/user/preference/update）。
 *
 * 读取与更新账号云端推荐偏好（推荐模式、语种、风格等），直接影响每日推荐与私人 FM 的口味。
 */
object UserPreferenceApi {

    private const val TAG = "user_preference"

    data class PreferenceData(
        val mode: String = "",
        val gender: String = "",
        val age: String = "",
        val lang: String = "",
        val style: String = "",
        val songLang: String = "",
        val rawSummary: Map<String, String> = emptyMap(),
    )

    fun fetch(): PreferenceData? {
        if (!AuthStore.isLoggedIn) {
            KugouApi.markNeedsLogin()
            return null
        }
        val root = KugouApi.getRaw("/user/preference") ?: return null
        val obj = JsonLite.asObject(root) ?: return null
        val dataObj = JsonLite.asObject(obj["data"]) ?: obj
        val summary = LinkedHashMap<String, String>()
        for ((k, v) in dataObj) {
            val s = JsonLite.asString(v)?.trim().orEmpty()
            if (s.isNotEmpty()) summary[k] = s
        }
        return PreferenceData(
            mode = summary["mode"].orEmpty(),
            gender = summary["gender"].orEmpty(),
            age = summary["age"].orEmpty(),
            lang = summary["lang"].orEmpty(),
            style = summary["style"].orEmpty(),
            songLang = summary["song_lang"].orEmpty(),
            rawSummary = summary,
        )
    }

    fun update(fields: Map<String, String>): Pair<Boolean, String> {
        if (!AuthStore.isLoggedIn) {
            KugouApi.markNeedsLogin()
            return false to "请先登录酷狗账号"
        }
        val resp = KugouApi.postJsonAllowBizError("/user/preference/update", fields)
            ?: return false to (KugouApi.lastError ?: "网络异常，请稍后重试")
        val obj = JsonLite.asObject(resp.body)
        val status = intOrNull(obj?.get("status")) ?: -1
        val errCode = intOrNull(obj?.get("error_code"))
            ?: intOrNull(obj?.get("errcode"))
            ?: intOrNull(obj?.get("err_code"))
            ?: 0
        val ok = (status == 1 || resp.httpStatus in 200..299) && errCode == 0
        val msg = JsonLite.asString(obj?.get("error_msg"))
            ?: JsonLite.asString(obj?.get("errmsg"))
            ?: if (ok) "听歌偏好已同步到酷狗账号" else "保存失败（错误码 $errCode）"
        Diag.info(TAG, "更新听歌偏好：ok=$ok code=$errCode")
        return ok to msg
    }

    private fun intOrNull(v: Any?): Int? = if (v == null) null else JsonLite.asInt(v, Int.MIN_VALUE).takeIf { it != Int.MIN_VALUE }
}
