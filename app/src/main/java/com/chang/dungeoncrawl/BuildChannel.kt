package com.chang.dungeoncrawl

/**
 * v4.75 双渠道编译期开关（商店就绪收官件）：
 * - direct 渠道（默认，STORE_BUILD=false）：官网侧载版，应用内自更新全保留，
 *   线上下载站发的就是这一版，老用户升级链不断。
 * - store 渠道（STORE_BUILD=true）：商店版，编译期关闭自更新——主菜单无
 *   「检查更新」、启动不查、onResume 不续装、设置页无自动检查开关、隐私
 *   文案按商店口径；Manifest 同步去掉 INTERNET / REQUEST_INSTALL_PACKAGES
 *   与 InstallReceiver（见 build.sh 的 STORE_BUILD=1 与
 *   scripts/make-store-manifest.py），更新由应用商店负责。
 *
 * 本文件提交的默认值必须是 false；store 构建由 build.sh 在构建副本里把
 * false 改成 true，不改源码树。存档/玩法/数值/生成流两渠道完全一致。
 */
object BuildChannel {
    const val STORE_BUILD = false
}
