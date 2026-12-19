/**
 * 本地黑胶：统一改写接口响应里的会员权益 / 装扮（皮肤）字段。
 *
 * 这里只依赖 org.json，方便在纯 JVM 单元测试里直接验证响应改写结果。
 * 传入的 JSONObject / JSONArray 会被就地修改。
 */
package com.raincat.dolby_beta.helper

import org.json.JSONArray
import org.json.JSONObject

object EntitlementPatcher {
    private const val ONE_YEAR_MS = 365L * 24 * 60 * 60 * 1000
    private const val BLACK_VIP_CODE = 100
    private const val MUSIC_PACKAGE_CODE = 220
    private const val SVIP_VIP_CODE = 300
    private const val VIP_LEVEL = 9

    /**
     * 快速关键词过滤。RN 装扮中心 /api/vipnewcenter/interest/skin/list 的皮肤字段
     * 并不全在旧版 ThemeInfo 的关键词集合里，因此这里必须覆盖皮肤列表实际使用的字段。
     */
    private val FAST_MARKERS = arrayOf(
        "\"authResult\"", "\"interestsVipType\"", "\"forVip\"", "\"redPlus\"", "\"redplus\"",
        "\"redVipLevel\"", "\"associator\"", "\"aeVipType\"", "\"animVipType\"",
        "\"periodLimitSkin\"", "\"isNewTheme\"", "\"previewImgs\"", "\"pointCost\"",
        "\"vipType\"", "\"blackVipType\"", "\"memberLogo\"",
        // 新版装扮中心（rn-skinlist）皮肤模型字段
        "\"skinList\"", "\"paid\"", "\"paidAlbum\"", "\"digitalAlbum\"", "\"skuId\"",
        "\"goodId\"", "\"rmbCost\"", "\"commonVip\"", "\"vipPrice\"", "\"thumbnail\"",
        "\"downloadUrl\"", "\"sku\"",
        "\"hasUsePermission\"", "\"pendantList\"", "\"available\"", "\"unavailableReason\"",
        "\"needUnlock\"", "\"onlineStatus\"", "\"unLock\"", "\"activityLockVo\"",
        // /api/vipauth/app/auth/query 等权益校验接口（装扮中心点击“立即使用”前会先查询 canUse）
        "\"canUse\"", "\"canUseType\"", "\"canNotUseReasonCode\"", "\"canNoUseReasonCode\"",
        "\"resourceId\"", "\"resourceType\"", "\"reasonCode\"", "\"canShow\"",
    )

    /** 会员 / 付费标记：无论原来是 true、1 还是 "true"，在装扮节点里都改为 false。 */
    private val THEME_BOOLEAN_FLAGS = listOf(
        "forVip", "paid", "paidAlbum", "digitalAlbum", "redPlus", "vip", "isVip", "isPaid",
    )

    private val EMBEDDED_JSON_KEYS = setOf("body", "data", "result", "themeInfo")

    /** 改写前的装扮类型标记，仅用于原生层持久化 prev_vip / prev_svip，JS 与 ThemeInfo 会忽略未知字段。 */
    const val META_ORIGINAL_FOR_VIP = "__dolby_meta_forVip"
    const val META_ORIGINAL_RED_PLUS = "__dolby_meta_redPlus"

    /**
     * 解析 JSON 字符串并改写。解析失败、没有任何改动时返回原字符串引用。
     */
    @JvmStatic
    @JvmOverloads
    fun patchJsonString(text: String, now: Long = System.currentTimeMillis()): String {
        if (!mightContainPatchableFields(text)) return text
        val trimmed = text.trimStart()
        if (trimmed.isEmpty()) return text
        return try {
            val root: Any = when (trimmed[0]) {
                '{' -> JSONObject(trimmed)
                '[' -> JSONArray(trimmed)
                else -> return text
            }
            if (patchTree(root, now)) root.toString() else text
        } catch (_: Throwable) {
            text
        }
    }

    @JvmStatic
    fun mightContainPatchableFields(text: String): Boolean {
        if (text.length < 2) return false
        for (marker in FAST_MARKERS) {
            if (text.contains(marker)) return true
        }
        return false
    }

