package com.chang.dungeoncrawl

import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest

/**
 * v4.26 在线升级纯逻辑（无 Android 依赖，JVM 自测直测）：
 * version.txt 解析 / 是否弹窗判定 / 进度与体积文案。
 * v4.29 可靠性：version.txt 第 3 行 sha256（旧版解析器只读前两行、天然忽略）、
 * 下载完整性/包校验判定、限长读取与可取消拷贝。
 * 升级链路本体在 Updater（v1.6 起已有）。
 */
object UpdateLogic {

    /** 解析 version.txt：第 1 行 versionName，第 2 行 versionCode。
     *  兼容只有一行版本号的旧格式（按段折算）。解析不出返回 null。 */
    fun parseVersion(text: String): Pair<String, Int>? {
        val lines = text.split('\n').map { it.trim() }.filter { it.isNotEmpty() }
        if (lines.isEmpty()) return null
        val name = lines[0]
        val code = lines.getOrNull(1)?.toIntOrNull()
            ?: name.split('.').fold(0) { acc, s -> acc * 100 + (s.toIntOrNull() ?: 0) }
        if (code <= 0) return null
        return name to code
    }

    /** 是否弹窗提示新版：远程必须严格大于本机；
     *  自动检查时用户跳过过的版本（及更旧）不再骚扰，手动检查不受跳过记录影响。 */
    /** v4.50 商店就绪穿插：自动检查开关（默认开兼容侧载存量；关=启动不查，
     *  手动「检查更新」恒可查——商店版去自更新时关自动、入口保留手动）。 */
    fun autoCheckAllowed(autoOn: Boolean, manual: Boolean): Boolean = manual || autoOn

    fun shouldPrompt(remoteCode: Int, installedCode: Int, skippedCode: Int, manual: Boolean): Boolean {
        if (remoteCode <= installedCode) return false
        if (!manual && remoteCode <= skippedCode) return false
        return true
    }

    /** 下载进度百分比（0..100）；总量未知返回 -1。 */
    fun progressPct(done: Long, total: Long): Int =
        if (total <= 0L) -1 else ((done * 100) / total).toInt().coerceIn(0, 100)

    /** 体积文案：B/KB/MB 一位小数。 */
    fun formatSize(bytes: Long): String = when {
        bytes < 0L -> "?"
        bytes < 1024L -> "$bytes B"
        bytes < 1024L * 1024L -> "%.0f KB".format(bytes / 1024.0)
        else -> "%.1f MB".format(bytes / (1024.0 * 1024.0))
    }

    /** 进度行文案：有总量显示「62% · 1.3 / 2.1 MB」，无总量只显示已下载。 */
    fun progressLine(done: Long, total: Long): String {
        val pct = progressPct(done, total)
        return if (pct >= 0) "$pct% · ${formatSize(done)} / ${formatSize(total)}"
        else "已下载 ${formatSize(done)}"
    }

    // ---------- v4.29 可靠性 ----------

    /** 远程版本：version.txt 三行（versionName / versionCode / sha256 可选）。 */
    data class RemoteVersion(val name: String, val code: Int, val sha256: String?)

    private val SHA256_RE = Regex("^[0-9a-fA-F]{64}$")

    /**
     * 解析 version.txt（v4.29 三行格式）：第 3 行是 64 位十六进制才认作 sha256
     * （统一小写），否则降级为无哈希（旧两行格式/第 3 行垃圾都不影响前两行）。
     * 旧版（≤v4.28）解析器只读 lines[0]/lines[1]，第 3 行被天然忽略——
     * 自测以旧逻辑复刻验证兼容。
     */
    fun parseVersionEx(text: String): RemoteVersion? {
        val base = parseVersion(text) ?: return null
        val lines = text.split('\n').map { it.trim() }.filter { it.isNotEmpty() }
        val sha = lines.getOrNull(2)?.takeIf { SHA256_RE.matches(it) }?.lowercase()
        return RemoteVersion(base.first, base.second, sha)
    }

    /** 下载完整性：Content-Length 已知时必须一字不差；未知（-1）放行靠后续包校验兜底。 */
    fun lengthOk(done: Long, total: Long): Boolean = total <= 0L || done == total

    enum class ApkVerdict { OK, PKG_MISMATCH, VERSION_MISMATCH, HASH_MISMATCH, CERT_MISMATCH }

