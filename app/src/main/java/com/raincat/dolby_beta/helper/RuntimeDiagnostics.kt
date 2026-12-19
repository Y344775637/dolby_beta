package com.raincat.dolby_beta.helper

import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.util.Log
import com.raincat.dolby_beta.BuildConfig
import com.raincat.dolby_beta.utils.Tools
import io.github.libxposed.api.XposedModule
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/** Distinguishes installed hooks from actual invocations. Never logs song URLs, cookies or account data. */
object RuntimeDiagnostics {
    private data class State(var status: String, var detail: String, val hits: AtomicLong = AtomicLong(0), var active: Boolean? = null)
    private val states = ConcurrentHashMap<String, State>()
    @Volatile private var module: XposedModule? = null

    fun bind(value: XposedModule, process: String) {
        module = value
        note("module", "loaded", "${BuildConfig.VERSION_NAME}; process=$process")
    }

    fun note(feature: String, status: String, detail: String = "") {
        val state = states.computeIfAbsent(feature) { State(status, detail) }
        val changed: Boolean
        synchronized(state) {
            changed = state.status != status || state.detail != detail || state.hits.get() == 0L
            state.status = status
            state.detail = detail.take(350)
        }
        if (changed) emit("$feature status=$status ${detail.take(350)}")
    }

    fun hit(feature: String, enabled: Boolean) {
        val state = states.computeIfAbsent(feature) { State("invoked", "") }
        val count = state.hits.incrementAndGet()
        var changed = false
        synchronized(state) {
            if (state.active != enabled) { state.active = enabled; changed = true }
            state.status = "invoked"
        }
        if (count == 1L || changed) emit("$feature hit=$count enabled=$enabled")
    }

    private fun emit(message: String) {
        try { module?.log(Log.INFO, "DolbyStatus", message) }
        catch (_: Throwable) { Log.i("DolbyStatus", message) }
    }

    fun snapshot(context: Context): String = buildString {
        append("模块: ${BuildConfig.VERSION_NAME}\n")
        append("进程: ${Tools.getCurrentProcessName(context)}\n")
        val host = runCatching { context.packageManager.getPackageInfo(context.packageName, 0) }.getOrNull()
        append("宿主: ${context.packageName} ${host?.versionName}\n")
        val s = runCatching { SettingHelper.getInstance() }.getOrNull()
        if (s != null) {
            append("master=${s.getSetting(SettingHelper.master_key)}, proxy=${s.getSetting(SettingHelper.proxy_master_key)}, mode=${s.getProxyMode()}\n")
            append("black=${s.getSetting(SettingHelper.black_key)}, gray=${s.getSetting(SettingHelper.beauty_gray_key)}, force=${s.getSetting(SettingHelper.beauty_force_proxy_key)}\n")
        }
        append("\nregistered=已注册；invoked=确实调用过，二者不是同一结果。\n")
        for ((name, state) in states.toSortedMap()) {
            append("\n$name\n${state.status}; hits=${state.hits.get()}; enabled=${state.active}\n${state.detail}\n")
        }
    }

    fun show(context: Context) {
        val text = snapshot(context)
        AlertDialog.Builder(context).setTitle("模块实际运行状态").setMessage(text)
            .setPositiveButton("关闭", null)
            .setNeutralButton("复制诊断") { _, _ ->
                (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
                    .setPrimaryClip(ClipData.newPlainText("Dolby diagnostics", text))
            }.show()
    }
}
