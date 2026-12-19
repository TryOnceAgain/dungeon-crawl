package com.chang.dungeoncrawl

import android.app.Activity
import android.app.Dialog
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.provider.Settings
import android.view.Gravity
import android.view.ViewGroup
import android.view.Window
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * 应用内在线升级（v1.6 起已有链路，v4.26 修体验缺口）：
 * 版本信息与 APK 都从云端下载站拉取，version.txt 两行（versionName / versionCode）。
 * 安装走 PackageInstaller 会话 API（纯 Android SDK，无需 FileProvider）。
 *
 * v4.26 修的缺口（审计结论：旧链路本身能跑，但用户感知不到/易失败）：
 * 1. 防边缘缓存：version.txt 与 APK 都带时间戳参数 + no-cache 头——站点 APK 有
 *    max-age=3600，刚发版 1 小时内可能下到旧包，装时报降级/无变化，像「不能升级」。
 * 2. 跳过此版本：自动检查不再每启动反复弹同一版（prefs 记 skippedCode），
 *    手动「检查更新」不受跳过记录影响。
 * 3. 授权前置：先确认「允许安装未知应用」再下载；去设置授权返回后自动续上，
 *    不再下完才发现没授权、回来还要重下。
 * 4. 下载包校验：装前解析 APK 包名/versionCode，不是新版（缓存旧包/下坏）不调安装，
 *    给明确提示+重试。
 * 5. 弹窗换 v4.25 石板冷钢像素风（与 panelDialog 同口径），进度带百分比+体积，可取消。
 * 检查失败静默（手动时才提示），不挡启动、不强制升级。
 *
 * v4.29 可靠性专项（三失败路径不卡死不丢档，判定纯逻辑在 UpdateLogic）：
 * 1. 断网/HTTP 错/读中断：下载先写 .part 临时文件，Content-Length 完整性校验
 *    通过才改名正式包；失败删残包、明确重试文案。
 * 2. 用户取消：关输入流+断连接真正打断阻塞 read，downloading 先释放再弹
 *    提示，重试点按不被吞。
 * 3. 校验失败：装前包名+versionCode 必须恰等于目标版；sha256 强制在场
 *    且必对（v4.56 删无哈希降级）；不对不调安装、删包给重试。校验与
 *    拷包在后台线程，downloading 持有到安装 commit 结束防并发删包。
 * 另：installApk 异常 abandon session；fetchVersion 限长 4KB。
 */
object Updater {
    const val BASE_URL = "https://dixia-tanxian.pages.dev"
    private const val APK_NAME = "dungeon-crawl.apk"
    private const val PREFS = "dungeon"
    private const val KEY_SKIPPED = "update_skipped_code"
    private const val KEY_AUTO = "update_auto_check"   // v4.50：自动检查开关（默认开）
    private const val KEY_PENDING_NAME = "update_pending_name"
    private const val KEY_PENDING_CODE = "update_pending_code"
    private const val KEY_PENDING_SHA = "update_pending_sha"

    private val checking = AtomicBoolean(false)
    private val downloading = AtomicBoolean(false)
    @Volatile private var cancelDownload = false
    // v4.29：取消时关流/断连接打断阻塞 read（最长 30s readTimeout 不再拖住取消）
    @Volatile private var activeConn: HttpURLConnection? = null
    @Volatile private var activeInput: java.io.InputStream? = null
    @Volatile private var promptShowing = false

    /** 后台查版本；有新版弹窗（自动检查尊重跳过记录），手动检查无新版也给明确提示。失败静默。 */
    /** v4.50：自动检查开关读写（设置页用；默认开，手动检查不受开关影响）。 */
    fun autoCheckOn(activity: Activity): Boolean =
        prefs(activity).getBoolean(KEY_AUTO, true)
    fun setAutoCheck(activity: Activity, on: Boolean) {
        prefs(activity).edit().putBoolean(KEY_AUTO, on).apply()
    }