    /**
     * 递归改写。兼容调用方传入 JSONObject 或 JSONArray。
     * 除了改写普通对象，还会展开 RN 原生桥响应里以字符串形式嵌套的 body / data / themeInfo。
     */
    @JvmStatic
    @JvmOverloads
    fun patchTree(node: Any?, now: Long = System.currentTimeMillis()): Boolean {
        var changed = false
        when (node) {
            is JSONObject -> {
                if (patchObjectFields(node, now)) changed = true

                val keys = node.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    val value = node.opt(key)
                    when (value) {
                        is JSONObject, is JSONArray -> {
                            if (patchTree(value, now)) changed = true
                        }
                        is String -> {
                            if (key in EMBEDDED_JSON_KEYS && looksLikeJsonContainer(value)) {
                                val patched = patchJsonString(value, now)
                                if (patched !== value && patched != value) {
                                    node.put(key, patched)
                                    changed = true
                                }
                            }
                        }
                    }
                }
            }
            is JSONArray -> {
                for (i in 0 until node.length()) {
                    val value = node.opt(i)
                    if (value is JSONObject || value is JSONArray) {
                        if (patchTree(value, now)) changed = true
                    }
                }
            }
        }
        return changed
    }

    /** 当前节点是否是皮肤 / 主题 / 会员权益对象。 */
    @JvmStatic
    fun isThemeNode(node: JSONObject): Boolean {
        if (node.has("forVip") || node.has("redPlus") || node.has("periodLimitSkin")
            || node.has("isNewTheme") || node.has("vipPrice")
        ) {
            return true
        }
        if (node.has("paidAlbum") && (node.has("digitalAlbumId") || node.has("fileSize"))) return true
        if (node.has("skuId") && hasThemeMedia(node)) return true
        val priced = node.has("paid") || node.has("digitalAlbum") || node.has("price")
            || node.has("rmbCost") || node.has("pointCost")
        return priced && hasThemeMedia(node)
    }

    private fun hasThemeMedia(node: JSONObject): Boolean =
        node.has("downloadUrl") || node.has("thumbnail") || node.has("previewImgs")
            || node.has("previewImgsV2") || node.has("fileSize")

    private fun looksLikeJsonContainer(value: String): Boolean {
        if (value.length < 2) return false
        val first = value.firstOrNull { !it.isWhitespace() } ?: return false
        val last = value.lastOrNull { !it.isWhitespace() } ?: return false
        return (first == '{' && last == '}') || (first == '[' && last == ']')
    }

    private fun patchObjectFields(node: JSONObject, now: Long): Boolean {
        var changed = false

        // ========== 用户黑胶 / SVIP / 音乐包权益 ==========
        val auth = node.optJSONObject("authResult")
        if (auth != null) {
            changed = putTrueIfNeeded(auth, "canUse", changed)
            if (auth.optInt("canUseType", 0) != 0) { auth.put("canUseType", 0); changed = true }
            if (auth.optInt("canNoUseReasonCode", 0) != 0) { auth.put("canNoUseReasonCode", 0); changed = true }
            if (!auth.optBoolean("canShow", true)) { auth.put("canShow", true); changed = true }
            if (auth.optInt("canNotShowReasonCode", 0) != 0) { auth.put("canNotShowReasonCode", 0); changed = true }
        }
        if (node.has("interestsVipType") && node.optInt("interestsVipType", -1) != 15) {
            node.put("interestsVipType", 15); changed = true
        }
        val expire = now + ONE_YEAR_MS
        val redPlus = node.optJSONObject("redplus")
            ?: if (node.has("redplus")) JSONObject().also { node.put("redplus", it) } else null
        if (redPlus != null) {
            if (redPlus.optInt("vipCode", 0) != SVIP_VIP_CODE) { redPlus.put("vipCode", SVIP_VIP_CODE); changed = true }
            if (redPlus.optLong("expireTime", 0L) <= now) { redPlus.put("expireTime", expire); changed = true }
            if (redPlus.optInt("vipLevel", 0) != VIP_LEVEL) { redPlus.put("vipLevel", VIP_LEVEL); changed = true }
            for (key in listOf("isSign", "isSignIap", "isSignDeduct", "isSignIapDeduct")) {
                if (redPlus.has(key) && !redPlus.optBoolean(key, false)) { redPlus.put(key, true); changed = true }
            }
        }
        val associator = node.optJSONObject("associator")
            ?: if (node.has("associator")) JSONObject().also { node.put("associator", it) } else null
        if (associator != null) {
            if (associator.optInt("vipCode", 0) != BLACK_VIP_CODE) { associator.put("vipCode", BLACK_VIP_CODE); changed = true }
            if (associator.optLong("expireTime", 0L) <= now) { associator.put("expireTime", expire); changed = true }
            for (key in listOf("isSign", "isSignIap")) {
                if (associator.has(key) && !associator.optBoolean(key, false)) { associator.put(key, true); changed = true }
            }
        }
        if (node.has("redVipLevel") && node.optInt("redVipLevel", 0) != VIP_LEVEL) { node.put("redVipLevel", VIP_LEVEL); changed = true }
        if (node.has("redVipAnnualCount") && node.optInt("redVipAnnualCount", 0) != 1) { node.put("redVipAnnualCount", 1); changed = true }
        if (node.has("blackVipType") && node.optInt("blackVipType", 0) != BLACK_VIP_CODE) { node.put("blackVipType", BLACK_VIP_CODE); changed = true }
        if (node.has("musicPackageType") && node.optInt("musicPackageType", 0) != MUSIC_PACKAGE_CODE) { node.put("musicPackageType", MUSIC_PACKAGE_CODE); changed = true }
        if (node.has("vipType")) {
            val raw = node.opt("vipType")
            if (raw is String && raw != "svip") { node.put("vipType", "svip"); changed = true }
            // UNM-portable 0.29.0 local SVIP: profile.vipType=100（普通本地 VIP 为 11）。
            if (raw is Number && raw.toInt() != 100) { node.put("vipType", 100); changed = true }
        }
        // 移植 UNM-portable ENABLE_LOCAL_VIP=svip：会员信息 data 必须带 userId；
        // 同时创建缺失的音乐包/黑胶/SVIP/专辑会员对象，不能只修已有字段。
        if (node.has("userId") && (node.has("redVipLevel") || node.has("musicPackage")
                || node.has("associator") || node.has("redplus") || node.has("albumVip"))) {
            fun ensureVipObject(key: String, code: Int, level: Int): JSONObject {
                val obj = node.optJSONObject(key) ?: JSONObject().also { node.put(key, it) }
                if (obj.optInt("vipCode", -1) != code) { obj.put("vipCode", code); changed = true }
                if (obj.optInt("vipLevel", -1) != level) { obj.put("vipLevel", level); changed = true }
                if (obj.optLong("expireTime", 0L) <= now) { obj.put("expireTime", expire); changed = true }
                if (!obj.has("iconUrl")) obj.put("iconUrl", JSONObject.NULL)
                if (!obj.has("dynamicIconUrl")) obj.put("dynamicIconUrl", JSONObject.NULL)
                return obj
            }
            if (node.optInt("redVipLevel", 0) != 7) { node.put("redVipLevel", 7); changed = true }
            if (node.optInt("redVipAnnualCount", 0) != 1) { node.put("redVipAnnualCount", 1); changed = true }
            ensureVipObject("associator", 100, 7)
            ensureVipObject("redplus", 300, 7)
            ensureVipObject("musicPackage", 230, 7)
            ensureVipObject("albumVip", 400, 0)
        }
        if (node.has("canUse") && (node.has("resourceId") || node.has("resourceType")
                || node.has("resourceIdList") || node.has("resourceTypeList")
                || node.has("canUseType") || node.has("canNoUseReasonCode") || node.has("canNotUseReasonCode")
                || node.has("reasonCode"))
        ) {
            changed = putTrueIfNeeded(node, "canUse", changed)
            if (node.optInt("canUseType", 0) != 0) { node.put("canUseType", 0); changed = true }
            if (node.optInt("canNoUseReasonCode", 0) != 0) { node.put("canNoUseReasonCode", 0); changed = true }
            if (node.optInt("canNotUseReasonCode", 0) != 0) { node.put("canNotUseReasonCode", 0); changed = true }
        }

        // ========== 装扮 / 皮肤（ThemeInfoResponse、rn-skinlist 列表项等） ==========
        if (isThemeNode(node)) {
            // 首次改写时记录原始会员类型；后续重复改写保留首次记录，不能把已清零的值当成原始值。
            if (!node.has(META_ORIGINAL_FOR_VIP)) {
                node.put(META_ORIGINAL_FOR_VIP, isTruthyFlag(node.opt("forVip")))
            }
            if (!node.has(META_ORIGINAL_RED_PLUS)) {
                node.put(META_ORIGINAL_RED_PLUS, isTruthyFlag(node.opt("redPlus")))
            }
            for (key in THEME_BOOLEAN_FLAGS) {
                if (node.has(key) && isTruthyFlag(node.opt(key))) {
                    node.put(key, false); changed = true
                }
            }
            // 周期限定皮肤：移除限定窗口，避免客户端按过期时间视为不可用
            if (node.has("periodLimitSkin") && !node.isNull("periodLimitSkin")) {
                node.remove("periodLimitSkin"); changed = true
            }
            for (key in listOf("pointCost", "commonVip")) {
                if (!node.has(key)) continue
                val numeric = asLong(node.opt(key))
                if (numeric != null && numeric != 0L) { node.put(key, 0); changed = true }
            }
            for (key in listOf("skuId", "goodId")) {
                if (!node.has(key)) continue
                val numeric = asLong(node.opt(key))
                if (numeric == null || numeric == 0L) continue
                val raw = node.opt(key)
                if (raw is String) node.put(key, "0") else node.put(key, 0L)
                changed = true
            }
            for (key in listOf("price", "rmbCost")) {
                if (!node.has(key) || node.isNull(key)) continue
                val raw = node.opt(key)
                if (raw is Number) {
                    if (raw.toDouble() != 0.0) { node.put(key, 0); changed = true }
                } else if (node.optString(key, "") != "0") {
                    node.put(key, "0"); changed = true
                }
            }
            if (node.has("vipPrice") && !node.isNull("vipPrice")) {
                val raw = node.opt("vipPrice")
                if (raw !is String || raw.isNotEmpty()) {
                    // JS convertButtonText 只在 forVip/redPlus 为 true 时读取 vipPrice；
                    // 这里同时清空，避免其它入口仅凭价格文案显示“开通立享”。
                    node.put("vipPrice", ""); changed = true
                }
            }
        }

        // 音效 / 动效会员类型
        for (key in listOf("aeVipType", "animVipType")) {
            if (node.has(key) && node.optInt(key, 0) != 0) { node.put(key, 0); changed = true }
        }
        // 移植 UNM unblockSoundEffects：装扮/音效/动效条目的 type=1 表示本地已解锁。
        if (node.has("type") && (node.has("aeVipType") || node.has("animVipType")
                || node.has("materialId") || node.has("materialName"))) {
            if (node.opt("type") != 1) { node.put("type", 1); changed = true }
        }

        // ========== 头像挂件（/eapi/pendant 系列，9.5.0 实测字段） ==========
        if (node.has("hasUsePermission") || node.has("hasGiftUnlockPermission") || node.has("hasTiralPermission")) {
            for (key in listOf("hasUsePermission", "hasActivityPermission", "hasGiftUnlockPermission",
                    "hasTiralPermission", "canShow", "activityUnlock", "trial")) {
                if (node.has(key) && !node.optBoolean(key, false)) { node.put(key, true); changed = true }
            }
            if (node.has("vipTypeNotMatch") && node.optBoolean("vipTypeNotMatch", false)) {
                node.put("vipTypeNotMatch", false); changed = true
            }
            if (node.has("disableBtnText") && !node.isNull("disableBtnText")) {
                node.put("disableBtnText", JSONObject.NULL); changed = true
            }
        }

        // ========== 播放器样式可用性（9.5.0 实测 available/unavailableReason=only_svip/only_vip） ==========
        if (node.has("available") && node.has("unavailableReason")
                && (node.has("vipStatus") || node.has("diyCheckInfoList") || node.has("actionUrl"))) {
            if (!node.optBoolean("available", false)) { node.put("available", true); changed = true }
            if (!node.isNull("unavailableReason")) { node.put("unavailableReason", JSONObject.NULL); changed = true }
            if (!node.isNull("actionUrl")) { node.put("actionUrl", JSONObject.NULL); changed = true }
        }
        // 播放器样式列表条目：会员样式 needUnlock=true。清掉后宿主才允许直接切换。
        if (node.has("needUnlock") && (node.has("onlineStatus") || node.has("packageId") || node.has("groupKey"))) {
            if (node.optBoolean("needUnlock", false)) { node.put("needUnlock", false); changed = true }
            if (node.has("canUse") && !node.optBoolean("canUse", false)) { node.put("canUse", true); changed = true }
            if (node.has("entityUnlockEnabled") && node.optBoolean("entityUnlockEnabled", false)) {
                node.put("entityUnlockEnabled", false); changed = true
            }
        }
        // 个人主页动效条目：unLock=false / activityLockVo 非空时显示锁定或活动解锁。
        if (node.has("unLock") && (node.has("packageId") || node.has("packageVersion") || node.has("tagCode"))) {
            if (!node.optBoolean("unLock", true)) { node.put("unLock", true); changed = true }
            if (node.has("limitFree") && !node.optBoolean("limitFree", false)) { node.put("limitFree", true); changed = true }
            if (node.has("activityLockVo") && !node.isNull("activityLockVo")) {
                node.put("activityLockVo", JSONObject.NULL); changed = true
            }
        }
        return changed
    }

    private fun putTrueIfNeeded(node: JSONObject, key: String, changed: Boolean): Boolean {
        if (node.has(key) && !node.optBoolean(key, false)) { node.put(key, true); return true }
        return changed
    }

    private fun isTruthyFlag(value: Any?): Boolean = when (value) {
        is Boolean -> value
        is Number -> value.toInt() != 0
        is String -> value.equals("true", ignoreCase = true) || value == "1"
        else -> false
    }

    private fun asLong(value: Any?): Long? = when (value) {
        is Number -> value.toLong()
        is String -> value.trim().toLongOrNull() ?: value.trim().toDoubleOrNull()?.toLong()
        else -> null
    }
}
