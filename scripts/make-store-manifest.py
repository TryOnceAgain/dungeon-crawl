#!/usr/bin/env python3
"""v4.75: derive the store-channel AndroidManifest from the direct one.

Store build ships fully offline: drop INTERNET + REQUEST_INSTALL_PACKAGES
(only the in-app updater used them; poster save goes through MediaStore)
and the InstallReceiver. Everything else stays byte-identical so the two
channels can never drift apart. Usage: make-store-manifest.py <in> <out>
"""
import re
import sys
import pathlib

src = pathlib.Path(sys.argv[1]).read_text(encoding="utf-8")
out = src
for perm in ("android.permission.INTERNET",
             "android.permission.REQUEST_INSTALL_PACKAGES"):
    out, n = re.subn(r'\s*<uses-permission[^>]*android:name="%s"[^>]*/>' % re.escape(perm),
                     "", out)
    assert n == 1, f"permission line not found exactly once: {perm}"
out, n = re.subn(r'\s*<receiver\b[^>]*android:name="\.InstallReceiver".*?</receiver>',
                 "", out, flags=re.S)
assert n == 1, "InstallReceiver block not found exactly once"
assert "INTERNET" not in out and "REQUEST_INSTALL_PACKAGES" not in out
assert "InstallReceiver" not in out
assert "android.permission.VIBRATE" in out  # haptics stay
out = out.replace(
    "<!-- 应用内自更新（v1.6 起）：查版本/下载 APK + 发起安装。其余玩法仍全离线。 -->",
    "<!-- v4.75 商店版：全离线，无网络/安装权限，更新由应用商店负责。 -->")
pathlib.Path(sys.argv[2]).write_text(out, encoding="utf-8")
print(f"store manifest written: {sys.argv[2]}")
