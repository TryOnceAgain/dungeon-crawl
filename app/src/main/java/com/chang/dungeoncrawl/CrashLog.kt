package com.chang.dungeoncrawl

import android.content.Context
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 崩溃捕获（v1.7.8）：装默认未捕获异常处理器，把时间/版本/堆栈 + 游戏上下文快照
 * 写进 filesDir/crash/（last_crash.txt 为最新，另轮转保留 .1/.2 共 3 份），
 * 写完链回系统默认 handler——原有崩溃行为（进程退出）完全不变。
 * 不联网、不加权限；下次启动由 MainActivity 在开始画面给出查看入口。
 */
object CrashLog {

    /** 游戏上下文快照提供者（MainActivity 注入；崩溃瞬间调用，内部必须自吞异常）。 */
    @Volatile var contextProvider: (() -> String)? = null

    @Volatile private var installed = false   // v4.56：幂等，Activity 重建不重复链 handler

    fun install(ctx: Context) {
        if (installed) return
        installed = true
        val appCtx = ctx.applicationContext
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, e ->
            try { writeCrash(appCtx, e) } catch (_: Exception) { }
            // 链回系统默认 handler，保持原有崩溃行为
            if (prev != null) prev.uncaughtException(thread, e)
        }
    }

    private fun dir(ctx: Context): File = File(ctx.filesDir, "crash").apply { mkdirs() }
    fun latestFile(ctx: Context): File = File(dir(ctx), "last_crash.txt")
    fun hasUnread(ctx: Context): Boolean =
        latestFile(ctx).exists() &&
            ctx.getSharedPreferences("dungeon", Context.MODE_PRIVATE)
                .getBoolean("crash_unread", false)

    private fun writeCrash(ctx: Context, e: Throwable) {
        val d = dir(ctx)
        // 轮转：.1 → .2（丢弃），last → .1，新报告写 last_crash.txt（共保留 3 份）
        val f2 = File(d, "last_crash.2.txt")
        val f1 = File(d, "last_crash.1.txt")
        val f0 = File(d, "last_crash.txt")
        if (f2.exists()) f2.delete()
        if (f1.exists()) f1.renameTo(f2)
        if (f0.exists()) f0.renameTo(f1)
        val version = try {
            ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: "?"
        } catch (_: Exception) { "?" }
        val sw = StringWriter()
        e.printStackTrace(PrintWriter(sw))
        val gameCtx = try { contextProvider?.invoke() ?: "(无)" } catch (_: Exception) { "(取快照失败)" }
        val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
        f0.writeText(
            "地牢探险崩溃报告\n时间：$ts\n版本：v$version\n游戏上下文：$gameCtx\n\n$sw"
        )
        try {
            ctx.getSharedPreferences("dungeon", Context.MODE_PRIVATE)
                .edit().putBoolean("crash_unread", true).commit()
        } catch (_: Exception) { }
    }

    fun readLatest(ctx: Context): String? = try {
        val f = latestFile(ctx)
        if (f.exists()) f.readText() else null
    } catch (e: Exception) { null }

    fun markRead(ctx: Context) {
        try {
            ctx.getSharedPreferences("dungeon", Context.MODE_PRIVATE)
                .edit().putBoolean("crash_unread", false).apply()
        } catch (e: Exception) { }
    }

    fun clearAll(ctx: Context) {
        try {
            dir(ctx).listFiles()?.forEach { it.delete() }
        } catch (e: Exception) { }
        markRead(ctx)
    }
}