    /**
     * 装前校验（v4.29 收紧、v4.56 强制哈希）：包名必须对、versionCode 必须
     * 恰等于目标版（不只 > 本机——缓存串包/发错包都拦下）；sha256 必须
     * 在场且必对（大小写不敏感）——下载站 v4.29 起 version.txt 恒带哈希，
     * 无哈希视为来源不可信直接拒装（旧降级路径删除），重试会重新拉取
     * version.txt 拿到哈希再装。
     */
    fun verifyApk(pkgOk: Boolean, apkCode: Int, targetCode: Int,
                  expectedSha256: String?, actualSha256: String?): ApkVerdict =
        verifyApk(pkgOk, apkCode, targetCode, expectedSha256, actualSha256, null, null)

    /**
     * v4.57：签名证书比对（代码审查顺延项，纵深防御——系统安装器本身也拒
     * 不同签名覆盖，此处提前拦截并给玩家明确话术）。installedCerts=已安装包
     * 证书 SHA256 集合（含签名历史，兼容密钥轮换），archiveCerts=下载包当前
     * 签名证书集合；判定=下载包证书须与已安装集合有交集（轮换后新证书在
     * 历史里即放行，不要求集合相等）。容错口径（评审团定案）：下载包取证
     * 失败（null/空，厂商 ROM signingInfo 异常）降级放行靠哈希+安装器兜底；
     * 已安装包取证失败（null/空）拒装——本机证书都读不到说明环境异常，
     * 不盲装。两组皆 null（旧调用）跳过证书判定。 */
    fun certOk(installedCerts: Set<String>?, archiveCerts: Set<String>?): Boolean = when {
        installedCerts == null && archiveCerts == null -> true
        archiveCerts.isNullOrEmpty() -> true
        installedCerts.isNullOrEmpty() -> false
        else -> archiveCerts.any { a -> installedCerts.any { it.equals(a, ignoreCase = true) } }
    }

    fun verifyApk(pkgOk: Boolean, apkCode: Int, targetCode: Int,
                  expectedSha256: String?, actualSha256: String?,
                  installedCerts: Set<String>?, archiveCerts: Set<String>?): ApkVerdict = when {
        !pkgOk -> ApkVerdict.PKG_MISMATCH
        apkCode != targetCode -> ApkVerdict.VERSION_MISMATCH
        expectedSha256 == null ||
            !expectedSha256.equals(actualSha256 ?: "", ignoreCase = true) ->
            ApkVerdict.HASH_MISMATCH
        !certOk(installedCerts, archiveCerts) -> ApkVerdict.CERT_MISMATCH
        else -> ApkVerdict.OK
    }

    /** v4.56：下载字节上限（现行 APK 约 2-3MB，96MB 为宽裕防线，防异常
     *  大响应写满缓存/拖死下载线程）。 */
    const val MAX_APK_BYTES = 96L * 1024 * 1024

    /** sha256 十六进制（小写）。 */
    fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }

    /** 流式 sha256（大文件不整包进内存）。 */
    fun sha256Hex(input: InputStream): String {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(64 * 1024)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            md.update(buf, 0, n)
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    /**
     * 限长读取（fetchVersion 防异常大响应撑爆内存）：超过 maxBytes 返回 null。
     * 调用方负责关流。
     */
    fun readCapped(input: InputStream, maxBytes: Int): ByteArray? {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(4096)
        var total = 0
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            total += n
            if (total > maxBytes) return null
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    /**
     * 可取消拷贝：每块读前查取消标志；阻塞 read 的打断靠调用方关流/断连接
     * （Updater 取消按钮做），关流抛出的 IOException 由调用方按取消标志归类。
     * 返回总字节数；取消抛 InterruptedException。
     */
    fun copyWithCancel(input: InputStream, output: OutputStream,
                       isCancelled: () -> Boolean,
                       maxBytes: Long = MAX_APK_BYTES,
                       onProgress: (Long) -> Unit = {}): Long {
        val buf = ByteArray(64 * 1024)
        var done = 0L
        while (true) {
            if (isCancelled()) throw InterruptedException("cancelled")
            val n = input.read(buf)
            if (n < 0) break
            done += n
            // v4.56：累计字节上限——超限即中断（调用方删残包给重试）
            if (done > maxBytes) throw RuntimeException("下载包过大（超过 ${formatSize(maxBytes)}），已中断")
            output.write(buf, 0, n)
            onProgress(done)
        }
        if (isCancelled()) throw InterruptedException("cancelled")
        return done
    }
}