    fun check(activity: Activity, manual: Boolean) {
        if (BuildChannel.STORE_BUILD) return   // v4.75 商店版双保险：入口短路，绝不联网查更新
        if (!UpdateLogic.autoCheckAllowed(autoCheckOn(activity), manual)) return   // v4.50
        if (!checking.compareAndSet(false, true)) return
        if (manual) Toast.makeText(activity, "正在检查更新…", Toast.LENGTH_SHORT).show()
        thread(name = "updater-check") {
            try {
                val remote = fetchVersion()
                if (remote == null) {
                    if (manual) activity.runOnUiThread {
                        if (alive(activity)) Toast.makeText(
                            activity, "检查更新失败：网络不通或下载站不可达", Toast.LENGTH_LONG).show()
                    }
                    return@thread
                }
                val installed = installedCode(activity)
                val installedName = installedName(activity)
                val skipped = prefs(activity).getInt(KEY_SKIPPED, 0)
                activity.runOnUiThread {
                    if (!alive(activity) || promptShowing || downloading.get()) return@runOnUiThread
                    when {
                        UpdateLogic.shouldPrompt(remote.code, installed, skipped, manual) ->
                            showUpdatePrompt(activity, installedName, remote)
                        manual && remote.code > installed ->
                            // 手动检查且跳过过：shouldPrompt(manual) 已为 true，不会到这里；兜底直弹
                            showUpdatePrompt(activity, installedName, remote)
                        manual -> Toast.makeText(
                            activity, "已是最新版本 v$installedName", Toast.LENGTH_SHORT).show()
                    }
                }
            } finally {
                checking.set(false)
            }
        }
    }

    /** MainActivity.onResume 调用：授权页返回后若有待装新版且已授权，自动续下载/安装。 */
    fun onResume(activity: Activity) {
        if (BuildChannel.STORE_BUILD) return   // v4.75 商店版双保险：不续装
        val p = prefs(activity)
        val code = p.getInt(KEY_PENDING_CODE, 0)
        if (code <= installedCode(activity)) return
        if (!activity.packageManager.canRequestPackageInstalls()) return
        if (downloading.get() || promptShowing) return
        val name = p.getString(KEY_PENDING_NAME, "") ?: ""
        val sha = p.getString(KEY_PENDING_SHA, null)
        clearPending(activity)
        Toast.makeText(activity, "已授权，继续更新到 v$name…", Toast.LENGTH_SHORT).show()
        downloadAndInstall(activity, UpdateLogic.RemoteVersion(name, code, sha))
    }

    // ---------- 网络 ----------

    private fun fetchVersion(): UpdateLogic.RemoteVersion? {
        return try {
            val conn = open("$BASE_URL/version.txt?t=${System.currentTimeMillis()}")
            if (conn.responseCode != 200) { conn.disconnect(); return null }
            // v4.29：限长 4KB，异常大响应直接判失败（version.txt 正常 <200B）
            val bytes = conn.inputStream.use { UpdateLogic.readCapped(it, 4096) }
            conn.disconnect()
            bytes?.let { UpdateLogic.parseVersionEx(String(it, Charsets.UTF_8)) }
        } catch (e: Exception) {
            null
        }
    }

