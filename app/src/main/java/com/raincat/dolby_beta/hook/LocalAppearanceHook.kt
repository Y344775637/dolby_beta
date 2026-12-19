/**
 * 本地美化 Hook：
 * 1. 本地黑胶：解析账号会员信息时只给当前登录用户注入黑胶 VIP / 音乐包 / 黑胶 SVIP 字段，
 *    同时补齐本地主题、音质与播放权限判断；字段注入可覆盖调用方直接读取字段的情况。
 * 2. 无版权歌曲不变灰：同时兼容旧列表（MusicInfo.hasCopyRight）和新 SongCell（Extra.noCopyRight）。
 */
package com.raincat.dolby_beta.hook

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import com.raincat.dolby_beta.helper.ClassHelper
import com.raincat.dolby_beta.helper.EntitlementPatcher
import com.raincat.dolby_beta.helper.RuntimeDiagnostics
import com.raincat.dolby_beta.helper.SettingHelper
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import org.json.JSONArray
import org.json.JSONObject
import java.lang.reflect.Field
import java.util.HashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

class LocalAppearanceHook(
    private val module: XposedModule,
    private val context: Context,
    private val stage: String = "attachBaseContext",
) {
    companion object {
        private val registered = ConcurrentHashMap<String, Boolean>()
        private const val HOST_PREFS = "com.netease.cloudmusic.preferences"
        private const val USER_ID_KEY = "userId"
        private const val ONE_YEAR_MS = 365L * 24 * 60 * 60 * 1000
        private const val BLACK_VIP_CODE = 100
        private const val MUSIC_PACKAGE_CODE = 220
        private const val SVIP_VIP_CODE = 300
        private const val VIP_LEVEL = 9
        /** 网易云 9.5.0 的最高音质：vivid（5999000）。 */
        private const val MAX_AUDIO_QUALITY = 5999000
        /** HI_RES | DOLBY_PLAY | DOLBY_DOWNLOAD | JY_MASTER_PLAY | JY_EFFECT_PLAY | IMMERSIVE | HIGH_QUALITY_DOWNLOAD | VIVID */
        private const val QUALITY_FLAG_MASK = 0x37D000
        /** NO_COPRYRIGHT | EXPIRING_COPYRIGHT | PRE_SELL | AUDITION */
        private const val NO_COPYRIGHT_FLAG_MASK = 0x780
        private val cachePatchRunning = AtomicBoolean(false)
        private val cachePatchDone = AtomicBoolean(false)
        private val capturedMusicInfos = ConcurrentHashMap<Long, Any>()
        /** 最近命中的 RN 接口，供诊断页一次看全 */
        private val recentRnUrls = java.util.ArrayDeque<String>()
        /** themeId -> 原始会员类型位图：bit0 forVip，bit1 redPlus；用于重启后恢复付费主题。 */
        private val themeOriginalVipFlags = ConcurrentHashMap<Int, Int>()
        /** 宿主主动切换主题的短暂放行窗口；启动时的自动回退不在窗口内。 */
        @Volatile private var themeSwitchGuardUntil = 0L
    }

    private val boolType: Class<*> = Boolean::class.javaPrimitiveType!!
    private val intType: Class<*> = Int::class.javaPrimitiveType!!
    private val longType: Class<*> = Long::class.javaPrimitiveType!!
    @Volatile private var userIdField: Field? = null
    @Volatile private var svipRedPlusCache: Any? = null

    init {
        hookNoCopyright()
        hookLocalBlackVip()
        hookAudioEffectKeep()
    }

    /**
     * 音效持久化：宿主 ln0.b.O(AudioEffectJsonPackage) 会把手动选择的音效/均衡器重置为默认。
     * 本地黑胶下该重置不是用户操作，Hook 执行前后备份并恢复 audio_effect 偏好中的全部键。
     */
    private fun hookAudioEffectKeep() {
        val audioEffectClass = ClassHelper.findClassIfExists(
            "com.netease.cloudmusic.module.player.audioeffect.core.meta.AudioEffectJsonPackage",
            context.classLoader
        )
        if (audioEffectClass == null) {
            RuntimeDiagnostics.note("ae.keep.reset", "class-missing", stage)
            return
        }
        hookRaw("ln0.b", "O", arrayOf<Class<*>>(audioEffectClass), null, "ae.keep.reset") { chain ->
            val enabled = SettingHelper.getInstance().isEnable(SettingHelper.black_key)
            RuntimeDiagnostics.hit("ae.keep.reset", enabled)
            if (!enabled) return@hookRaw chain.proceed()
            val prefs = runCatching {
                Class.forName("ln0.b", false, context.classLoader).getMethod("y").invoke(null)
                    as? android.content.SharedPreferences
            }.getOrNull()
            val before: Map<String, *> = prefs?.all?.toMap() ?: emptyMap<String, Any>()
            val result = chain.proceed()
            if (prefs != null && before.isNotEmpty()) {
                val editor = prefs.edit()
                for ((key, value) in before) {
                    when (value) {
                        is Boolean -> editor.putBoolean(key, value)
                        is Int -> editor.putInt(key, value)
                        is Long -> editor.putLong(key, value)
                        is Float -> editor.putFloat(key, value)
                        is String -> editor.putString(key, value)
                        is Set<*> -> {
                            @Suppress("UNCHECKED_CAST")
                            editor.putStringSet(key, value as Set<String>)
                        }
                    }
                }
                editor.apply()
                RuntimeDiagnostics.note("ae.keep.restored", "keys=${before.size}", "restored=true")
            }
            result
        }
    }

    // ==================== 无版权歌曲不变灰 ====================

    private fun hookNoCopyright() {
        val key = SettingHelper.beauty_gray_key
        // 旧版歌曲列表与播放数据使用的判断
        hook("com.netease.cloudmusic.meta.MusicInfo", "hasCopyRight", emptyArray(),
            boolType, key) { _ -> true }
        hook("com.netease.cloudmusic.meta.virtual.SongPrivilege", "hasCopyRight", emptyArray(),
            boolType, key) { _ -> true }
        hook("com.netease.cloudmusic.meta.virtual.SongPrivilege", "canSub", emptyArray(),
            boolType, key) { _ -> true }
        hook("com.netease.cloudmusic.meta.MusicInfo", "canSub", emptyArray(),
            boolType, key) { _ -> true }
        hook("com.netease.cloudmusic.meta.ResourceConfig", "getStarHide", emptyArray(),
            boolType, key) { _ -> false }
        hook("com.netease.cloudmusic.meta.virtual.SimpleMusicInfo", "getCanCopyRight", emptyArray(),
            intType, key) { _ -> 1 }

        // 新版 SongCell 单元格：构建 Extra 时会写入 noCopyRight
        hook("com.netease.cloudmusic.music.base.ui.cell.dsl.Extra", "isNoCopyRight", emptyArray(),
            boolType, key) { _ -> false }
        hookExtraNoCopyRightSetter()

        // 搜索结果页的 noCopyRight 来自 SearchResultExtInfo（服务端返回字段），
        // 不走 MusicInfo.hasCopyRight，需要单独处理。
        hook("com.netease.cloudmusic.music.biz.search.meta.SearchResultExtInfo", "getNoCopyRight",
            emptyArray(), boolType, key) { _ -> false }
        hook("com.netease.cloudmusic.music.biz.search.complex.base.baseresource.SongResource",
            "noCopyRight", emptyArray(), boolType, key) { _ -> false }

        // 播放历史/播放列表：标题颜色由 PlayerListItemViewHolder.r1 的最后一个布尔参数
        // 和 x5.b() 共同决定，除了 canCopyRight 外还会检查本地文件状态，单改 canCopyRight 不够。
        hookForceNormalListEntry(
            "com.netease.cloudmusic.module.playerlisthistory.PlayerListItemViewHolder",
            "PlayerListItemViewHolder.r1"
        )
        hookForceNormalListEntry(
            "com.netease.cloudmusic.module.playerlisthistory.PlayerListItemOneLineViewHolder",
            "PlayerListItemOneLineViewHolder.r1"
        )
        hook(
            "com.netease.cloudmusic.module.playerlisthistory.x5", "b",
            arrayOf(boolType, boolType, boolType, boolType, boolType), boolType, key
        ) { _ -> true }

        // 收藏到歌单：HC.f(MusicInfo) 为 true 时会进入“无版权替换歌曲”流程，
        // 导致原始无版权歌曲无法直接加入歌单。开启不变灰后绕过该流程。
        val musicInfoClass = ClassHelper.findClassIfExists(
            "com.netease.cloudmusic.meta.MusicInfo", context.classLoader
        )
        if (musicInfoClass != null) {
            hook("com.netease.cloudmusic.utils.hc", "f", arrayOf(musicInfoClass), boolType, key) { _ -> false }
            hook("com.netease.cloudmusic.utils.hc", "L", arrayOf(musicInfoClass), boolType, key) { _ -> false }
        } else {
            RuntimeDiagnostics.note("hc.f", "class-missing", stage)
        }

        // RN 的网络封装走 jsbridge 的 net.nativeRequest(o$c) / net.apiRequest(o$e)，
        // 成功回调分别是 Runnable(q) / Runnable(w)，在回调执行前改写响应字符串。
        hookApiRequestResponse()
        hookNativeRequestResponse()
        hookAddTracksResult()
        hookCheckToken()
        scheduleCachedTrackPrivilegePatch()
        hook("com.netease.cloudmusic.meta.virtual.SongPrivilege", "getOfflinestatus",
            emptyArray(), intType, key) { _ -> 0 }
        hookNativePrivilegeSanitizers()
        hookDbPrivilegeSanitizers()
        hookCaptureAddMusicInfo()
        hookPlayerCacheEntity()
        hookRnApiResult()

        // RN 歌单详情页（MainProcessRNActivity / rn-songlist-detail-v2）通过
        // NeteaseMusicApiImpl.N1 获取接口 JSON；RN 自己按 privilege.st 判断灰显，
        // 不会经过 native MusicInfo Hook，因此在这里把无版权权限字段改回正常。
        hook(
            "com.netease.cloudmusic.api.impl.NeteaseMusicApiImpl", "N1",
            arrayOf(String::class.java, HashMap::class.java), String::class.java, key
        ) { chain ->
            val result = chain.proceed()
            val text = result as? String
            val path = chain.args.getOrNull(0) as? String
            if (text == null) {
                result
            } else {
                if (path != null) {
                    RuntimeDiagnostics.note(
                        "N1-call", path.take(140),
                        "hasPriv=${text.contains("\"privilege")}; negSt=${text.contains("\"st\":-")}"
                    )
                }
                val grayText = if (path != null && shouldRewriteGrayResponse(path)) {
                    val rewritten = rewriteGrayJson(text)
                    if (rewritten !== text) {
                        RuntimeDiagnostics.note("gray-rewrite-n1", path, "changed=true")
                    }
                    rewritten
                } else {
                    text
                }
                if (SettingHelper.getInstance().isEnable(SettingHelper.black_key)) {
                    val entitled = patchEntitlementJsonString(grayText)
                    if (entitled !== grayText) {
                        RuntimeDiagnostics.note("local-vip-rewrite-n1", path ?: "unknown", "changed=true")
                    }
                    entitled
                } else {
                    grayText
                }
            }
        }

        // 兜底：RN 其他原生模块也可能把歌曲 JSON 转成 WritableMap，转换前统一修正权限字段
        val rnUtilsFeature = "RNUtils.jsonToWritableMap"
        hookRaw(
            "com.netease.cloudmusic.module.reactnative.RNUtils", "jsonToWritableMap",
            arrayOf(JSONObject::class.java), null, rnUtilsFeature
        ) { chain ->
            val grayEnabled = SettingHelper.getInstance().isEnable(SettingHelper.beauty_gray_key)
            val blackEnabled = SettingHelper.getInstance().isEnable(SettingHelper.black_key)
            RuntimeDiagnostics.hit(rnUtilsFeature, grayEnabled || blackEnabled)
            if (grayEnabled || blackEnabled) {
                val json = chain.args.getOrNull(0) as? JSONObject
                if (json != null) {
                    if (grayEnabled) {
                        val changed = runCatching { patchPrivilegeTree(json) }.getOrDefault(false)
                        if (changed) RuntimeDiagnostics.note("gray-rewrite-rnutils", "jsonToWritableMap", "changed=true")
                    }
                    if (blackEnabled) {
                        val changed = runCatching { patchEntitlementTree(json) }.getOrDefault(false)
                        if (changed) RuntimeDiagnostics.note("local-vip-rewrite-rnutils", "jsonToWritableMap", "changed=true")
                    }
                }
            }
            chain.proceed()
        }
    }

    private fun patchEntitlementJsonString(text: String): String =
        EntitlementPatcher.patchJsonString(text)

    private fun patchEntitlementTree(node: Any): Boolean =
        EntitlementPatcher.patchTree(node)

    private fun hookNativeRequestResponse() {
        val className = "com.netease.cloudmusic.core.jsbridge.rpc.handler.impl.q"
        val feature = "nativeRequest.response"
        val clazz = ClassHelper.findClassIfExists(className, context.classLoader)
        if (clazz == null) {
            RuntimeDiagnostics.note(feature, "class-missing", stage)
            return
        }
        val run = try {
            clazz.getDeclaredMethod("run").also { it.isAccessible = true }
        } catch (e: Throwable) {
            RuntimeDiagnostics.note(feature, "signature-missing", stage)
            return
        }
        val bodyField = try {
            clazz.getDeclaredField("b").also { it.isAccessible = true }
        } catch (_: Throwable) {
            null
        }
        val urlField = try {
            clazz.getDeclaredField("f").also { it.isAccessible = true }
        } catch (_: Throwable) {
            null
        }
        if (bodyField == null) {
            RuntimeDiagnostics.note(feature, "body-field-missing", stage)
            return
        }
        val token = run.toGenericString() + "@" + System.identityHashCode(clazz.classLoader)
        if (registered.putIfAbsent(token, true) != null) return
        try {
            module.hook(run).intercept(object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    val settings = SettingHelper.getInstance()
                    val gray = settings.isEnable(SettingHelper.beauty_gray_key)
                    val black = settings.isEnable(SettingHelper.black_key)
                    RuntimeDiagnostics.hit(feature, gray || black)
                    try {
                        val target = chain.thisObject
                        val url = runCatching { urlField?.get(target)?.toString() }.getOrNull()
                        if (gray) {
                            val body = bodyField.get(target) as? String
                            if (body != null && (
                                    url == null ||
                                        shouldRewriteGrayResponse(url) ||
                                        body.contains("\"privilege") ||
                                        body.contains("\"st\":-")
                                    )
                            ) {
                                val rewritten = rewriteGrayJson(body)
                                if (rewritten !== body) {
                                    bodyField.set(target, rewritten)
                                    RuntimeDiagnostics.note(
                                        "gray-rewrite-native", url?.take(180) ?: "", "changed=true"
                                    )
                                }
                            }
                        }
                        // 本地黑胶：nativeRequest 的直连分支（未命中预取缓存）不经过 ApiResult 回调，
                        // 必须在 Runnable 真正构造 NativeRpcResult 之前改写 body，否则装扮中心仍是原始付费状态。
                        if (black) {
                            val body = bodyField.get(target) as? String
                            if (body != null) {
                                val entitled = patchEntitlementJsonString(body)
                                if (entitled !== body) {
                                    bodyField.set(target, entitled)
                                    RuntimeDiagnostics.note(
                                        "local-vip-rewrite-native-request",
                                        url?.take(140) ?: "unknown", "changed=true"
                                    )
                                }
                            }
                        }
                    } catch (_: Throwable) {
                    }
                    return chain.proceed()
                }
            })
            val deoptimized = runCatching { module.deoptimize(run) }.getOrDefault(false)
            RuntimeDiagnostics.note(feature, "registered", "$stage; deoptimized=$deoptimized")
        } catch (e: Throwable) {
            registered.remove(token)
            RuntimeDiagnostics.note(feature, "hook-error", "$stage; ${e.javaClass.simpleName}")
        }
    }

    private fun hookAddTracksResult() {
        val feature = "addTracks.o0"
        val bool = Boolean::class.javaPrimitiveType!!
        val long = Long::class.javaPrimitiveType!!
        val paramTypes = arrayOf(
            bool, String::class.java, java.util.List::class.java, java.util.List::class.java,
            long, java.util.Set::class.java, bool, bool, java.util.Map::class.java,
        )
        hookRaw(
            "com.netease.cloudmusic.api.impl.NeteaseMusicApiImpl", "o0",
            paramTypes, java.util.Map::class.java, feature
        ) { chain ->
            val enabled = SettingHelper.getInstance().isEnable(SettingHelper.beauty_gray_key)
            RuntimeDiagnostics.hit(feature, enabled)
            if (enabled) {
                try {
                    val args = chain.args
                    RuntimeDiagnostics.note(
                        "addTracks.o0-args", "args",
                        "pid=${args.getOrNull(4)}; tracks=${args.getOrNull(2)}; " +
                            "reverse=${args.getOrNull(0)}; extra=${args.getOrNull(8)}"
                    )
                } catch (_: Throwable) {
                }
            }
            // 移植 UNM-portable 的 playlist/manipulate/tracks 方案：受限单曲用重复 ID 由服务端真正写入账号。
            val preAdd = chain.args.getOrNull(0) as? Boolean ?: true
            val preIds = chain.args.getOrNull(2) as? List<*>
            val firstId = preIds?.firstOrNull()?.let { (it as? Number)?.toLong() ?: it.toString().toLongOrNull() }
            val result: Any? = if (enabled && preAdd && firstId != null && (preIds?.size ?: 0) == 1) {
                val dup = ArrayList<Long>()
                dup.add(firstId); dup.add(firstId)
                val newArgs = chain.args.toMutableList()
                newArgs[2] = dup
                RuntimeDiagnostics.note("addTracks.dup-request", "track=$firstId", "trackIds=[$firstId,$firstId]")
                chain.proceed(newArgs.toTypedArray())
            } else {
                chain.proceed()
            }
            if (enabled) {
                try {
                    val map = result as? Map<*, *>
                    if (map != null) {
                        val state = map["state"]
                        val code = map["code"]
                        val msg = map["toast"] ?: map["msg"] ?: map["message"]
                        RuntimeDiagnostics.note(
                            "addTracks.o0-result", "result", "state=$state; code=$code; msg=$msg"
                        )
                        val addOperation = chain.args.getOrNull(0) as? Boolean ?: true
                        val playlistId = (chain.args.getOrNull(4) as? Number)?.toLong()
                        val trackIds = (chain.args.getOrNull(2) as? List<*>)
                            ?.mapNotNull { item ->
                                (item as? Number)?.toLong() ?: item?.toString()?.toLongOrNull()
                            }
                            ?: emptyList()
                        if (!addOperation && playlistId != null && trackIds.isNotEmpty()) {
                            runCatching { removeLocalAddedTracks(playlistId, trackIds) }
                        }
                        // 服务端对无版权歌曲可能返回 state=-6 / code=401，也可能返回其它非成功码。
                        // 只要不是明确成功（state=1，或无 state 且 code=200），就写入本地歌单兜底。
                        val success = state?.toString() == "1" || (state == null && code?.toString() == "200")
                        if (addOperation && !success && playlistId != null && trackIds.isNotEmpty()) {
                            run {
                                val ok = addTracksToLocalPlaylist(playlistId, trackIds)
                                RuntimeDiagnostics.note(
                                    "addTracks.local", "result",
                                    "pid=$playlistId; tracks=${trackIds.size}; ok=$ok"
                                )
                                if (ok) {
                                    // 保留宿主原始 Map 的值类型：调用方按 Number 比较 state/code，
                                    // 全部转成 String 会导致即使返回 state="1" 仍按失败处理并弹重试。
                                    val patched = HashMap<String, Any?>()
                                    for ((k, v) in map) {
                                        if (k != null) patched[k.toString()] = v
                                    }
                                    patched["state"] = if (state is Number) 1 else "1"
                                    patched["code"] = if (code is Number) 200 else "200"
                                    if (!patched.containsKey("coverImgUrl")) patched["coverImgUrl"] = ""
                                    if (!patched.containsKey("privateCloudStored")) patched["privateCloudStored"] = 0
                                    return@hookRaw patched
                                }
                            }
                        }
                    }
                } catch (_: Throwable) {
                }
            }
            result
        }
    }

    /** 服务端拒绝写入时，把歌曲写入本地歌单缓存，使歌单页面仍可显示原曲。 */
    private fun addTracksToLocalPlaylist(playlistId: Long, trackIds: List<Long>): Boolean {
        val dbFile = context.getDatabasePath("cloudmusic.db")
        if (!dbFile.exists()) return false
        var db: SQLiteDatabase? = null
        try {
            val database = SQLiteDatabase.openDatabase(dbFile.path, null, SQLiteDatabase.OPEN_READWRITE)
            db = database
            ensureLocalAddInfrastructure(database)
            val playlistExists = database.rawQuery(
                "SELECT 1 FROM playlist WHERE _id = ? LIMIT 1", arrayOf(playlistId.toString())
            ).use { it.moveToFirst() }
            if (!playlistExists) return false
            val existingIds = HashSet<Long>()
            database.rawQuery(
                "SELECT track_id FROM playlist_track WHERE playlist_id = ?", arrayOf(playlistId.toString())
            ).use { cursor ->
                while (cursor.moveToNext()) existingIds.add(cursor.getLong(0))
            }
            var maxOrder = 0
            database.rawQuery(
                "SELECT COALESCE(MAX(track_order), 0) FROM playlist_track WHERE playlist_id = ?",
                arrayOf(playlistId.toString())
            ).use { cursor ->
                if (cursor.moveToFirst()) maxOrder = cursor.getInt(0)
            }
            val toInsert = ArrayList<Long>()
            for (id in trackIds) {
                if (existingIds.contains(id)) continue
                val trackExists = database.rawQuery(
                    "SELECT privilege_info FROM track WHERE id = ? LIMIT 1", arrayOf(id.toString())
                ).use { it.moveToFirst() }
                if (!trackExists) {
                    val musicInfo = capturedMusicInfos[id]
                    if (musicInfo != null) {
                        val values = buildTrackContentValues(musicInfo)
                        if (values != null) {
                            sanitizeContentValues(values)
                            database.insertWithOnConflict(
                                "track", null, values, SQLiteDatabase.CONFLICT_REPLACE
                            )
                        }
                    }
                }
                toInsert.add(id)
            }
            database.beginTransaction()
            try {
                for (id in toInsert) {
                    maxOrder++
                    database.execSQL(
                        "INSERT OR IGNORE INTO playlist_track " +
                            "(playlist_id, track_id, track_order, islocal, track_type) VALUES (?, ?, ?, 0, 0)",
                        arrayOf(playlistId, id, maxOrder)
                    )
                    database.execSQL(
                        "INSERT OR REPLACE INTO dsh_local_add(playlist_id, track_id) VALUES (?, ?)",
                        arrayOf(playlistId, id)
                    )
                    fixTrackPrivilegeInDb(database, id)
                }
                database.execSQL(
                    "UPDATE playlist SET track_count = " +
                        "(SELECT COUNT(*) FROM playlist_track WHERE playlist_id = ?) WHERE _id = ?",
                    arrayOf(playlistId, playlistId)
                )
                database.setTransactionSuccessful()
            } finally {
                database.endTransaction()
            }
            return true
        } catch (_: Throwable) {
            return false
        } finally {
            runCatching { db?.close() }
        }
    }

    private fun ensureLocalAddInfrastructure(db: SQLiteDatabase) {
        runCatching { db.execSQL(
            "CREATE TABLE IF NOT EXISTS dsh_local_add(" +
                "playlist_id INTEGER NOT NULL, track_id INTEGER NOT NULL, " +
                "PRIMARY KEY(playlist_id, track_id))"
        ) }
        runCatching { db.execSQL(
            "CREATE TRIGGER IF NOT EXISTS dsh_keep_local_add " +
                "AFTER DELETE ON playlist_track " +
                "WHEN EXISTS (SELECT 1 FROM dsh_local_add " +
                "WHERE playlist_id = OLD.playlist_id AND track_id = OLD.track_id) " +
                "BEGIN " +
                "INSERT OR IGNORE INTO playlist_track" +
                "(playlist_id, track_id, track_order, islocal, track_type) " +
                "VALUES (OLD.playlist_id, OLD.track_id, OLD.track_order, OLD.islocal, OLD.track_type); " +
                "UPDATE playlist SET track_count = " +
                "(SELECT COUNT(*) FROM playlist_track WHERE playlist_id = OLD.playlist_id) " +
                "WHERE _id = OLD.playlist_id; " +
                "END"
        ) }
    }

    private fun removeLocalAddedTracks(playlistId: Long, trackIds: List<Long>) {
        val dbFile = context.getDatabasePath("cloudmusic.db")
        if (!dbFile.exists()) return
        var db: SQLiteDatabase? = null
        try {
            val database = SQLiteDatabase.openDatabase(dbFile.path, null, SQLiteDatabase.OPEN_READWRITE)
            db = database
            val tableExists = database.rawQuery(
                "SELECT 1 FROM sqlite_master WHERE type='table' AND name='dsh_local_add' LIMIT 1", null
            ).use { it.moveToFirst() }
            if (!tableExists) return
            for (id in trackIds) {
                database.execSQL(
                    "DELETE FROM dsh_local_add WHERE playlist_id = ? AND track_id = ?",
                    arrayOf(playlistId, id)
                )
            }
        } catch (_: Throwable) {
        } finally {
            runCatching { db?.close() }
        }
    }

    private fun buildTrackContentValues(musicInfo: Any): android.content.ContentValues? {
        return try {
            val loader = context.classLoader
            val daoClass = Class.forName("wo.g0", true, loader)
            val instance = try {
                val field = daoClass.getDeclaredField("b").also { it.isAccessible = true }
                field.get(null)
            } catch (_: Throwable) {
                null
            } ?: daoClass.getDeclaredConstructor().also { it.isAccessible = true }.newInstance()
            val musicInfoClass = ClassHelper.findClassIfExists(
                "com.netease.cloudmusic.meta.MusicInfo", loader
            ) ?: return null
            val method = daoClass.getDeclaredMethod("U", musicInfoClass).also { it.isAccessible = true }
            method.invoke(instance, musicInfo) as? android.content.ContentValues
        } catch (_: Throwable) {
            null
        }
    }

    private fun fixTrackPrivilegeInDb(db: SQLiteDatabase, trackId: Long) {
        val raw = db.rawQuery(
            "SELECT privilege_info FROM track WHERE id = ? LIMIT 1", arrayOf(trackId.toString())
        ).use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null } ?: return
        val json = runCatching { JSONObject(raw) }.getOrNull() ?: return
        var changed = false
        if (json.optInt("st", 0) < 0) {
            json.put("st", 0)
            changed = true
        }
        if (json.has("flag")) {
            val flag = json.optInt("flag", 0)
            val cleaned = flag and NO_COPYRIGHT_FLAG_MASK.inv()
            if (cleaned != flag) {
                json.put("flag", cleaned)
                changed = true
            }
        }
        if (changed) {
            db.execSQL(
                "UPDATE track SET privilege_info = ? WHERE id = ?",
                arrayOf(json.toString(), trackId)
            )
        }
    }

    private fun hookCheckToken() {
        val feature = "checkToken"
        hookRaw("v11.b", "L0", emptyArray(), String::class.java, feature) { chain ->
            val enabled = SettingHelper.getInstance().isEnable(SettingHelper.beauty_gray_key)
            RuntimeDiagnostics.hit(feature, enabled)
            val result = chain.proceed() as? String
            if (enabled) {
                RuntimeDiagnostics.note(
                    "checkToken-result", "result",
                    "length=${result?.length ?: -1}; empty=${result.isNullOrEmpty()}"
                )
            }
            result
        }
    }

    /** 修正原生歌单/歌曲接口返回的权限对象，避免其把 st<0 写回数据库。 */
    private fun hookNativePrivilegeSanitizers() {
        val api = "com.netease.cloudmusic.api.impl.NeteaseMusicApiImpl"
        val longSparse = ClassHelper.findClassIfExists(
            "androidx.collection.LongSparseArray", context.classLoader
        )
        val methods = ArrayList<Triple<String, Array<Class<*>>, String>>()
        methods.add(Triple("u2", arrayOf<Class<*>>(longType, longType, String::class.java, intType), "u2"))
        methods.add(Triple("L7", arrayOf<Class<*>>(longType, Integer::class.java), "L7"))
        methods.add(Triple("M7", arrayOf<Class<*>>(longType, Integer::class.java), "M7"))
        methods.add(Triple(
            "Y7", arrayOf<Class<*>>(java.util.List::class.java, intType, java.util.List::class.java), "Y7"
        ))
        methods.add(Triple("u", arrayOf<Class<*>>(longType), "u"))
        if (longSparse != null) {
            methods.add(Triple(
                "W7",
                arrayOf<Class<*>>(
                    java.util.Map::class.java, java.util.Map::class.java, longSparse,
                    String::class.java, intType, Integer::class.java, String::class.java,
                    Boolean::class.javaPrimitiveType!!,
                ),
                "W7"
            ))
        }
        for ((method, params, tag) in methods) {
            val feature = "gray.$tag"
            hookRaw(api, method, params, null, feature) { chain ->
                val enabled = SettingHelper.getInstance().isEnable(SettingHelper.beauty_gray_key)
                RuntimeDiagnostics.hit(feature, enabled)
                val result = chain.proceed()
                if (enabled) {
                    runCatching { sanitizeNativeValue(result) }
                }
                result
            }
        }
    }

    /** 修正歌曲表 privilege_info 的写入与读取，防止从服务端加载后再次把 st<0 写回数据库。 */
    private fun hookDbPrivilegeSanitizers() {
        val musicInfo = ClassHelper.findClassIfExists(
            "com.netease.cloudmusic.meta.MusicInfo", context.classLoader
        )
        val songPrivilege = ClassHelper.findClassIfExists(
            "com.netease.cloudmusic.meta.virtual.SongPrivilege", context.classLoader
        )
        if (musicInfo == null || songPrivilege == null) {
            RuntimeDiagnostics.note("db.privil", "class-missing", stage)
            return
        }
        val key = SettingHelper.beauty_gray_key
        hookRaw("wo.g0", "U", arrayOf(musicInfo), null, "db.privil.U") { chain ->
            val enabled = SettingHelper.getInstance().isEnable(key)
            RuntimeDiagnostics.hit("db.privil.U", enabled)
            val result = chain.proceed()
            if (enabled) runCatching { sanitizeContentValues(result) }
            result
        }
        hookRaw("wo.g0", "Y", arrayOf(songPrivilege), null, "db.privil.Y") { chain ->
            val enabled = SettingHelper.getInstance().isEnable(key)
            RuntimeDiagnostics.hit("db.privil.Y", enabled)
            if (enabled) runCatching { sanitizeNativeValue(chain.args.getOrNull(0)) }
            chain.proceed()
        }
        hookRaw("wo.g0", "P", arrayOf(android.database.Cursor::class.java), null, "db.privil.P") { chain ->
            val enabled = SettingHelper.getInstance().isEnable(key)
            RuntimeDiagnostics.hit("db.privil.P", enabled)
            val result = chain.proceed()
            if (enabled) runCatching { sanitizeNativeValue(result) }
            result
        }
        for (method in listOf("H", "F")) {
            val feature = "db.privil.$method"
            val params: Array<Class<*>> = if (method == "H") {
                arrayOf<Class<*>>(java.util.Collection::class.java)
            } else {
                arrayOf<Class<*>>(longType, intType, intType)
            }
            hookRaw("wo.g0", method, params, null, feature) { chain ->
                val enabled = SettingHelper.getInstance().isEnable(key)
                RuntimeDiagnostics.hit(feature, enabled)
                val result = chain.proceed()
                if (enabled) runCatching { sanitizeNativeValue(result) }
                result
            }
        }
    }

    private fun hookCaptureAddMusicInfo() {
        val playListClass = ClassHelper.findClassIfExists(
            "com.netease.cloudmusic.meta.PlayList", context.classLoader
        ) ?: return
        val feature = "capture.addMusic"
        hookRaw(
            "com.netease.cloudmusic.activity.AddToPlayListActivity\$q", "k",
            arrayOf(playListClass, boolType), null, feature
        ) { chain ->
            val enabled = SettingHelper.getInstance().isEnable(SettingHelper.beauty_gray_key)
            RuntimeDiagnostics.hit(feature, enabled)
            if (enabled) {
                try {
                    val target = chain.thisObject
                    val field = target.javaClass.getDeclaredField("k").also { it.isAccessible = true }
                    val map = field.get(target) as? Map<*, *>
                    map?.values?.forEach { item ->
                        if (item != null && isHostClass(item, "com.netease.cloudmusic.meta.MusicInfo")) {
                            val id = invokeLongGetter(item, "getId", "getTrackId")
                            if (id != null && id > 0) capturedMusicInfos[id] = item
                        }
                    }
                } catch (_: Throwable) {
                }
            }
            chain.proceed()
        }
    }

    private fun hookPlayerCacheEntity() {
        val feature = "cache.songInfoJson"
        hookRaw(
            "com.netease.cloudmusic.module.player.musiccache.db.PlayerCacheEntity",
            "getSongInfoJson", emptyArray(), String::class.java, feature
        ) { chain ->
            val enabled = SettingHelper.getInstance().isEnable(SettingHelper.beauty_gray_key)
            RuntimeDiagnostics.hit(feature, enabled)
            val result = chain.proceed() as? String
            if (!enabled || result == null) {
                result
            } else {
                sanitizePrivilegeJsonString(result)
            }
        }
    }

    private fun invokeLongGetter(obj: Any, vararg names: String): Long? {
        for (name in names) {
            try {
                val value = obj.javaClass.getMethod(name).invoke(obj) as? Number
                if (value != null) return value.toLong()
            } catch (_: Throwable) {
            }
        }
        return null
    }

    private fun sanitizeNativeValue(value: Any?) {
        if (value == null) return
        when {
            value is Map<*, *> -> {
                for (v in value.values) sanitizeNativeValue(v)
            }
            value is Iterable<*> -> {
                for (v in value) sanitizeNativeValue(v)
            }
            value is String -> {
                sanitizePrivilegeJsonString(value)
            }
            value.javaClass.name == "androidx.collection.LongSparseArray" -> {
                try {
                    val size = value.javaClass.getMethod("size").invoke(value) as? Int ?: 0
                    val valueAt = value.javaClass.getMethod("valueAt", Int::class.javaPrimitiveType)
                    for (i in 0 until size) sanitizeNativeValue(valueAt.invoke(value, i))
                } catch (_: Throwable) {
                }
            }
            isHostClass(value, "com.netease.cloudmusic.meta.PlayList") -> {
                try {
                    val musics = value.javaClass.getMethod("getMusics").invoke(value)
                    sanitizeNativeValue(musics)
                } catch (_: Throwable) {
                }
            }
            isHostClass(value, "com.netease.cloudmusic.meta.MusicInfo") -> {
                try {
                    val sp = value.javaClass.getMethod("getSp").invoke(value)
                    sanitizeNativeValue(sp)
                } catch (_: Throwable) {
                }
            }
            isHostClass(value, "com.netease.cloudmusic.meta.virtual.SongPrivilege") -> {
                sanitizePrivilegeObject(value)
            }
        }
    }

    private fun isHostClass(value: Any, name: String): Boolean {
        var c: Class<*>? = value.javaClass
        while (c != null) {
            if (c.name == name) return true
            c = c.superclass
        }
        return false
    }

    private fun sanitizePrivilegeObject(obj: Any) {
        try {
            val setOffline = obj.javaClass.getMethod("setOfflinestatus", Int::class.javaPrimitiveType)
            setOffline.invoke(obj, 0)
        } catch (_: Throwable) {
        }
        try {
            val getFlag = obj.javaClass.getMethod("getFlag")
            val setFlag = obj.javaClass.getMethod("setFlag", Int::class.javaPrimitiveType)
            val flag = (getFlag.invoke(obj) as? Int) ?: 0
            val cleaned = flag and NO_COPYRIGHT_FLAG_MASK.inv()
            if (cleaned != flag) setFlag.invoke(obj, cleaned)
        } catch (_: Throwable) {
        }
    }

    private fun sanitizePrivilegeJsonString(raw: String): String {
        val trimmed = raw.trimStart()
        if (!trimmed.startsWith("{")) return raw
        return try {
            val json = JSONObject(trimmed)
            if (patchPrivilegeTree(json)) json.toString() else raw
        } catch (_: Throwable) {
            raw
        }
    }

    private fun sanitizeContentValues(value: Any?) {
        val values = value as? android.content.ContentValues ?: return
        val raw = values.getAsString("privilege_info") ?: return
        val fixed = sanitizePrivilegeJsonString(raw)
        if (fixed !== raw) values.put("privilege_info", fixed)
    }

    private fun scheduleCachedTrackPrivilegePatch() {
        if (cachePatchDone.get()) return
        if (!SettingHelper.getInstance().isEnable(SettingHelper.beauty_gray_key)) return
        if (!cachePatchRunning.compareAndSet(false, true)) return
        if (stage == "attachBaseContext") {
            try {
                val updated = patchCachedTrackPrivileges()
                if (updated >= 0) {
                    cachePatchDone.set(true)
                    RuntimeDiagnostics.note("track-db-patch", "done", "updated=$updated; stage=$stage")
                } else {
                    RuntimeDiagnostics.note("track-db-patch", "early-failed", "stage=$stage")
                }
            } catch (e: Throwable) {
                RuntimeDiagnostics.note("track-db-patch", "early-error", "$stage; ${e.javaClass.simpleName}")
            } finally {
                cachePatchRunning.set(false)
            }
            return
        }
        Thread {
            try {
                var updated = -1
                for (attempt in 0..2) {
                    updated = patchCachedTrackPrivileges()
                    if (updated >= 0) break
                    if (attempt < 2) Thread.sleep(300)
                }
                if (updated >= 0) {
                    cachePatchDone.set(true)
                    RuntimeDiagnostics.note("track-db-patch", "done", "updated=$updated; stage=$stage")
                } else {
                    RuntimeDiagnostics.note("track-db-patch", "failed", "stage=$stage")
                }
            } catch (e: Throwable) {
                RuntimeDiagnostics.note("track-db-patch", "error", "$stage; ${e.javaClass.simpleName}")
            } finally {
                cachePatchRunning.set(false)
            }
        }.apply { isDaemon = true }.start()
    }

    /** 修正 cloudmusic.db 中已缓存的歌曲权限，避免 RN 歌单详情继续读取 st<0 而置灰。 */
    private fun patchCachedTrackPrivileges(): Int {
        val dbFile = context.getDatabasePath("cloudmusic.db")
        if (!dbFile.exists()) return -1
        var db: SQLiteDatabase? = null
        try {
            val database = SQLiteDatabase.openDatabase(dbFile.path, null, SQLiteDatabase.OPEN_READWRITE)
            db = database
            ensureLocalAddInfrastructure(database)
            val updates = ArrayList<Pair<Long, String>>()
            database.rawQuery(
                "SELECT id, privilege_info FROM track WHERE privilege_info LIKE ?",
                arrayOf("%\"st\":%")
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    val id = cursor.getLong(0)
                    val raw = cursor.getString(1) ?: continue
                    val json = runCatching { JSONObject(raw) }.getOrNull() ?: continue
                    var changed = false
                    val st = json.optInt("st", 0)
                    if (st < 0) {
                        json.put("st", 0)
                        changed = true
                    }
                    if (json.has("flag")) {
                        val flag = json.optInt("flag", 0)
                        val cleaned = flag and NO_COPYRIGHT_FLAG_MASK.inv()
                        if (cleaned != flag) {
                            json.put("flag", cleaned)
                            changed = true
                        }
                    }
                    if (changed) updates.add(id to json.toString())
                }
            }
            var total = 0
            if (updates.isNotEmpty()) {
                database.beginTransaction()
                try {
                    for ((id, json) in updates) {
                        database.execSQL("UPDATE track SET privilege_info = ? WHERE id = ?", arrayOf(json, id))
                    }
                    database.setTransactionSuccessful()
                } finally {
                    database.endTransaction()
                }
                total = updates.size
            }
            val cacheDbFile = context.getDatabasePath("player_music_cache_database.db")
            if (cacheDbFile.exists()) {
                total += patchPlayerCachePrivileges()
            }
            return total
        } finally {
            runCatching { db?.close() }
        }
    }

    private fun patchPlayerCachePrivileges(): Int {
        val file = context.getDatabasePath("player_music_cache_database.db")
        if (!file.exists()) return 0
        var db: SQLiteDatabase? = null
        try {
            val database = SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READWRITE)
            db = database
            val updates = ArrayList<Pair<Long, String>>()
            database.rawQuery(
                "SELECT id, songInfoJson FROM player_cache_table WHERE songInfoJson LIKE ?",
                arrayOf("%\"st\":%")
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    val id = cursor.getLong(0)
                    val raw = cursor.getString(1) ?: continue
                    val fixed = sanitizePrivilegeJsonString(raw)
                    if (fixed !== raw) updates.add(id to fixed)
                }
            }
            if (updates.isEmpty()) return 0
            database.beginTransaction()
            try {
                for ((id, json) in updates) {
                    database.execSQL(
                        "UPDATE player_cache_table SET songInfoJson = ? WHERE id = ?",
                        arrayOf(json, id)
                    )
                }
                database.setTransactionSuccessful()
            } finally {
                database.endTransaction()
            }
            RuntimeDiagnostics.note("player-cache-patch", "done", "updated=${updates.size}")
            return updates.size
        } catch (e: Throwable) {
            RuntimeDiagnostics.note("player-cache-patch", "error", e.javaClass.simpleName)
            return 0
        } finally {
            runCatching { db?.close() }
        }
    }

    private fun hookApiRequestResponse() {
        val className = "com.netease.cloudmusic.core.jsbridge.rpc.handler.impl.w"
        val feature = "apiRequest.response"
        val clazz = ClassHelper.findClassIfExists(className, context.classLoader)
        if (clazz == null) {
            RuntimeDiagnostics.note(feature, "class-missing", stage)
            return
        }
        val run = try {
            clazz.getDeclaredMethod("run").also { it.isAccessible = true }
        } catch (e: Throwable) {
            RuntimeDiagnostics.note(feature, "signature-missing", stage)
            return
        }
        val bodyField = try {
            clazz.getDeclaredField("a").also { it.isAccessible = true }
        } catch (_: Throwable) {
            null
        }
        val urlField = try {
            clazz.getDeclaredField("e").also { it.isAccessible = true }
        } catch (_: Throwable) {
            null
        }
        if (bodyField == null) {
            RuntimeDiagnostics.note(feature, "body-field-missing", stage)
            return
        }
        val token = run.toGenericString() + "@" + System.identityHashCode(clazz.classLoader)
        if (registered.putIfAbsent(token, true) != null) return
        try {
            module.hook(run).intercept(object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    val settings = SettingHelper.getInstance()
                    val gray = settings.isEnable(SettingHelper.beauty_gray_key)
                    val black = settings.isEnable(SettingHelper.black_key)
                    RuntimeDiagnostics.hit(feature, gray || black)
                    try {
                        val target = chain.thisObject
                        val url = runCatching { urlField?.get(target)?.toString() }.getOrNull()
                        if (gray) {
                            val body = bodyField.get(target) as? String
                            if (body != null && (
                                    url == null ||
                                        shouldRewriteGrayResponse(url) ||
                                        body.contains("\"privilege")
                                    )
                            ) {
                                val rewritten = rewriteGrayJson(body)
                                if (rewritten !== body) {
                                    bodyField.set(target, rewritten)
                                    RuntimeDiagnostics.note(
                                        "gray-rewrite-api", url?.take(180) ?: "", "changed=true"
                                    )
                                }
                            }
                        }
                        // 本地黑胶：apiRequest 直连分支最终以字符串形式放入 NativeRpcResult.body，
                        // 与 nativeRequest 相同，需要在构建结果前改写响应体（装扮中心接口可能走这里）。
                        if (black) {
                            val body = bodyField.get(target) as? String
                            if (body != null) {
                                val entitled = patchEntitlementJsonString(body)
                                if (entitled !== body) {
                                    bodyField.set(target, entitled)
                                    RuntimeDiagnostics.note(
                                        "local-vip-rewrite-api-request",
                                        url?.take(140) ?: "unknown", "changed=true"
                                    )
                                }
                            }
                        }
                    } catch (_: Throwable) {
                    }
                    return chain.proceed()
                }
            })
            val deoptimized = runCatching { module.deoptimize(run) }.getOrDefault(false)
            RuntimeDiagnostics.note(feature, "registered", "$stage; deoptimized=$deoptimized")
        } catch (e: Throwable) {
            registered.remove(token)
            RuntimeDiagnostics.note(feature, "hook-error", "$stage; ${e.javaClass.simpleName}")
        }
    }

    private fun shouldRewriteGrayResponse(path: String): Boolean {
        val p = path.lowercase()
        return p.contains("playlist/") ||
            p.contains("song/enhance/privilege") ||
            p.contains("song/detail") ||
            p.contains("song/mix/detail") ||
            p.contains("song/or/podcast/detail") ||
            p.contains("chart/playlist/detail")
    }

    private fun rewriteGrayJson(text: String): String {
        val trimmed = text.trimStart()
        if (trimmed.isEmpty()) return text
        return try {
            val root: Any = when (trimmed[0]) {
                '{' -> JSONObject(trimmed)
                '[' -> JSONArray(trimmed)
                else -> return text
            }
            if (patchPrivilegeTree(root)) root.toString() else text
        } catch (_: Throwable) {
            text
        }
    }

    private fun patchPrivilegeTree(node: Any?): Boolean {
        var changed = false
        when (node) {
            is JSONObject -> {
                // 权限对象特征：歌曲权限和歌单内 track 对象都带 st；flag 不一定存在。
                if (node.has("st")) {
                    val st = node.optInt("st", 0)
                    if (st < 0) {
                        node.put("st", 0)
                        changed = true
                    }
                    if (node.has("flag")) {
                        val flag = node.optInt("flag", 0)
                        val cleaned = flag and NO_COPYRIGHT_FLAG_MASK.inv()
                        if (cleaned != flag) {
                            node.put("flag", cleaned)
                            changed = true
                        }
                    }
                }
                val keys = node.keys()
                while (keys.hasNext()) {
                    val value = node.opt(keys.next())
                    if ((value is JSONObject || value is JSONArray) && patchPrivilegeTree(value)) {
                        changed = true
                    }
                }
            }
            is JSONArray -> {
                for (i in 0 until node.length()) {
                    val value = node.opt(i)
                    if ((value is JSONObject || value is JSONArray) && patchPrivilegeTree(value)) {
                        changed = true
                    }
                }
            }
        }
        return changed
    }

    /**
     * 播放历史条目的 r1 方法最后一个是“是否可播放/正常显示”的布尔值；
     * 开启不变灰后强制传 true，避免无版权歌曲因本地状态/实验分支继续显示灰色。
     */
    private fun hookForceNormalListEntry(className: String, feature: String) {
        val clazz = ClassHelper.findClassIfExists(className, context.classLoader)
        if (clazz == null) {
            RuntimeDiagnostics.note(feature, "class-missing", stage)
            return
        }
        val method = clazz.declaredMethods.firstOrNull {
            it.name == "r1" && it.parameterTypes.size == 5 && it.parameterTypes[4] == boolType
        } ?: run {
            RuntimeDiagnostics.note(feature, "signature-missing", stage)
            return
        }
        method.isAccessible = true
        val token = method.toGenericString() + "@" + System.identityHashCode(clazz.classLoader)
        if (registered.putIfAbsent(token, true) != null) return
        try {
            module.hook(method).intercept(object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    val enabled = SettingHelper.getInstance().isEnable(SettingHelper.beauty_gray_key)
                    RuntimeDiagnostics.hit(feature, enabled)
                    if (!enabled) return chain.proceed()
                    return try {
                        val newArgs = chain.args.toMutableList().toTypedArray()
                        if (newArgs.size == 5) newArgs[4] = true
                        chain.proceed(newArgs)
                    } catch (_: Throwable) {
                        chain.proceed()
                    }
                }
            })
            val deoptimized = runCatching { module.deoptimize(method) }.getOrDefault(false)
            RuntimeDiagnostics.note(feature, "registered", "$stage; deoptimized=$deoptimized")
        } catch (e: Throwable) {
            registered.remove(token)
            RuntimeDiagnostics.note(feature, "hook-error", "$stage; ${e.javaClass.simpleName}")
        }
    }

    /**
     * Extra 的 noCopyRight 字段是实际被新版单元格读取的值。
     * 在 setter 执行后强制把字段改回 false，兼容字段直接被读取（不经过 getter）的情况。
     */
    private fun hookExtraNoCopyRightSetter() {
        val className = "com.netease.cloudmusic.music.base.ui.cell.dsl.Extra"
        val feature = "Extra.setNoCopyRight"
        val clazz = ClassHelper.findClassIfExists(className, context.classLoader)
        if (clazz == null) {
            RuntimeDiagnostics.note(feature, "class-missing", stage)
            return
        }
        val method = try {
            clazz.getDeclaredMethod("setNoCopyRight", boolType).also { it.isAccessible = true }
        } catch (e: Throwable) {
            RuntimeDiagnostics.note(feature, "signature-missing", stage)
            return
        }
        val field = try {
            clazz.getDeclaredField("noCopyRight").also { it.isAccessible = true }
        } catch (e: Throwable) {
            null
        }
        val token = method.toGenericString() + "@" + System.identityHashCode(clazz.classLoader)
        if (registered.putIfAbsent(token, true) != null) return
        try {
            module.hook(method).intercept(object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    val enabled = SettingHelper.getInstance().isEnable(SettingHelper.beauty_gray_key)
                    RuntimeDiagnostics.hit(feature, enabled)
                    val result = chain.proceed()
                    if (enabled) {
                        try {
                            field?.setBoolean(chain.thisObject, false)
                        } catch (_: Throwable) {
                        }
                    }
                    return result
                }
            })
            val deoptimized = runCatching { module.deoptimize(method) }.getOrDefault(false)
            RuntimeDiagnostics.note(feature, "registered", "$stage; deoptimized=$deoptimized")
        } catch (e: Throwable) {
            registered.remove(token)
            RuntimeDiagnostics.note(feature, "hook-error", "$stage; ${e.javaClass.simpleName}")
        }
    }

    // ==================== 本地黑胶 ====================

    private fun hookLocalBlackVip() {
        val key = SettingHelper.black_key
        hookPrivilegeParsers()

        // 解析阶段注入失败或对象来自缓存的兜底：仅对当前登录用户的 UserPrivilege 生效
        val user = "com.netease.cloudmusic.meta.virtual.UserPrivilege"
        for (name in listOf(
            "isBlackVip",
            "isSignBlackVip",
            "isSignBlackVipOrMusicPackage",
            "isWhateverVip",
            "isAnnualVip",
            "isRedPlus",
            "isSignSVip",
            "isSignMusicPackage",
            "isWhateverMusicPackage",
            "hasBlackVipRightsForProfileList",
            "hasMusicPackageRightsForProfileList",
        )) {
            hook(user, name, emptyArray(), boolType, key, onlyCurrentUser = true) { _ -> true }
        }
        hook(user, "getBlackVipType", emptyArray(), intType, key, onlyCurrentUser = true) { _ -> BLACK_VIP_CODE }
        hook(user, "getBlackVipExpireTime", emptyArray(), longType, key, onlyCurrentUser = true) { _ -> futureExpire() }
        hook(user, "getRedVipLevel", emptyArray(), intType, key, onlyCurrentUser = true) { _ -> VIP_LEVEL }
        hook(user, "getRedVipAnnualCount", emptyArray(), intType, key, onlyCurrentUser = true) { _ -> 1 }
        hookRaw(
            user, "hasPaymentState", arrayOf<Class<*>>(intType), boolType,
            "UserPrivilege.hasPaymentState"
        ) { chain ->
            val enabled = SettingHelper.getInstance().isEnable(key)
            RuntimeDiagnostics.hit("UserPrivilege.hasPaymentState", enabled)
            if (enabled) true else chain.proceed()
        }
        val redPlusClass = ClassHelper.findClassIfExists(
            "com.netease.cloudmusic.meta.virtual.RedPlus", context.classLoader
        )
        if (redPlusClass != null) {
            // 缓存里可能没有 redplus，兜底返回一个 SVIP 对象，供 getRedPlus()/图标判断使用
            hook(user, "getRedPlus", emptyArray(), redPlusClass, key, onlyCurrentUser = true) { _ ->
                ensureSvipRedPlus(redPlusClass)
            }
        } else {
            RuntimeDiagnostics.note("UserPrivilege.getRedPlus", "class-missing", stage)
        }

        // 主题皮肤：本地已下载的主题不再受付费/VIP/SVIP 限制
        val theme = "com.netease.cloudmusic.theme.core.ThemeInfo"
        hook(theme, "getPoints", emptyArray(), intType, key) { _ -> 0 }
        hook(theme, "getPrice", emptyArray(), String::class.java, key) { _ -> "免费" }
        for (name in listOf("isVip", "isPaid", "isPaidDigitalAlbum", "isDigitalAlbum", "isRedPlus")) {
            hook(theme, name, emptyArray(), boolType, key) { _ -> false }
        }
        // 皮肤列表响应对象：列表页/下载页使用的是 ThemeInfoResponse，而不是 ThemeInfo
        val themeResponse = "com.netease.cloudmusic.theme.core.ThemeInfoResponse"
        for (name in listOf("getForVip", "getPaid", "getPaidAlbum", "getDigitalAlbum", "getRedPlus")) {
            hook(themeResponse, name, emptyArray(), boolType, key) { _ -> false }
        }
        hook(themeResponse, "getCommonVip", emptyArray(), intType, key) { _ -> 0 }
        hook(themeResponse, "getPointCost", emptyArray(), intType, key) { _ -> 0 }
        hook(themeResponse, "getRmbCost", emptyArray(), String::class.java, key) { _ -> "0" }
        // 限时皮肤：ThemeInfo / ThemeInfoResponse 都带 periodLimitSkin，超出有效窗口时会被判为不可用
        for (cls in listOf(theme, themeResponse)) {
            hookRaw(cls, "getPeriodLimitSkin", emptyArray(), null, "theme.period-limit." + cls.substringAfterLast('.')) { chain ->
                val enabled = SettingHelper.getInstance().isEnable(key)
                RuntimeDiagnostics.hit("theme.period-limit." + cls.substringAfterLast('.'), enabled)
                if (enabled) null else chain.proceed()
            }
        }
        // 个人主页/我的 页的 SVIP 徽标判定：不依赖缓存对象里的 UserPrivilege 字段
        hookRaw("sn.a", "P", emptyArray(), boolType, "svip.badge.P") { chain ->
            val enabled = SettingHelper.getInstance().isEnable(key)
            RuntimeDiagnostics.hit("svip.badge.P", enabled)
            if (enabled) true else chain.proceed()
        }
        hookRaw("sn.a", "J", emptyArray(), boolType, "svip.badge.J") { chain ->
            val enabled = SettingHelper.getInstance().isEnable(key)
            RuntimeDiagnostics.hit("svip.badge.J", enabled)
            if (enabled) true else chain.proceed()
        }
        hookThemeRecreate()
        hookThemeDownloadDiagnostics()
        hookThemeInfoParse()

        // 音效列表与详情模型：去掉会员等级门槛
        val effectModels = listOf(
            "com.netease.cloudmusic.music.base.bridge.member.audioeffect.model.AudioEffectBrowseData\$Item",
            "com.netease.cloudmusic.music.base.bridge.member.audioeffect.model.AudioEffectButtonData",
        )
        for (effectModel in effectModels) {
            hook(effectModel, "getAeVipType", emptyArray(), intType, key) { _ -> 0 }
            hook(effectModel, "getAnimVipType", emptyArray(), intType, key) { _ -> 0 }
        }
        hook("com.netease.cloudmusic.module.playeruimode.PlayerAudioEffectConfig",
            "getVipType", emptyArray(), intType, key) { _ -> 0 }

        // 音质与播放权限
        val resource = "com.netease.cloudmusic.meta.virtual.ResourcePrivilege"
        val song = "com.netease.cloudmusic.meta.virtual.SongPrivilege"
        hook(resource, "getFee", emptyArray(), intType, key) { _ -> 0 }
        hook(resource, "getPayed", emptyArray(), intType, key) { _ -> 0 }
        hook(resource, "getPlayMaxLevel", emptyArray(), intType, key) { _ -> MAX_AUDIO_QUALITY }
        hook(resource, "getDownMaxLevel", emptyArray(), intType, key) { _ -> MAX_AUDIO_QUALITY }
        hook(resource, "isVipFee", emptyArray(), boolType, key) { _ -> false }
        hook(resource, "isFee", arrayOf(intType), boolType, key) { _ -> false }
        hook(resource, "isFee", arrayOf(intType, intType), boolType, key) { _ -> false }
        hook(resource, "getFlag", emptyArray(), intType, key) { chain ->
            val original = chain.proceed() as? Int ?: 0
            // 网盘歌曲保留原有标记；普通歌曲清掉限制位并放开全部高音质标记
            if ((original and 0x8) == 0) QUALITY_FLAG_MASK else (original or QUALITY_FLAG_MASK)
        }
        hook(song, "canShare", emptyArray(), boolType, key) { _ -> true }
        hook(song, "getFreeLevel", emptyArray(), intType, key) { _ -> MAX_AUDIO_QUALITY }

        // 最高音质可用标记：无损 / Hi-Res / 杜比 / 鲸云母带 / 鲸云音效 / 沉浸声 / vivid
        for (name in listOf("hasSQ", "hasHires", "hasJyMaster", "hasJyEffect", "hasImmersive", "hasVivid", "hasDolby")) {
            hook(song, name, emptyArray(), boolType, key) { _ -> true }
            hook("com.netease.cloudmusic.meta.MusicInfo", name, emptyArray(), boolType, key) { _ -> true }
        }
        // 三种枚举里最高音质到 vivid=5999000；全部按最高返回，音质列表与下载/播放判断才能看到最高档
        for (name in listOf("getMaxbr", "getPlayMaxbr", "getOriginMaxbr", "getOriginPlayMaxbr")) {
            hook(song, name, emptyArray(), intType, key) { _ -> MAX_AUDIO_QUALITY }
        }

        // 宿主在启动时会把「存档的音质/主题」按当前可用列表校验，不合格就写回默认值，
        // 导致重启后音质与装扮需要重新设置。这里阻止这次本地回写。
        hookQualityKeep()
        hookThemeResetGuard()
        hookThemeDefaultWriteGuard()
        hookThemePersistGuard()
        hookQualityDowngradeGuard()
    }

    /**
     * RN 页面（装扮中心 rn-skinlist、我的 rn-mymusic）的数据走 jsbridge 的
     * net.nativeRequest（o$c$c）/ net.apiRequest（o$e$b），回调参数是
     * core.webcache.vo.ApiResult(status, body, header, url)。
     * 在回调前按 url 改写 body，本地黑胶才能作用到这些 RN 页面。
     */
    /** UNM unblockSoundEffects：/usertool/sound/ 响应 code=200 时把 data 及其每个条目的 type 设为 1。 */
    private fun unblockSoundEffectTypes(body: String): String {
        val root = runCatching { JSONObject(body) }.getOrNull() ?: return body
        if (root.optInt("code", 0) != 200) return body
        var changed = false
        fun unlock(item: JSONObject) {
            if (item.has("type") && item.optInt("type", 0) != 1) { item.put("type", 1); changed = true }
        }
        when (val data = root.opt("data")) {
            is JSONArray -> for (i in 0 until data.length()) (data.opt(i) as? JSONObject)?.let(::unlock)
            is JSONObject -> unlock(data)
        }
        if (!changed) return body
        RuntimeDiagnostics.note("sound-effect.type-unlocked", "result", "changed=true")
        return root.toString()
    }

    /**
     * 宿主歌单页展示的是接口返回，不读 playlist_track 的本地补写行。
     * 打开歌单时把 dsh_local_add 中的原曲构造为接口歌曲对象，追加到 tracks/songs、trackIds、privileges。
     */
    private fun injectLocalAddedTracks(body: String, lowerUrl: String): String {
        val root = runCatching { JSONObject(body) }.getOrNull() ?: return body
        val container = root.optJSONObject("playlist") ?: root.optJSONObject("data") ?: root
        val songsKey = if (container.has("songs")) "songs" else "tracks"
        val songs = container.optJSONArray(songsKey) ?: return body
        val pid = container.optLong("id", 0L).takeIf { it > 0 }
            ?: Regex("(?:[?&]id=)(\\d+)").find(lowerUrl)?.groupValues?.getOrNull(1)?.toLongOrNull()
            ?: return body
        val dbFile = context.getDatabasePath("cloudmusic.db")
        if (!dbFile.exists()) return body
        val rows = ArrayList<JSONObject>()
        var db: SQLiteDatabase? = null
        try {
            db = SQLiteDatabase.openDatabase(dbFile.path, null, SQLiteDatabase.OPEN_READONLY)
            db.rawQuery(
                "SELECT t.* FROM playlist_track pt JOIN track t ON t.id=pt.track_id " +
                    "JOIN dsh_local_add d ON d.playlist_id=pt.playlist_id AND d.track_id=pt.track_id " +
                    "WHERE pt.playlist_id=? ORDER BY pt.track_order", arrayOf(pid.toString())
            ).use { c ->
                while (c.moveToNext()) {
                    val id = c.getLong(c.getColumnIndexOrThrow("id"))
                    val name = c.getString(c.getColumnIndexOrThrow("name")) ?: ""
                    val artists = runCatching {
                        JSONArray(c.getString(c.getColumnIndexOrThrow("artists")) ?: "[]")
                    }.getOrElse { JSONArray() }
                    val albumId = c.getLong(c.getColumnIndexOrThrow("album_id"))
                    val albumName = c.getString(c.getColumnIndexOrThrow("album_name")) ?: ""
                    val duration = c.getInt(c.getColumnIndexOrThrow("duration"))
                    val svg = JSONObject()
                        .put("id", id).put("name", name)
                        .put("ar", artists).put("artists", artists)
                        .put("dt", duration).put("duration", duration)
                    val album = JSONObject().put("id", albumId).put("name", albumName)
                    svg.put("al", album).put("album", JSONObject(album.toString()))
                    val extra = runCatching {
                        JSONObject(c.getString(c.getColumnIndexOrThrow("extra_info")) ?: "{}")
                    }.getOrDefault(JSONObject())
                    val pic = extra.optString("picUrl", "")
                    if (pic.isNotEmpty()) {
                        svg.put("picUrl", pic)
                        album.put("picUrl", pic)
                    }
                    val privilege = runCatching {
                        JSONObject(c.getString(c.getColumnIndexOrThrow("privilege_info")) ?: "{}")
                    }.getOrDefault(JSONObject())
                    privilege.put("st", 0).put("toast", false).put("cp", 1).put("subp", 1)
                    svg.put("privilege", privilege)
                    rows.add(svg)
                }
            }
        } catch (_: Throwable) {
        } finally {
            runCatching { db?.close() }
        }
        if (rows.isEmpty()) return body
        var changed = false
        val existing = HashSet<Long>()
        for (i in 0 until songs.length()) existing.add((songs.opt(i) as? JSONObject)?.optLong("id", 0L) ?: 0L)
        val privileges = root.optJSONArray("privileges") ?: container.optJSONArray("privileges")
        val trackIds = container.optJSONArray("trackIds")
        for (svg in rows) {
            val id = svg.getLong("id")
            if (existing.add(id)) {
                songs.put(svg); changed = true
                privileges?.put(svg.optJSONObject("privilege"))
                trackIds?.put(JSONObject().put("id", id))
            }
        }
        if (!changed) return body
        if (container.has("trackCount")) container.put("trackCount", songs.length())
        RuntimeDiagnostics.note("playlist.local-injected", "pid=$pid", "count=${rows.size}")
        return root.toString()
    }

    private fun hookRnApiResult() {
        val apiResult = ClassHelper.findClassIfExists(
            "com.netease.cloudmusic.core.webcache.vo.ApiResult", context.classLoader
        )
        if (apiResult == null) {
            RuntimeDiagnostics.note("rn.api-result", "class-missing", stage)
        } else {
            for (className in listOf(
                "com.netease.cloudmusic.core.jsbridge.rpc.handler.impl.o\$c\$c",
                "com.netease.cloudmusic.core.jsbridge.rpc.handler.impl.o\$e\$b",
            )) {
                val feature = "rn.api-result." + className.substringAfterLast('$')
                hookRaw(className, "a", arrayOf<Class<*>>(apiResult), null, feature) { chain ->
                    val black = SettingHelper.getInstance().isEnable(SettingHelper.black_key)
                    val gray = SettingHelper.getInstance().isEnable(SettingHelper.beauty_gray_key)
                    RuntimeDiagnostics.hit(feature, black || gray)
                    if (!black && !gray) return@hookRaw chain.proceed()
                    val result = chain.args.getOrNull(0) ?: return@hookRaw chain.proceed()
                    val body = runCatching {
                        apiResult.getMethod("getBody").invoke(result) as? String
                    }.getOrNull()
                    if (body.isNullOrEmpty()) return@hookRaw chain.proceed()
                    val url = runCatching {
                        apiResult.getMethod("getUrl").invoke(result) as? String
                    }.getOrNull()
                    val path = url?.lowercase() ?: ""
                    var patched = body
                    if (gray && (path.contains("playlist") || path.contains("song/detail")
                            || path.contains("chart") || body.contains("\"st\":"))) {
                        patched = rewriteGrayJson(patched)
                    }
                    if ((gray || black) && (path.contains("playlist/detail") || path.contains("playlist/track/all"))) {
                        patched = injectLocalAddedTracks(patched, path)
                    }
                    if ((gray || black) && path.contains("usertool/sound/")) {
                        patched = unblockSoundEffectTypes(patched)
                    }
                    // 本地黑胶：RN 页面（装扮中心 rn-skinlist / 我的 rn-mymusic）的响应不一定带可识别路径，
                    // 这里不依赖 url，直接按 JSON 内容判定；patchEntitlementJsonString 内部有快速关键词过滤。
                    if (black) {
                        patched = patchEntitlementJsonString(patched)
                    }
                    val changed = patched != body
                    recordRnUrl(feature, url ?: "unknown", changed)
                    recordJsonKeys(url, body)
                    if (!changed) return@hookRaw chain.proceed()
                    val rebuilt = runCatching {
                        val status = apiResult.getMethod("getStatus").invoke(result) as Int
                        val header = apiResult.getMethod("getHeader").invoke(result) as? java.util.Map<*, *>
                        val ctor = apiResult.getDeclaredConstructor(
                            Int::class.javaPrimitiveType, String::class.java,
                            java.util.Map::class.java, String::class.java
                        )
                        ctor.newInstance(status, patched, header, url)
                    }.getOrNull()
                    if (rebuilt != null) {
                        RuntimeDiagnostics.note("rn.api-result-patched", path.take(140), "changed=true")
                        chain.proceed(arrayOf(rebuilt))
                    } else {
                        chain.proceed()
                    }
                }
            }
        }
        hookRnWebCacheJson()
        hookRnResultBoundary()
    }

    /**
     * 部分 RN 页面的数据走 jsbridge 的 webcache 通道（o$d）：
     * n(network.retrofit.ApiResult) 返回 JSONObject，m(mj.b, JSONObject) 下发 JSONObject。
     * 这两个方法拿到的是已解析的 JSON，可以直接就地改写。
     */
    private fun hookRnWebCacheJson() {
        val retrofitResult = ClassHelper.findClassIfExists(
            "com.netease.cloudmusic.network.retrofit.ApiResult", context.classLoader
        )
        if (retrofitResult != null) {
            hookRaw(
                "com.netease.cloudmusic.core.jsbridge.rpc.handler.impl.o\$d", "n",
                arrayOf<Class<*>>(retrofitResult), JSONObject::class.java, "rn.webcache.n"
            ) { chain ->
                val black = SettingHelper.getInstance().isEnable(SettingHelper.black_key)
                RuntimeDiagnostics.hit("rn.webcache.n", black)
                val result = chain.proceed()
                if (!black) return@hookRaw result
                val json = result as? JSONObject ?: return@hookRaw result
                val changed = runCatching { patchEntitlementTree(json) }.getOrDefault(false)
                RuntimeDiagnostics.note(
                    "rn.webcache.n-json", "result",
                    "changed=" + changed + "; keys=" + jsonKeysHint(json)
                )
                recordJsonObjectKeys("webcache", json)
                debugRawJson("DolbyRawN", json)
                result
            }
        } else {
            RuntimeDiagnostics.note("rn.webcache.n", "class-missing", stage)
        }
        // o$d.m(NativeRpcMessage, JSONObject) 是 nefetch 真正下发结果的方法；
        // NativeRpcMessage 的混淆名随版本变化（9.5.0 为 mj.b，9.5.90 为 wg.b），按真实 result builder 识别。
        val messageClass = findRnMessageClass()
        if (messageClass != null) {
            hookRaw(
                "com.netease.cloudmusic.core.jsbridge.rpc.handler.impl.o\$d", "m",
                arrayOf<Class<*>>(messageClass, JSONObject::class.java), null, "rn.webcache.m"
            ) { chain ->
                val black = SettingHelper.getInstance().isEnable(SettingHelper.black_key)
                RuntimeDiagnostics.hit("rn.webcache.m", black)
                if (black) {
                    val json = chain.args.getOrNull(1) as? JSONObject
                    if (json != null) {
                        val changed = runCatching { patchEntitlementTree(json) }.getOrDefault(false)
                        RuntimeDiagnostics.note(
                            "rn.webcache.m-json", "result",
                            "changed=" + changed + "; keys=" + jsonKeysHint(json)
                        )
                        debugRawJson("DolbyRawM", json)
                    }
                }
                chain.proceed()
            }
        } else {
            RuntimeDiagnostics.note("rn.webcache.m", "message-class-missing", stage)
        }
    }

    /**
     * RN 原生桥的 NativeRpcMessage / NativeRpcResult 混淆名随宿主版本变化：
     * - 9.5.0（手机实测版本）：mj.b / mj.c，伴生类 mj.c$a，方法 l(mj.b, JSONObject)、o(mj.b, Object[])
     * - 9.5.90：wg.b / wg.c，伴生类 wg.c$a，方法 l(wg.b, JSONObject)、n(wg.b, Object[])
     * 不能只看 wg.b 是否存在（9.5.0 也有同名但无关的 wg.b），必须同时校验伴生类的 l 方法签名。
     */
    private fun findRnMessageClass(): Class<*>? {
        for ((companionName, messageName) in listOf(
            "mj.c\$a" to "mj.b",
            "wg.c\$a" to "wg.b",
        )) {
            val companion = ClassHelper.findClassIfExists(companionName, context.classLoader) ?: continue
            val message = ClassHelper.findClassIfExists(messageName, context.classLoader) ?: continue
            val hasResultBuilder = companion.declaredMethods.any { method ->
                method.name == "l" && method.parameterTypes.size == 2 &&
                    method.parameterTypes[0] == message &&
                    method.parameterTypes[1] == JSONObject::class.java
            }
            if (hasResultBuilder) return message
        }
        return null
    }

    /**
     * RN 原生桥的统一结果出口：
     * - l(NativeRpcMessage, JSONObject)：nativeRequest / apiRequest / nefetch 的成功响应；
     * - o/n(NativeRpcMessage, Object...)：nm.theme.refreshThemeInfo 等以事件对象返回的数据。
     * 装扮中心 rn-skinlist 通过 net.nativeRequest 拉取列表/详情；无论命中预取缓存还是直连，
     * 最终都经过这里构造 NativeRpcResult。在出口统一改写可同时覆盖两条分支。
     */
    private fun hookRnResultBoundary() {
        for ((companionName, messageName) in listOf(
            "mj.c\$a" to "mj.b",
            "wg.c\$a" to "wg.b",
        )) {
            val messageClass = ClassHelper.findClassIfExists(messageName, context.classLoader) ?: continue
            val companionClass = ClassHelper.findClassIfExists(companionName, context.classLoader) ?: continue
            val hasL = companionClass.declaredMethods.any { method ->
                method.name == "l" && method.parameterTypes.size == 2 &&
                    method.parameterTypes[0] == messageClass &&
                    method.parameterTypes[1] == JSONObject::class.java
            }
            if (!hasL) continue
            RuntimeDiagnostics.note("rn.bridge", "resolved", "$companionName / $messageName")
            hookRaw(
                companionName, "l",
                arrayOf<Class<*>>(messageClass, JSONObject::class.java), null, "rn.result.l"
            ) { chain ->
                val enabled = SettingHelper.getInstance().isEnable(SettingHelper.black_key)
                RuntimeDiagnostics.hit("rn.result.l", enabled)
                if (enabled) {
                    val data = chain.args.getOrNull(1) as? JSONObject
                    if (data != null) {
                        val rawDump = data.toString()
                        if (rawDump.length > 180) debugRawText("DolbyRawL", rawDump)
                        runCatching { patchDecorationApplyResponse(data) }
                        // 只处理 nativeRequest/apiRequest 的 RPC 包装对象；普通 RN 响应（如歌单）不做全量遍历。
                        val body = data.opt("body")
                        val interesting = when (body) {
                            is String -> EntitlementPatcher.mightContainPatchableFields(body)
                            is JSONObject -> EntitlementPatcher.mightContainPatchableFields(body.toString())
                            else -> false
                        }
                        if (interesting) {
                            val changed = runCatching { patchEntitlementTree(data) }.getOrDefault(false)
                            if (changed) {
                                RuntimeDiagnostics.note(
                                    "rn.result.l-patched", "result", "keys=" + jsonKeysHint(data)
                                )
                            }
                        }
                    }
                }
                chain.proceed()
            }
            // 事件参数方法在不同版本分别混淆为 n / o，按真实参数签名选择（第二参必须是 Object[]）。
            val eventMethod = companionClass.declaredMethods.firstOrNull { method ->
                method.name in listOf("n", "o") && method.parameterTypes.size == 2 &&
                    method.parameterTypes[0] == messageClass && method.parameterTypes[1].isArray
            }?.name
            if (eventMethod == null) {
                RuntimeDiagnostics.note("rn.result.event", "signature-missing", companionName)
            } else {
                val partsType: Class<*> = Array<Any>::class.java
                hookRaw(
                    companionName, eventMethod,
                    arrayOf<Class<*>>(messageClass, partsType), null, "rn.result.event"
                ) { chain ->
                    val enabled = SettingHelper.getInstance().isEnable(SettingHelper.black_key)
                    RuntimeDiagnostics.hit("rn.result.event", enabled)
                    if (enabled) {
                        val parts = chain.args.getOrNull(1) as? Array<*>
                        var changed = false
                        if (parts != null) {
                            for (part in parts) {
                                if (part is JSONObject || part is JSONArray) {
                                    if (runCatching { patchEntitlementTree(part) }.getOrDefault(false)) {
                                        changed = true
                                    }
                                }
                            }
                        }
                        if (changed) RuntimeDiagnostics.note("rn.result.event-patched", "result", "changed=true")
                    }
                    chain.proceed()
                }
            }
            return
        }
        RuntimeDiagnostics.note("rn.result", "bridge-not-found", stage)
    }

    private fun jsonKeysHint(json: JSONObject): String =
        runCatching { json.keys().asSequence().take(16).joinToString(",") }.getOrDefault("?")

    /** 临时诊断：分段输出 RN webcache 原始响应，定位挂件/播放器样式/主页动效的付费字段。 */
    private fun debugRawJson(tag: String, json: JSONObject) {
        runCatching { debugRawText(tag, json.toString()) }
    }

    /** 挂件/主页动效的列表权限改写后，真正应用时服务端仍返回权限错误；在 RN 边界把应用结果改为成功。 */
    private fun patchDecorationApplyResponse(data: JSONObject): Boolean {
        val enabled = SettingHelper.getInstance().isEnable(SettingHelper.black_key)
        if (!enabled) return false
        val body = data.opt("body") as? JSONObject ?: return false
        val url = data.optJSONObject("profile")?.optString("url", "")?.lowercase() ?: return false
        val code = body.optInt("code", 0)
        var changed = false
        if (code == 503 && url.contains("/eapi/pendant/user/set")) {
            body.put("code", 200)
            body.put("msg", "success")
            if (!body.has("data") || body.isNull("data")) body.put("data", JSONObject())
            changed = true
        }
        if (code == 1002 && url.contains("/eapi/vipauth/app/interests/auth/set")) {
            body.put("code", 200)
            body.put("message", "success")
            if (!body.has("data") || body.isNull("data")) body.put("data", JSONObject())
            changed = true
        }
        if (changed) RuntimeDiagnostics.note("decor.apply-spoofed", "result", "url=${url.take(100)}; code=$code->200")
        return changed
    }

    private fun debugRawText(tag: String, text: String) {
        runCatching {
            val limit = minOf(text.length, 18000)
            var offset = 0
            while (offset < limit) {
                val end = minOf(offset + 2800, limit)
                android.util.Log.i(tag, text.substring(offset, end))
                offset = end
            }
            android.util.Log.i(tag, "END length=$limit total=${text.length}")
        }
    }

    /** webcache 通道没有 url，只能记录 data 的字段名。 */
    private fun recordJsonObjectKeys(tag: String, json: JSONObject) {
        val sb = StringBuilder()
        sb.append("top=").append(json.keys().asSequence().take(10).joinToString(","))
        when (val data = json.opt("data")) {
            is JSONObject -> sb.append("; data=")
                .append(data.keys().asSequence().take(10).joinToString(","))
            is JSONArray -> {
                sb.append("; len=").append(data.length())
                (data.opt(0) as? JSONObject)?.let { first ->
                    sb.append("; item0=").append(first.keys().asSequence().take(10).joinToString(","))
                }
            }
        }
        RuntimeDiagnostics.note("rn.keys." + tag, "result", sb.toString())
    }

    /** 保留最近若干条 RN 接口，供诊断页一次看全。 */
    private fun recordRnUrl(tag: String, url: String, changed: Boolean) {
        val short = runCatching {
            val path = url.substringAfter("://").substringAfter('/', "")
            if (path.isEmpty()) url.take(80) else path.take(80)
        }.getOrDefault(url.take(80))
        synchronized(recentRnUrls) {
            if (recentRnUrls.size >= 10) recentRnUrls.removeFirst()
            recentRnUrls.addLast(short + "|" + if (changed) "1" else "0")
            // 诊断页每条 detail 只保留 350 字，因此拆成独立条目，避免互相覆盖
            recentRnUrls.forEachIndexed { index, value ->
                RuntimeDiagnostics.note("rn.url.$index", tag, value)
            }
        }
    }

    /** 记录响应 JSON 的字段名（只记键名，不含内容），用于确认接口结构。 */
    private fun recordJsonKeys(url: String?, body: String) {
        val json = runCatching { JSONObject(body) }.getOrNull() ?: return
        val path = url?.substringAfter("?")?.let { url.substringBefore("?") } ?: ""
        val tag = runCatching {
            val segments = path.substringAfter("://").split('/').filter { it.isNotEmpty() }
            if (segments.size >= 2) segments[segments.size - 2] else "api"
        }.getOrDefault("api")
        val sb = StringBuilder()
        sb.append("top=").append(json.keys().asSequence().take(10).joinToString(","))
        when (val data = json.opt("data")) {
            is JSONObject -> sb.append("; data=")
                .append(data.keys().asSequence().take(10).joinToString(","))
            is JSONArray -> {
                sb.append("; len=").append(data.length())
                (data.opt(0) as? JSONObject)?.let { first ->
                    sb.append("; item0=").append(first.keys().asSequence().take(10).joinToString(","))
                }
            }
        }
        RuntimeDiagnostics.note("rn.keys." + tag, "result", sb.toString())
    }

    /**
     * VersionUpgradeTask 在每次启动时调用 ThemeConfig.updateDefaultThemeId()，
     * 把存档的 current_theme 改回默认皮肤，于是重启后装扮恢复原样。
     * 该方法只有这一处调用点，本地黑胶开启时直接跳过。
     */
    private fun hookThemeDefaultWriteGuard() {
        hookRaw(
            "com.netease.cloudmusic.theme.core.ThemeConfig", "updateDefaultThemeId",
            arrayOf(intType), null, "theme.keep-default"
        ) { chain ->
            val enabled = SettingHelper.getInstance().isEnable(SettingHelper.black_key)
            RuntimeDiagnostics.hit("theme.keep-default", enabled)
            if (enabled) null else chain.proceed()
        }
    }

    /**
     * 音质设置写入：en0.d.c(settingType, quality, byUser) 把档位写回
     * playQuality / wifiPlayQuality / downloadQuality / *ForPayed 等键。
     * 启动时的自动降档/自动切档 byUser=false 会覆盖用户选择；本地黑胶开启时先执行再恢复原值。
     */
    private fun hookQualityDowngradeGuard() {
        val qualityClass = ClassHelper.findClassIfExists(
            "com.netease.cloudmusic.meta.player.MusicAudioQuality", context.classLoader
        )
        val settingType = ClassHelper.findClassIfExists(
            "com.netease.cloudmusic.meta.player.MusicAudioQualitySettingType", context.classLoader
        )
        if (qualityClass == null || settingType == null) {
            RuntimeDiagnostics.note("quality.keep.setter", "class-missing", stage)
            return
        }
        hookRaw(
            "en0.d", "c", arrayOf<Class<*>>(settingType, qualityClass, boolType),
            null, "quality.keep.setter"
        ) { chain ->
            val enabled = SettingHelper.getInstance().isEnable(SettingHelper.black_key)
            RuntimeDiagnostics.hit("quality.keep.setter", enabled)
            if (!enabled) return@hookRaw chain.proceed()
            val byUser = chain.args.getOrNull(2) as? Boolean ?: false
            if (byUser) return@hookRaw chain.proceed()
            val typeName = chain.args.getOrNull(0)?.toString() ?: ""
            val key = when {
                typeName.contains("PLAY_WIFI") && typeName.contains("PAYED") -> "wifiPlayQualityForPayed"
                typeName.contains("PLAY_WIFI") -> "wifiPlayQuality"
                typeName.contains("PAYED") && typeName.contains("WIFI") -> "wifiPlayQualityForPayed"
                typeName.contains("PAYED") -> "playQualityForPayed"
                typeName.contains("DOWNLOAD") -> "downloadQuality"
                typeName.contains("PLAY_4G") || typeName.contains("PLAY") -> "playQuality"
                else -> null
            }
            val stored = if (key != null) readHostQuality(key) else null
            val result = chain.proceed()
            if (key != null && stored != null) {
                restoreHostQuality(mapOf(key to stored))
                RuntimeDiagnostics.note("quality.keep.setter-restored", key, "keep=$stored")
            }
            result
        }
    }

    /**
     * 音质：宿主 lg2.h 读取 playQuality / wifiPlayQuality 时，会用当前可用音质列表校验存档值，
     * 不在列表内就把更低的默认值写回 SharedPreferences（com.netease.cloudmusic.utils.l3.a()）。
     * 本地黑胶放开音质上限后，存档值本身是有效的，回写只会丢失用户设置，因此这里保留存档值。
     */
    private fun hookQualityKeep() {
        val qualityKeys = listOf(
            "playQuality", "wifiPlayQuality", "downloadQuality",
            "playQualityForPayed", "wifiPlayQualityForPayed"
        )
        hookRaw("lg2.h", "O", arrayOf(boolType), intType, "quality.keep.read") { chain ->
            val enabled = SettingHelper.getInstance().isEnable(SettingHelper.black_key)
            RuntimeDiagnostics.hit("quality.keep.read", enabled)
            val isWifi = chain.args.getOrNull(0) as? Boolean ?: false
            val stored = if (enabled) readHostQuality(if (isWifi) "wifiPlayQuality" else "playQuality") else null
            if (stored != null) stored else chain.proceed()
        }
        hookRaw("lg2.h", "H", emptyArray(), intType, "quality.keep.download") { chain ->
            val enabled = SettingHelper.getInstance().isEnable(SettingHelper.black_key)
            RuntimeDiagnostics.hit("quality.keep.download", enabled)
            val stored = if (enabled) readHostQuality("downloadQuality") else null
            if (stored != null) stored else chain.proceed()
        }
        hookRaw("lg2.h", "Q", arrayOf(boolType), intType, "quality.keep.payed") { chain ->
            val enabled = SettingHelper.getInstance().isEnable(SettingHelper.black_key)
            RuntimeDiagnostics.hit("quality.keep.payed", enabled)
            val isWifi = chain.args.getOrNull(0) as? Boolean ?: false
            val stored = if (enabled) {
                readHostQuality(if (isWifi) "wifiPlayQualityForPayed" else "playQualityForPayed")
                    ?: readHostQuality(if (isWifi) "wifiPlayQuality" else "playQuality")
            } else null
            if (stored != null) stored else chain.proceed()
        }
        hookRaw(
            "lg2.h", "l", arrayOf(intType, intType, IntArray::class.java, boolType),
            intType, "quality.keep.normalize"
        ) { chain ->
            val enabled = SettingHelper.getInstance().isEnable(SettingHelper.black_key)
            RuntimeDiagnostics.hit("quality.keep.normalize", enabled)
            val before: Map<String, Int> = if (enabled) {
                qualityKeys.mapNotNull { k -> readHostQuality(k)?.let { k to it } }.toMap()
            } else {
                emptyMap()
            }
            val result = chain.proceed()
            if (before.isNotEmpty()) restoreHostQuality(before)
            result
        }
    }

    /**
     * 装扮：ThemeConfig.checkIfNeedResetTheme() 比较存档的 current_theme 与
     * ResourceRouter.getThemeId()（实际加载到的主题资源），不一致就 post ThemeConfig$1
     * 执行 ResourceRouter.reset() 并广播 CHANGED_THEME，等于把装扮还原成默认皮肤。
     * 付费主题在本地黑胶下没有可加载的资源，这个判断每次冷启动都会命中，因此直接跳过。
     */
    private fun hookThemeResetGuard() {
        hookRaw(
            "com.netease.cloudmusic.theme.core.ThemeConfig", "checkIfNeedResetTheme",
            emptyArray(), null, "theme.keep"
        ) { chain ->
            val enabled = SettingHelper.getInstance().isEnable(SettingHelper.black_key)
            RuntimeDiagnostics.hit("theme.keep", enabled)
            if (enabled) null else chain.proceed()
        }
    }

    /** 读取宿主当前存档的 themeId（与主题资源实际可加载性无关）。 */
    private fun persistedThemeId(): Int = runCatching {
        val cls = ClassHelper.findClassIfExists(
            "com.netease.cloudmusic.theme.core.ThemeConfig", context.classLoader
        ) ?: return -1
        cls.getDeclaredMethod("getCurrentThemeId").invoke(null) as? Int ?: -1
    }.getOrDefault(-1)

    /** 存档的 themeId 是否对应一个真实存在于宿主私有目录的已下载皮肤。 */
    private fun hasDownloadedThemeFile(themeId: Int): Boolean {
        if (themeId <= 0) return false
        return runCatching {
            val cls = ClassHelper.findClassIfExists(
                "com.netease.cloudmusic.theme.core.ThemeConfig", context.classLoader
            ) ?: return false
            val path = cls.getDeclaredMethod("getCustomThemePath", longType)
                .invoke(null, themeId.toLong()) as? String ?: return false
            java.io.File(path).isFile
        }.getOrDefault(false)
    }

    /**
     * 主题存档保护：
     * 1. 应用付费皮肤时，ThemeInfo 的 isVip/isRedPlus getter 被改为 false，宿主会把 prev_vip/prev_svip
     *    存成 false，重启后不加载已下载的 VIP 主题。用改写前记录的原始类型修正存档参数。
     * 2. 冷启动时宿主发现当前会员主题不可用，会把 current_theme 写回 -1 并 reset 主题资源。
     *    只拦截“存档里已有真实下载文件、且不是 ThemeAgent 正在主动切换主题”时的回退写入与 reset。
     */
    private fun hookThemePersistGuard() {
        val cls = "com.netease.cloudmusic.theme.core.ThemeConfig"
        val update6 = arrayOf<Class<*>>(intType, intType, String::class.java, intType, boolType, boolType)
        hookRaw(cls, "updateCurrentThemeIdAndPrevThemeInfo", update6, null, "theme.persist.update6") { chain ->
            val enabled = SettingHelper.getInstance().isEnable(SettingHelper.black_key)
            RuntimeDiagnostics.hit("theme.persist.update6", enabled)
            if (enabled) {
                val args = chain.args
                val themeId = args.getOrNull(0) as? Int ?: -1
                val oldThemeId = persistedThemeId()
                if (themeId <= 0 && oldThemeId > 0 && hasDownloadedThemeFile(oldThemeId)
                    && System.currentTimeMillis() > themeSwitchGuardUntil
                ) {
                    RuntimeDiagnostics.note(
                        "theme.persist.auto-reset-blocked", "old=${oldThemeId}", "requestedThemeId=$themeId"
                    )
                    return@hookRaw null
                }
                // 界面为了绕过会员限制把 ThemeInfo 的 isVip/isRedPlus 返回 false，
                // 但宿主写存档时会用同一 getter 得到 false，导致重启后不加载已下载的 VIP 主题。
                // 这里用改写前的原始标记覆盖存档里的 prev_vip / prev_svip。
                val originalFlags = themeOriginalVipFlags[themeId]
                if (originalFlags != null && args.size >= 6) {
                    val wantVip = (originalFlags and 1) != 0
                    val wantSvip = (originalFlags and 2) != 0
                    val currentVip = args[4] as? Boolean ?: false
                    val currentSvip = args[5] as? Boolean ?: false
                    if (wantVip != currentVip || wantSvip != currentSvip) {
                        val rewritten = args.toMutableList()
                        rewritten[4] = wantVip
                        rewritten[5] = wantSvip
                        RuntimeDiagnostics.note(
                            "theme.persist.vip-kept", "themeId=$themeId",
                            "prevVip=$wantVip; prevSvip=$wantSvip"
                        )
                        return@hookRaw chain.proceed(rewritten.toTypedArray())
                    }
                }
            }
            chain.proceed()
        }
        val update4 = arrayOf<Class<*>>(intType, intType, String::class.java, intType)
        hookRaw(cls, "updateCurrentThemeIdAndPrevThemeInfo", update4, null, "theme.persist.update4") { chain ->
            val enabled = SettingHelper.getInstance().isEnable(SettingHelper.black_key)
            RuntimeDiagnostics.hit("theme.persist.update4", enabled)
            chain.proceed()
        }
        hookRaw(
            "com.netease.cloudmusic.theme.core.ResourceRouter", "reset",
            emptyArray(), null, "theme.persist.router-reset"
        ) { chain ->
            val enabled = SettingHelper.getInstance().isEnable(SettingHelper.black_key)
            RuntimeDiagnostics.hit("theme.persist.router-reset", enabled)
            if (enabled) {
                val storedThemeId = persistedThemeId()
                if (storedThemeId > 0 && hasDownloadedThemeFile(storedThemeId)
                    && System.currentTimeMillis() > themeSwitchGuardUntil
                ) {
                    RuntimeDiagnostics.note(
                        "theme.persist.reload-blocked", "themeId=$storedThemeId", "cold-start reset skipped"
                    )
                    return@hookRaw null
                }
            }
            chain.proceed()
        }
    }

    /** 宿主音质存档（com.netease.cloudmusic.utils.l3.a()） */
    @Volatile private var hostPrefsMethod: java.lang.reflect.Method? = null
    @Volatile private var hostPrefsResolved = false

    private fun hostPrefs(): android.content.SharedPreferences? {
        if (!hostPrefsResolved) {
            synchronized(this) {
                if (!hostPrefsResolved) {
                    hostPrefsMethod = runCatching {
                        ClassHelper.findClassIfExists(
                            "com.netease.cloudmusic.utils.l3", context.classLoader
                        )?.getDeclaredMethod("a")?.also { it.isAccessible = true }
                    }.getOrNull()
                    hostPrefsResolved = true
                }
            }
        }
        return try {
            hostPrefsMethod?.invoke(null) as? android.content.SharedPreferences
        } catch (_: Throwable) {
            null
        }
    }

    private fun readHostQuality(key: String): Int? =
        runCatching { hostPrefs()?.getInt(key, -1) }.getOrNull()?.takeIf { it > 0 }

    private fun restoreHostQuality(values: Map<String, Int>) {
        val prefs = hostPrefs() ?: return
        val editor = prefs.edit()
        for ((key, value) in values) editor.putInt(key, value)
        runCatching { editor.apply() }
    }

    private fun hookThemeRecreate() {
        val themeInfo = ClassHelper.findClassIfExists(
            "com.netease.cloudmusic.theme.core.ThemeInfo", context.classLoader
        ) ?: return
        val feature = "theme.recreate"
        hookRaw(
            "com.netease.cloudmusic.theme.core.ThemeAgent", "sendChangeThemeCommand",
            arrayOf<Class<*>>(themeInfo, boolType, boolType), null, feature
        ) { chain ->
            val enabled = SettingHelper.getInstance().isEnable(SettingHelper.black_key)
            RuntimeDiagnostics.hit(feature, enabled)
            // 保留调用方原始参数：第三参控制会员权益主题状态同步事件，
            // 强制改成 true 会跳过该同步，装扮中心选中态可能不刷新。
            themeSwitchGuardUntil = System.currentTimeMillis() + 3000L
            chain.proceed()
        }
    }

    /**
     * 装扮中心由 JS 通过 nm.theme.* 把 themeInfo 原样传回原生层解析。
     * 即使列表响应来自某个未覆盖的通道，也在 parseThemeInfo 入口清理一次付费标记，
     * 确保后续下载/切换拿到的 ThemeInfo 不再被标记为会员专享。
     */
    private fun hookThemeInfoParse() {
        val feature = "theme.parse-info"
        hookRaw(
            "com.netease.cloudmusic.theme.core.ThemeInfo", "parseThemeInfo",
            arrayOf<Class<*>>(JSONObject::class.java), null, feature
        ) { chain ->
            val enabled = SettingHelper.getInstance().isEnable(SettingHelper.black_key)
            RuntimeDiagnostics.hit(feature, enabled)
            if (enabled) {
                try {
                    val json = chain.args.getOrNull(0) as? JSONObject
                    if (json != null) {
                        val changed = runCatching { patchEntitlementTree(json) }.getOrDefault(false)
                        if (changed) RuntimeDiagnostics.note("theme.parse-info-patched", "result", "changed=true")
                        val themeId = json.optLong("id", 0L).toInt()
                        if (themeId > 0) {
                            val originalForVip = json.optBoolean(EntitlementPatcher.META_ORIGINAL_FOR_VIP, false)
                            val originalRedPlus = json.optBoolean(EntitlementPatcher.META_ORIGINAL_RED_PLUS, false)
                            if (originalForVip || originalRedPlus) {
                                var flags = 0
                                if (originalForVip) flags = flags or 1
                                if (originalRedPlus) flags = flags or 2
                                themeOriginalVipFlags[themeId] = flags
                            }
                        }
                    }
                } catch (_: Throwable) {
                }
            }
            chain.proceed()
        }
    }

    private fun hookThemeDownloadDiagnostics() {
        val themeInfo = ClassHelper.findClassIfExists(
            "com.netease.cloudmusic.theme.core.ThemeInfo", context.classLoader
        ) ?: return
        val feature = "theme.url"
        hookRaw("com.netease.cloudmusic.theme.core.ThemeInfo", "getUrl", emptyArray(), String::class.java, feature) { chain ->
            val enabled = SettingHelper.getInstance().isEnable(SettingHelper.black_key)
            RuntimeDiagnostics.hit(feature, enabled)
            val result = chain.proceed() as? String
            if (enabled) {
                RuntimeDiagnostics.note(
                    "theme.url-result", "result",
                    "length=${result?.length ?: -1}; empty=${result.isNullOrEmpty()}"
                )
            }
            result
        }
        val downloadFeature = "theme.download"
        hookRaw(
            "com.netease.cloudmusic.theme.core.ThemeAgent", "downloadTheme",
            arrayOf<Class<*>>(themeInfo, boolType), null, downloadFeature
        ) { chain ->
            val enabled = SettingHelper.getInstance().isEnable(SettingHelper.black_key)
            RuntimeDiagnostics.hit(downloadFeature, enabled)
            if (enabled) {
                try {
                    val info = chain.args.getOrNull(0)
                    if (info != null) {
                        val id = invokeLongGetter(info, "getId")
                        val url = info.javaClass.getMethod("getUrl").invoke(info) as? String
                        RuntimeDiagnostics.note(
                            "theme.download-info", "info",
                            "id=$id; urlLength=${url?.length ?: -1}"
                        )
                    }
                } catch (_: Throwable) {
                }
            }
            chain.proceed()
        }
    }

    private fun hookPrivilegeParsers() {
        val user = "com.netease.cloudmusic.meta.virtual.UserPrivilege"

        // fromJson(JSONObject)：接口返回的用户会员信息，数据在 data 字段内
        val feature = "UserPrivilege.fromJson"
        hookRaw(user, "fromJson", arrayOf(JSONObject::class.java), null, feature) { chain ->
            val enabled = SettingHelper.getInstance().isEnable(SettingHelper.black_key)
            RuntimeDiagnostics.hit(feature, enabled)
            if (!enabled) {
                chain.proceed()
            } else {
                var injected = false
                val json = chain.args.getOrNull(0) as? JSONObject
                if (json != null && json.optInt("code") == 200) {
                    val data = json.optJSONObject("data")
                    if (data != null && shouldInjectUserId(data.optLong("userId", -1L))) {
                        try {
                            injectPrivilegeJson(data)
                            injected = true
                        } catch (_: Throwable) {
                        }
                    }
                }
                val result = chain.proceed()
                if (injected && result != null) applyPrivilegePatch(result)
                result
            }
        }

        // fromJsonForProfileList(JSONObject, long)：资料列表中的用户权限，JSON 为 data 本体
        val profileFeature = "UserPrivilege.fromJsonForProfileList"
        hookRaw(user, "fromJsonForProfileList",
            arrayOf(JSONObject::class.java, longType), null, profileFeature) { chain ->
            val enabled = SettingHelper.getInstance().isEnable(SettingHelper.black_key)
            RuntimeDiagnostics.hit(profileFeature, enabled)
            val uid = (chain.args.getOrNull(1) as? Number)?.toLong()
            if (!enabled || uid == null || !isCurrentUserId(uid)) {
                chain.proceed()
            } else {
                var injected = false
                val json = chain.args.getOrNull(0) as? JSONObject
                if (json != null) {
                    try {
                        injectProfileListJson(json)
                        injected = true
                    } catch (_: Throwable) {
                    }
                }
                val result = chain.proceed()
                if (injected && result != null) applyPrivilegePatch(result)
                result
            }
        }

        // Moshi/DO 路径的资料列表权限
        val doClass = ClassHelper.findClassIfExists(
            "com.netease.cloudmusic.meta.response.UserPrivilegeDO", context.classLoader
        )
        if (doClass != null) {
            val doFeature = "UserPrivilegeDO.fromJsonForProfileList"
            hookRaw("com.netease.cloudmusic.meta.response.UserPrivilegeDO", "fromJsonForProfileList",
                arrayOf(doClass, longType), null, doFeature) { chain ->
                val enabled = SettingHelper.getInstance().isEnable(SettingHelper.black_key)
                RuntimeDiagnostics.hit(doFeature, enabled)
                val uid = (chain.args.getOrNull(1) as? Number)?.toLong()
                val result = chain.proceed()
                if (enabled && uid != null && isCurrentUserId(uid) && result != null) {
                    applyPrivilegePatch(result)
                }
                result
            }
        } else {
            RuntimeDiagnostics.note("UserPrivilegeDO.fromJsonForProfileList", "class-missing", stage)
        }
    }

    private fun injectPrivilegeJson(data: JSONObject) {
        val expire = futureExpire()
        val associator = data.optJSONObject("associator") ?: JSONObject().also {
            data.put("associator", it)
        }
        associator.put("expireTime", expire)
        associator.put("vipCode", BLACK_VIP_CODE)
        associator.put("isSign", true)
        associator.put("isSignIap", true)
        associator.put("vipLevel", VIP_LEVEL)

        val musicPackage = data.optJSONObject("musicPackage") ?: JSONObject().also {
            data.put("musicPackage", it)
        }
        musicPackage.put("expireTime", expire)
        musicPackage.put("vipCode", MUSIC_PACKAGE_CODE)
        musicPackage.put("isSign", true)
        musicPackage.put("isSignIap", true)

        data.put("redVipAnnualCount", 1)
        data.put("redVipLevel", VIP_LEVEL)

        // 黑胶 SVIP：vipCode=300，等级同为最高档；写入 isSign/isSignIap 让 isSignSVip 也为 true
        val redPlus = data.optJSONObject("redplus") ?: JSONObject().also {
            data.put("redplus", it)
        }
        redPlus.put("vipCode", SVIP_VIP_CODE)
        redPlus.put("expireTime", expire)
        redPlus.put("vipLevel", VIP_LEVEL)
        redPlus.put("isSign", true)
        redPlus.put("isSignIap", true)
        redPlus.put("isSignDeduct", true)
        redPlus.put("isSignIapDeduct", true)
    }

    private fun injectProfileListJson(json: JSONObject) {
        val associator = json.optJSONObject("associator") ?: JSONObject().also {
            json.put("associator", it)
        }
        associator.put("rights", true)
        val musicPackage = json.optJSONObject("musicPackage") ?: JSONObject().also {
            json.put("musicPackage", it)
        }
        musicPackage.put("rights", true)
        json.put("redVipAnnualCount", 1)
        json.put("redVipLevel", VIP_LEVEL)

        val redPlus = json.optJSONObject("redplus") ?: JSONObject().also {
            json.put("redplus", it)
        }
        redPlus.put("rights", true)
        redPlus.put("vipCode", SVIP_VIP_CODE)
        redPlus.put("vipLevel", VIP_LEVEL)
        redPlus.put("isSign", true)
        redPlus.put("isSignIap", true)
        redPlus.put("isSignDeduct", true)
        redPlus.put("isSignIapDeduct", true)
    }

    /** 解析完成后补齐所有派生字段，覆盖 UI 对字段/方法的直接读取。 */
    private fun applyPrivilegePatch(obj: Any) {
        val expire = futureExpire()
        setPrivilegeField(obj, "setBlackVipType", intType, BLACK_VIP_CODE)
        setPrivilegeField(obj, "setBlackVipExpireTime", longType, expire)
        setPrivilegeField(obj, "setSignBlackVip", boolType, true)
        setPrivilegeField(obj, "setSignIAPBlackVip", boolType, true)
        setPrivilegeField(obj, "setMusicPackageType", intType, MUSIC_PACKAGE_CODE)
        setPrivilegeField(obj, "setMusicPackageExpireTime", longType, expire)
        setPrivilegeField(obj, "setSignMusicPackage", boolType, true)
        setPrivilegeField(obj, "setSignIAPMusicPackage", boolType, true)
        setPrivilegeField(obj, "setRedVipAnnualCount", intType, 1)
        setPrivilegeField(obj, "setRedVipLevel", intType, VIP_LEVEL)
        setPrivilegeField(obj, "setSignSVIP", boolType, true)
        setPrivilegeField(obj, "setSignIAPSVIP", boolType, true)
        setPrivilegeField(obj, "setBlackVipRightsForProfileList", boolType, true)
        setPrivilegeField(obj, "setMusicPackageRightsForProfileList", boolType, true)
        val redPlusClass = ClassHelper.findClassIfExists(
            "com.netease.cloudmusic.meta.virtual.RedPlus", context.classLoader
        ) ?: return
        val redPlus = buildSvipRedPlus(redPlusClass) ?: return
        try {
            obj.javaClass.getMethod("setRedPlus", redPlusClass).invoke(obj, redPlus)
            svipRedPlusCache = redPlus
        } catch (_: Throwable) {
        }
    }

    private fun ensureSvipRedPlus(redPlusClass: Class<*>): Any? {
        svipRedPlusCache?.let { return it }
        synchronized(this) {
            svipRedPlusCache?.let { return it }
            val redPlus = buildSvipRedPlus(redPlusClass) ?: return null
            svipRedPlusCache = redPlus
            return redPlus
        }
    }

    private fun buildSvipRedPlus(redPlusClass: Class<*>): Any? {
        return try {
            val ctor = redPlusClass.getDeclaredConstructor()
            ctor.isAccessible = true
            val redPlus = ctor.newInstance()
            redPlusClass.getMethod("setVipCode", intType).invoke(redPlus, SVIP_VIP_CODE)
            redPlusClass.getMethod("setVipLevel", intType).invoke(redPlus, VIP_LEVEL)
            redPlusClass.getMethod("setExpireTime", longType).invoke(redPlus, futureExpire())
            try {
                redPlusClass.getMethod("setSign", boolType).invoke(redPlus, true)
                redPlusClass.getMethod("setSignIap", boolType).invoke(redPlus, true)
                redPlusClass.getMethod("setSignDeduct", boolType).invoke(redPlus, true)
                redPlusClass.getMethod("setSignIapDeduct", boolType).invoke(redPlus, true)
            } catch (_: Throwable) {
            }
            redPlus
        } catch (_: Throwable) {
            null
        }
    }

    private fun setPrivilegeField(obj: Any, methodName: String, paramType: Class<*>, value: Any?) {
        try {
            obj.javaClass.getMethod(methodName, paramType).invoke(obj, value)
        } catch (_: Throwable) {
        }
    }

    // ==================== 通用 Hook 辅助 ====================

    private fun hook(
        className: String,
        methodName: String,
        paramTypes: Array<Class<*>>,
        returnType: Class<*>,
        key: String,
        onlyCurrentUser: Boolean = false,
        value: (XposedInterface.Chain) -> Any?,
    ) {
        val suffix = if (paramTypes.isEmpty()) "" else "(${paramTypes.size})"
        val feature = className.substringAfterLast('.') + "." + methodName + suffix
        hookRaw(className, methodName, paramTypes, returnType, feature) { chain ->
            val enabled = SettingHelper.getInstance().isEnable(key) &&
                (!onlyCurrentUser || isCurrentUserPrivilege(chain.thisObject))
            RuntimeDiagnostics.hit(feature, enabled)
            if (enabled) value(chain) else chain.proceed()
        }
    }

    private fun hookRaw(
        className: String,
        methodName: String,
        paramTypes: Array<Class<*>>,
        returnType: Class<*>?,
        feature: String,
        handler: (XposedInterface.Chain) -> Any?,
    ) {
        val clazz = ClassHelper.findClassIfExists(className, context.classLoader)
        if (clazz == null) {
            RuntimeDiagnostics.note(feature, "class-missing", stage)
            return
        }
        val method = try {
            clazz.getDeclaredMethod(methodName, *paramTypes).also { it.isAccessible = true }
        } catch (e: Throwable) {
            RuntimeDiagnostics.note(feature, "signature-missing", stage)
            return
        }
        if (returnType != null && method.returnType != returnType) {
            RuntimeDiagnostics.note(feature, "return-mismatch", "$stage; ${method.returnType.name}")
            return
        }
        val token = method.toGenericString() + "@" + System.identityHashCode(clazz.classLoader)
        if (registered.putIfAbsent(token, true) != null) return
        try {
            module.hook(method).intercept(object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? = handler(chain)
            })
            val deoptimized = runCatching { module.deoptimize(method) }.getOrDefault(false)
            RuntimeDiagnostics.note(feature, "registered", "$stage; deoptimized=$deoptimized")
        } catch (e: Throwable) {
            registered.remove(token)
            RuntimeDiagnostics.note(feature, "hook-error", "$stage; ${e.javaClass.simpleName}")
        }
    }

    private fun isCurrentUserPrivilege(obj: Any?): Boolean {
        if (obj == null) return false
        val uid = try {
            val field = userIdField ?: obj.javaClass.getDeclaredField("userId").also {
                it.isAccessible = true
                userIdField = it
            }
            field.getLong(obj)
        } catch (_: Throwable) {
            return false
        }
        return isCurrentUserId(uid)
    }

    private fun isCurrentUserId(uid: Long): Boolean {
        if (uid <= 0) return false
        return currentUserId()?.let { it == uid } ?: false
    }

    /** 部分接口的 privilege JSON 可能不带 userId；已登录时按当前用户处理。 */
    private fun shouldInjectUserId(uid: Long): Boolean {
        val current = currentUserId() ?: return false
        return uid <= 0L || uid == current
    }

    private fun currentUserId(): Long? {
        return try {
            val prefs = context.getSharedPreferences(HOST_PREFS, Context.MODE_PRIVATE)
            val raw = try {
                prefs.getString(USER_ID_KEY, null)
            } catch (_: Throwable) {
                prefs.all[USER_ID_KEY]?.toString()
            }
            raw?.trim()?.toLongOrNull()
        } catch (_: Throwable) {
            null
        }
    }

    private fun futureExpire(): Long = System.currentTimeMillis() + ONE_YEAR_MS
}
