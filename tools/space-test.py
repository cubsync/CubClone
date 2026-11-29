#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""建空间「补图标」验证的固定流程。

目的：把验证动作固定下来，避免每次临时拼命令导致读假数据。

用法：
    python tools/space-test.py baseline
    python tools/space-test.py sample
    python tools/space-test.py baseline sample

约定：
- 只读操作，不 disable/enable 桌面（那会杀进程、制造冷启动重载，不是正常场景）
- 拷库必须校验：pull 后能被 sqlite 打开才算有效，否则重试 3 次
- sample 用递增间隔（1,2,3,5,8,13,21,34 秒），条数一变立刻退出，不空等
"""

import os
import sqlite3
import subprocess
import sys
import tempfile
import time

SERIAL = os.environ.get("CUB_SERIAL", "")  # 设备地址一律由环境变量给，不入库
DB_DIR = "/data/user_de/0/com.android.launcher/databases"
BASE_DB = os.path.join(os.path.dirname(os.path.abspath(__file__)),
                       "..", "launcher-255-base.db")
STEPS = [1, 2, 3, 5, 8, 13, 21, 34]


def adb(*args, su=False, timeout=60):
    cmd = ["adb", "-s", SERIAL, "shell"]
    if su:
        cmd.append('su -c "%s"' % " ".join(args))
    else:
        cmd.extend(args)
    try:
        out = subprocess.run(cmd, capture_output=True, text=True,
                             timeout=timeout, encoding="utf-8", errors="replace")
        return (out.stdout or "").strip()
    except Exception as e:
        return "ERR:%s" % e


def prop(name):
    return adb("getprop", name)


_seq = [0]


def db_rows():
    """拉库并返回 (总条数, {profile: 条数})；损坏就重试。"""
    for attempt in range(3):
        adb('cp "%s/launcher.db" /data/local/tmp/rd.db; sync; chmod 644 '
            '/data/local/tmp/rd.db' % DB_DIR, su=True)
        _seq[0] += 1
        tmp = os.path.join(tempfile.gettempdir(), "cub_rd_%d.db" % _seq[0])
        subprocess.run(["adb", "-s", SERIAL, "pull", "/data/local/tmp/rd.db", tmp],
                       capture_output=True, timeout=60)
        try:
            c = sqlite3.connect(tmp)
            total = c.execute("select count(*) from singledesktopitems_draw").fetchone()[0]
            dist = dict(c.execute(
                "select profileId,count(*) from singledesktopitems_draw "
                "group by profileId").fetchall())
            c.close()
            return total, dist
        except Exception:
            time.sleep(1)
    return None, None


def baseline():
    print("=== 基线 %s ===" % time.strftime("%H:%M:%S"))
    users = adb("pm list users")
    print(users)
    total, dist = db_rows()
    print("桌面条数:", "读取失败" if total is None else total, dist or "")
    print("spaces =", repr(prop("persist.sys.cubclone.spaces")))
    print("hits   =", repr(prop("sys.cubclone.hook.lw.hits")))
    print("db     =", repr(prop("sys.cubclone.hook.lw.db")))
    print("pts    =", repr(prop("sys.cubclone.hook.lw.pts")))
    print("hook   =", repr(prop("sys.cubclone.hook.ver")))
    if total is not None and os.path.exists(BASE_DB):
        try:
            b = sqlite3.connect(BASE_DB)
            base = set(r[0] for r in b.execute(
                "select _id from singledesktopitems_draw").fetchall())
            c = sqlite3.connect(os.path.join(tempfile.gettempdir(),
                                             "cub_rd_%d.db" % _seq[0]))
            cur = set(r[0] for r in c.execute(
                "select _id from singledesktopitems_draw").fetchall())
            print("相对基线: 多 %d 条 / 少 %d 条" % (len(cur - base), len(base - cur)))
        except Exception as e:
            print("基线对比跳过:", e)


def sample():
    total, _ = db_rows()
    if total is None:
        print("采样失败：库读不出来")
        return 3
    start = total
    prev = total
    print("=== 采样起点 %s 条数=%d ===" % (time.strftime("%H:%M:%S"), prev))
    for d in STEPS:
        time.sleep(d)
        n, dist = db_rows()
        if n is None:
            print("  +%ds 读取失败" % d)
            continue
        print("  +%ds %s 条数=%d" % (d, time.strftime("%H:%M:%S"), n))
        if n != prev:
            # 变了不算完：继续每秒跟，直到连续 5 秒不动，才能看到最终涨到多少
            print(">>> 开始变化 %d -> %d，分布 %s" % (prev, n, dist))
            print("hits =", prop("sys.cubclone.hook.lw.hits"))
            stable = 0
            last = n
            i = 0
            while stable < 5 and i < 120:
                time.sleep(1)
                i += 1
                m, md = db_rows()
                if m is None:
                    continue
                if m == last:
                    stable += 1
                else:
                    print("  +%ds后 %s 条数=%d 分布=%s" % (i, time.strftime("%H:%M:%S"), m, md))
                    last = m
                    stable = 0
            print("=== 最终 %d（起点 %d，涨 %d），hits = %s ===" % (
                last, start, last - start, prop("sys.cubclone.hook.lw.hits")))
            return 2
        prev = n
    print("=== 全程未变，稳定在 %d ===" % prev)
    return 0


def main():
    args = sys.argv[1:] or ["baseline"]
    rc = 0
    for a in args:
        if a == "baseline":
            baseline()
        elif a == "sample":
            rc = max(rc, sample())
        else:
            print("未知命令:", a)
            rc = 1
    return rc


if __name__ == "__main__":
    sys.exit(main())