    private fun open(url: String): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 8000
            readTimeout = 30000
            setRequestProperty("User-Agent", "DungeonCrawl-Updater")
            setRequestProperty("Cache-Control", "no-cache")
            useCaches = false
        }

    // ---------- 弹窗（v4.25 石板冷钢口径，与 MainActivity.panelDialog 一致） ----------

    private fun alive(a: Activity) = !a.isFinishing && !a.isDestroyed

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun dp(a: Activity, v: Int) = (v * a.resources.displayMetrics.density).toInt()

    private fun stoneDialog(activity: Activity, cancelable: Boolean = true): Pair<Dialog, LinearLayout> {
        val panel = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(activity, 16), dp(activity, 14), dp(activity, 16), dp(activity, 14))
            background = UiKit.panelBg(activity)
        }
        val d = Dialog(activity)
        d.requestWindowFeature(Window.FEATURE_NO_TITLE)
        d.setContentView(panel)
        d.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        d.window?.setLayout(
            (activity.resources.displayMetrics.widthPixels * 0.88f).toInt(),
            ViewGroup.LayoutParams.WRAP_CONTENT)
        d.setCancelable(cancelable)
        d.setCanceledOnTouchOutside(cancelable)
        return d to panel
    }

    private fun title(a: Activity, text: String) = TextView(a).apply {
        this.text = text
        textSize = UiKit.textTitle
        typeface = Typeface.DEFAULT_BOLD
        setTextColor(UiKit.gold)
        gravity = Gravity.CENTER
        setPadding(0, 0, 0, dp(a, 10))
    }

    private fun body(a: Activity, text: String) = TextView(a).apply {
        this.text = text
        textSize = UiKit.textBody
        setTextColor(UiKit.textSub)
        gravity = Gravity.CENTER
        setLineSpacing(0f, 1.25f)
        setPadding(0, 0, 0, dp(a, 6))
    }

    private fun jellyButton(a: Activity, label: String, primary: Boolean, onClick: () -> Unit) =
        Button(a).apply {
            text = label
            isAllCaps = false
            textSize = UiKit.textBody
            if (primary) typeface = Typeface.DEFAULT_BOLD
            setTextColor(if (primary) UiKit.gold else UiKit.textMain)
            background = if (primary) {
                UiKit.jellyBtn(a, UiKit.panelFill, UiKit.goldDeep, UiKit.gold, baseDp = 3f)
            } else {
                UiKit.jellyBtn(a, UiKit.panelFillAlt, UiKit.strokeDark, UiKit.steelEdge, baseDp = 3f)
            }
            minHeight = dp(a, 50)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(a, 8) }
            UiKit.pressFeedback(this)
            setOnClickListener { Sfx.play("click"); onClick() }
        }

    private fun showUpdatePrompt(activity: Activity, installedName: String, remote: UpdateLogic.RemoteVersion) {
        promptShowing = true
        val (dialog, panel) = stoneDialog(activity)
        panel.addView(title(activity, "发现新版本 v${remote.name}"))
        panel.addView(body(activity,
            "当前版本 v$installedName，新版 v${remote.name} 已发布。\n点「立即更新」在游戏内下载安装，不用去下载站。"))
        panel.addView(jellyButton(activity, "立即更新", primary = true) {
            dialog.dismiss()
            startUpdate(activity, remote)
        })
        // 稍后 / 跳过此版本 并排弱按钮
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        row.addView(jellyButton(activity, "稍后", primary = false) { dialog.dismiss() }.apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                .apply { topMargin = dp(activity, 8); rightMargin = dp(activity, 4) }
        })
        row.addView(jellyButton(activity, "跳过此版本", primary = false) {
            prefs(activity).edit().putInt(KEY_SKIPPED, remote.code).apply()
            Toast.makeText(activity, "已跳过 v${remote.name}，手动检查更新仍可升级",
                Toast.LENGTH_SHORT).show()
            dialog.dismiss()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                .apply { topMargin = dp(activity, 8); leftMargin = dp(activity, 4) }
        })
        panel.addView(row)
        dialog.setOnDismissListener { promptShowing = false }
        dialog.show()
    }

    private fun showMessage(activity: Activity, titleText: String, msg: String,
                            primaryLabel: String = "知道了", onPrimary: (() -> Unit)? = null) {
        if (!alive(activity)) return
        val (dialog, panel) = stoneDialog(activity)
        panel.addView(title(activity, titleText))
        panel.addView(body(activity, msg))
        panel.addView(jellyButton(activity, primaryLabel, primary = true) {
            dialog.dismiss(); onPrimary?.invoke()
        })
        if (onPrimary != null) {
            panel.addView(jellyButton(activity, "取消", primary = false) { dialog.dismiss() })
        }
        dialog.show()
    }

    // ---------- 下载与安装 ----------

    /** 先授权、后下载（v4.26）：没授权先引导去设置，记 pending，返回自动续。 */
    private fun startUpdate(activity: Activity, remote: UpdateLogic.RemoteVersion) {
        if (!activity.packageManager.canRequestPackageInstalls()) {
            prefs(activity).edit()
                .putString(KEY_PENDING_NAME, remote.name)
                .putInt(KEY_PENDING_CODE, remote.code)
                .putString(KEY_PENDING_SHA, remote.sha256).apply()
            showMessage(activity, "需要一个授权",
                "系统要求先允许「地牢探险」安装应用更新。\n点「去授权」打开设置页，打开开关后返回游戏，会自动继续更新。",
                primaryLabel = "去授权") {
                try {
                    activity.startActivity(Intent(
                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:${activity.packageName}")))
                } catch (e: Exception) {
                    Toast.makeText(activity, "打开设置失败，请在系统设置里手动允许",
                        Toast.LENGTH_LONG).show()
                }
            }
            return
        }
        downloadAndInstall(activity, remote)
    }

    private fun clearPending(activity: Activity) {
        prefs(activity).edit().remove(KEY_PENDING_NAME).remove(KEY_PENDING_CODE)
            .remove(KEY_PENDING_SHA).apply()
    }

    private fun downloadAndInstall(activity: Activity, remote: UpdateLogic.RemoteVersion) {
        if (!downloading.compareAndSet(false, true)) return
        cancelDownload = false
        val (dialog, panel) = stoneDialog(activity, cancelable = false)
        panel.addView(title(activity, "正在下载 v${remote.name}…"))
        val bar = UiKit.progressBar(activity, 0f, UiKit.gold, heightDp = 10f).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(activity, 10))
                .apply { topMargin = dp(activity, 6) }
        }
        panel.addView(bar)
        val line = body(activity, "连接下载站…").apply { setPadding(0, dp(activity, 8), 0, 0) }
        panel.addView(line)
        panel.addView(jellyButton(activity, "取消下载", primary = false) {
            // v4.29：关流+断连接真正打断阻塞 read，不等 30s readTimeout
            cancelDownload = true
            try { activeInput?.close() } catch (e: Exception) { }
            try { activeConn?.disconnect() } catch (e: Exception) { }
            dialog.dismiss()
        })
        dialog.show()

        thread(name = "updater-download") {
            val dir = File(activity.cacheDir, "update").apply { mkdirs() }
            val outFile = File(dir, APK_NAME)
            val partFile = File(dir, "$APK_NAME.part")   // v4.29：先写临时文件，完整才改名
            try {
                partFile.delete(); outFile.delete()
                // 时间戳参数绕站点 APK 的 max-age=3600 边缘缓存，避免下到旧包
                val conn = open("$BASE_URL/$APK_NAME?t=${System.currentTimeMillis()}")
                activeConn = conn
                if (conn.responseCode != 200) throw RuntimeException("HTTP ${conn.responseCode}")
                val total = conn.contentLengthLong
                var lastPct = -2   // v4.56：-2 起步，总量未知 pct=-1 也能首刷进度行
                val input = conn.inputStream
                activeInput = input
                val done = input.use { inp ->
                    partFile.outputStream().use { output ->
                        UpdateLogic.copyWithCancel(inp, output, { cancelDownload }) { d ->
                            val pct = UpdateLogic.progressPct(d, total)
                            if (pct != lastPct) {
                                lastPct = pct
                                activity.runOnUiThread {
                                    if (dialog.isShowing) {
                                        bar.fraction = if (pct >= 0) pct / 100f else 0f
                                        line.text = UpdateLogic.progressLine(d, total)
                                    }
                                }
                            }
                        }
                    }
                }
                conn.disconnect()
                if (cancelDownload) throw InterruptedException("cancelled")
                // v4.29：完整性校验——Content-Length 对不上就是下了一半，不许装
                if (!UpdateLogic.lengthOk(done, total)) {
                    throw RuntimeException("下载不完整（${UpdateLogic.formatSize(done)} / " +
                        "${UpdateLogic.formatSize(total)}）")
                }
                if (!partFile.renameTo(outFile)) {
                    partFile.copyTo(outFile, overwrite = true); partFile.delete()
                }
                // v4.56：downloading 持有到校验+安装会话 commit 结束才释放
                // （旧版先释放再校验，onResume/重试可并发删同一 APK 构成
                // TOCTOU）；校验哈希与拷包在本后台线程做，不卡主线程。
                activity.runOnUiThread { if (dialog.isShowing) dialog.dismiss() }
                if (alive(activity)) validateAndInstall(activity, remote, outFile)
            } catch (e: Exception) {
                partFile.delete()   // 失败删残包，不留半截包冒充新版
                downloading.set(false)
                val cancelled = cancelDownload || e is InterruptedException
                activity.runOnUiThread {
                    if (dialog.isShowing) dialog.dismiss()
                    if (cancelled) {
                        Toast.makeText(activity, "已取消下载，可随时重新检查更新",
                            Toast.LENGTH_SHORT).show()
                    } else if (alive(activity)) showMessage(activity, "更新失败",
                        "下载没有完成（${friendlyError(e)}）。\n存档不受影响。检查网络后重试，或打开下载站手动下载：\n$BASE_URL",
                        primaryLabel = "重试") { downloadAndInstall(activity, remote) }
                }
            } finally {
                activeInput = null; activeConn = null
                downloading.set(false)
            }
        }
    }

    /** v4.29 复评修复：下载失败原因翻成玩家语言，不透出 IOException 原文。 */
    private fun friendlyError(e: Exception): String = when {
        e.message?.startsWith("HTTP ") == true -> "下载站暂时不可用（${e.message}）"
        e.message?.startsWith("下载不完整") == true -> e.message!!
        e.message?.startsWith("下载包过大") == true -> e.message!!
        e is java.net.UnknownHostException -> "网络连接失败"
        e is java.net.SocketTimeoutException -> "网络连接超时"
        e is java.io.IOException -> "网络连接中断"
        else -> "网络异常"
    }

    /** 装前校验下载包（v4.29 收紧、v4.56 强制哈希+后台执行）：包名对、
     *  versionCode 恰等于目标版、sha256 在场且必对，才调系统安装；不对
     *  删包给重试。本函数在下载后台线程调用（哈希/拷包不占主线程），
     *  弹窗与 Toast 回 UI 线程。 */
    private fun validateAndInstall(activity: Activity, remote: UpdateLogic.RemoteVersion,
                                   apkFile: File) {
        val info = try {
            activity.packageManager.getPackageArchiveInfo(apkFile.absolutePath, 0)
        } catch (e: Exception) { null }
        val apkCode = if (info == null) 0 else codeOf(info.versionCodeCompat())
        val actualSha = if (remote.sha256 != null) {
            try { apkFile.inputStream().use { UpdateLogic.sha256Hex(it) } }
            catch (e: Exception) { null }
        } else null
        // v4.57：签名证书比对（纵深防御）——已安装包证书集（含签名历史）
        // vs 下载包当前证书集；取证失败口径见 UpdateLogic.certOk
        val installedCerts = certHashesOf(activity, null)
        val archiveCerts = certHashesOf(activity, apkFile.absolutePath)
        val verdict = UpdateLogic.verifyApk(
            pkgOk = info != null && info.packageName == activity.packageName,
            apkCode = apkCode, targetCode = remote.code,
            expectedSha256 = remote.sha256, actualSha256 = actualSha,
            installedCerts = installedCerts, archiveCerts = archiveCerts)
        if (verdict != UpdateLogic.ApkVerdict.OK) {
            apkFile.delete()
            val why = when (verdict) {
                UpdateLogic.ApkVerdict.HASH_MISMATCH ->
                    "下载到的安装包数据异常，已自动删除（可能下载中途损坏）。"
                UpdateLogic.ApkVerdict.VERSION_MISMATCH ->
                    "下载到的不是新版 v${remote.name}，已自动删除（下载站缓存可能还没刷新）。"
                UpdateLogic.ApkVerdict.CERT_MISMATCH ->
                    "下载到的安装包签名与本机游戏不一致，已自动删除（来源异常，不要重试装这个包；请从下载站手动下载）。"
                else -> "下载到的安装包与本游戏不匹配，已自动删除。"
            }
            android.util.Log.w("DungeonCrawl", "升级包校验失败 verdict=$verdict")
            activity.runOnUiThread {
                if (alive(activity)) showMessage(activity, "下载的包不对",
                    "$why\n存档不受影响。稍等一会儿重试，或打开下载站手动下载：\n$BASE_URL",
                    primaryLabel = "重试") { downloadAndInstall(activity, remote) }
            }
            return
        }
        installApk(activity, apkFile)
    }

    /** v4.57：取签名证书 SHA256 集合。path=null 取已安装包（API28+ 含签名
     *  历史 signingCertificateHistory，兼容密钥轮换；26/27 回退 signatures），
     *  path 非空取下载包当前签名者。任何异常/空返回空集，判定口径在
     *  UpdateLogic.certOk（下载包空=降级放行、已安装空=拒装）。 */
    @Suppress("DEPRECATION")
    private fun certHashesOf(activity: Activity, path: String?): Set<String> = try {
        val pm = activity.packageManager
        val certs: List<ByteArray> = if (android.os.Build.VERSION.SDK_INT >= 28) {
            val flags = android.content.pm.PackageManager.GET_SIGNING_CERTIFICATES
            val pi = if (path == null) pm.getPackageInfo(activity.packageName, flags)
                     else pm.getPackageArchiveInfo(path, flags)
            val si = pi?.signingInfo
            when {
                si == null -> emptyList()
                path == null && !si.hasMultipleSigners() ->
                    (si.signingCertificateHistory ?: emptyArray()).map { it.toByteArray() }
                else -> (si.apkContentsSigners ?: emptyArray()).map { it.toByteArray() }
            }
        } else {
            val flags = android.content.pm.PackageManager.GET_SIGNATURES
            val pi = if (path == null) pm.getPackageInfo(activity.packageName, flags)
                     else pm.getPackageArchiveInfo(path, flags)
            (pi?.signatures ?: emptyArray()).map { it.toByteArray() }
        }
        certs.map { UpdateLogic.sha256Hex(it) }.toSet()
    } catch (e: Exception) {
        android.util.Log.w("DungeonCrawl", "取签名证书失败 path=$path", e)
        emptySet()
    }

    @Suppress("DEPRECATION")
    private fun android.content.pm.PackageInfo.versionCodeCompat(): Long =
        if (android.os.Build.VERSION.SDK_INT >= 28) longVersionCode else versionCode.toLong()

    private fun codeOf(v: Long): Int = v.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()

    /** PackageInstaller 会话安装；结果经 InstallReceiver 回调（需确认时拉系统确认页）。 */
    private fun installApk(activity: Activity, apkFile: File) {
        var sessionId = -1
        var session: PackageInstaller.Session? = null
        var committed = false
        try {
            val installer = activity.packageManager.packageInstaller
            val params = PackageInstaller.SessionParams(
                PackageInstaller.SessionParams.MODE_FULL_INSTALL)
            params.setAppPackageName(activity.packageName)
            sessionId = installer.createSession(params)
            session = installer.openSession(sessionId)
            session.openWrite(APK_NAME, 0, apkFile.length()).use { out ->
                apkFile.inputStream().use { input -> input.copyTo(out) }
                session.fsync(out)
            }
            val intent = Intent(activity, InstallReceiver::class.java).apply {
                action = "com.chang.dungeoncrawl.INSTALL_RESULT"
            }
            val pending = PendingIntent.getBroadcast(
                activity, sessionId, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE)
            session.commit(pending.intentSender)
            committed = true
            activity.runOnUiThread {
                Toast.makeText(activity, "已提交安装，系统会弹出确认…", Toast.LENGTH_SHORT).show()
            }
        } catch (e: Exception) {
            // v4.29：异常 abandon session，不留悬空安装会话占系统配额
            if (sessionId >= 0 && !committed) {
                try { activity.packageManager.packageInstaller.abandonSession(sessionId) }
                catch (e2: Exception) { }
            }
            activity.runOnUiThread {
                if (alive(activity)) showMessage(activity, "安装没能启动",
                    "系统安装器拒绝了这次更新（${e.message ?: "未知错误"}）。\n存档不受影响。可以打开下载站手动下载新版覆盖安装：\n$BASE_URL")
            }
        } finally {
            try { session?.close() } catch (e: Exception) { }
        }
    }

    // ---------- 本机版本 ----------

    private fun installedName(context: Context): String = try {
        context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "?"
    } catch (e: Exception) { "?" }

    private fun installedCode(context: Context): Int = try {
        codeOf(context.packageManager.getPackageInfo(context.packageName, 0).versionCodeCompat())
    } catch (e: Exception) { 0 }
}
