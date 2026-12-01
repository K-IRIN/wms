#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""M10 启动恢复验收：kill -9 后端 → 重启 → 30s 内不应存在"永久 RUNNING 无车"的任务。

判定口径（与 v3 §6.4 一致）：
  1. kill 前必须存在在途任务（status 1..5 且 agv_id 非空），否则场景无意义；
  2. 重启后 30s 内，全库 status 1..5 且 agv_id 非空 的任务数必须为 0；
  3. 被回收的任务 error_msg 必须写明"服务重启"；
  4. 重启后 status=1（运行中）的 AGV 数量必须为 0（都回到空闲）。
"""
import os
import subprocess
import sys
import time
import urllib.request

import api

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
EVIDENCE = os.path.join(ROOT, "docs", "evidence", "M10-启动恢复.md")


def mysql_scalar(sql: str) -> str:
    env = dict(os.environ)
    env.setdefault("DB_PASSWORD", "123456")
    cmd = [
        "mysql", "-uroot", "-p" + env["DB_PASSWORD"], "-N", "-B", "wms", "-e", sql,
    ]
    out = subprocess.run(cmd, capture_output=True, text=True, env=env, timeout=60)
    if out.returncode != 0:
        raise RuntimeError("mysql failed: " + out.stderr.strip())
    return out.stdout.strip()


def count_inflight_with_agv() -> int:
    return int(mysql_scalar(
        "SELECT COUNT(*) FROM wms_agv_task WHERE status BETWEEN 1 AND 5 AND agv_id IS NOT NULL"))


def count_running_agv() -> int:
    return int(mysql_scalar("SELECT COUNT(*) FROM wms_agv_device WHERE status = 1"))


def count_recycled() -> int:
    return int(mysql_scalar(
        "SELECT COUNT(*) FROM wms_agv_task WHERE status = 0 AND error_msg LIKE '%服务重启%'"))


def wait_http(timeout=120) -> bool:
    deadline = time.time() + timeout
    while time.time() < deadline:
        try:
            urllib.request.urlopen("http://localhost:8080/api/auth/captcha", timeout=3).read()
            return True
        except Exception:
            time.sleep(2)
    return False


def main() -> int:
    lines = []

    def say(msg: str) -> None:
        print(msg, flush=True)
        lines.append(msg)

    say("== M10 启动恢复验收 ==")
    if api.do_login("admin", "123456") != 0:
        say("FAIL 登录失败")
        return 1
    token = api.read_token()
    if not token:
        say("FAIL 未取得 token")
        return 1

    # 1) 造在途任务
    api.request("POST", "/agv/task/reset", {"agvCount": 8, "strategy": "nearest"}, token)
    api.request("POST", "/agv/task/batch", {
        "count": 4, "fromLocationId": 4, "toLocationId": 30,
        "priority": 1, "taskType": "M10恢复验收"}, token)
    deadline = time.time() + 60
    inflight = 0
    while time.time() < deadline:
        inflight = count_inflight_with_agv()
        if inflight >= 2:
            break
        time.sleep(2)
    say("kill 前在途任务（status 1..5 且有车）：%d" % inflight)
    if inflight < 2:
        say("FAIL 场景未建立：没有在途任务，无法验证恢复")
        return 1

    # 2) kill -9（Windows 下 Stop-Process -Force 等价）
    subprocess.run(
        ["pwsh", "-NoProfile", "-Command", "Get-Process java -ErrorAction SilentlyContinue | Stop-Process -Force"],
        check=False,
    )
    say("已强制结束后端进程")

    # 3) 重启（run-backend.ps1 自己加载 .tmp/secrets.ps1）
    subprocess.Popen(
        ["pwsh", "-NoProfile", "-ExecutionPolicy", "Bypass", "-File", os.path.join(ROOT, "tools", "run-backend.ps1")],
        cwd=ROOT, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
    )
    t0 = time.time()
    if not wait_http():
        say("FAIL 重启后 120s 内未恢复服务")
        return 1
    say("后端重启完成，用时 %.1fs" % (time.time() - t0))

    # 4) 30s 内不得有永久 RUNNING 无车
    deadline = time.time() + 30
    left = count_inflight_with_agv()
    while time.time() < deadline and left > 0:
        time.sleep(2)
        left = count_inflight_with_agv()
    recycled = count_recycled()
    running = count_running_agv()
    say("重启后 30s：在途且有车任务 %d 条（要求 0）" % left)
    say("被回收任务（error_msg 含“服务重启”）%d 条（要求 ≥1）" % recycled)
    say("运行中 AGV %d 台（要求 0）" % running)

    ok = left == 0 and recycled >= 1 and running == 0
    say("结论：%s" % ("PASS 启动恢复生效，无“永久 RUNNING 无车”任务" if ok else "FAIL"))

    os.makedirs(os.path.dirname(EVIDENCE), exist_ok=True)
    with open(EVIDENCE, "w", encoding="utf-8") as f:
        f.write("# M10 启动恢复验收（kill -9 → 重启）\n\n```\n")
        f.write("\n".join(lines))
        f.write("\n```\n")
    say("证据：docs/evidence/M10-启动恢复.md")
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main())
