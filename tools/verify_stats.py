"""M6.5 统计指标对账：前端接口 `/agv/task/stat` vs 数据库直算。

四个指标：
  1) 完成率 completionRate
  2) 平均任务耗时 avgDurationSec
  3) 设备利用率 utilization（按 AgvStats 同一口径在 Python 独立复算）
  4) 告警/故障数 faultCount / alertCount

做法：重置 8 车 → 建 6 条任务 → 等收敛 → 连续两次取接口（稳定性）→ SQL 直算 →
逐项比对；差异超阈值即 FAIL。证据：docs/evidence/M6.5-统计对账.md
"""
import io
import os
import random
import subprocess
import sys
import time

import bench

EVID = "docs/evidence/M6.5-统计对账.md"
FLEET = 8


def mysql_rows(sql):
    env = dict(os.environ)
    env.setdefault("MYSQL_PWD", "123456")
    p = subprocess.run(
        ["mysql", "-uroot", "-N", "-B", "--default-character-set=utf8mb4", "-e", "USE wms;" + sql],
        capture_output=True, text=True, encoding="utf-8", env=env)
    if p.returncode != 0:
        raise SystemExit("mysql 失败：" + (p.stderr or "")[:300])
    return [line.split("\t") for line in p.stdout.strip().splitlines() if line]


def sql_metrics():
    total, done = mysql_rows("SELECT COUNT(*), SUM(status=6) FROM wms_agv_task;")[0]
    total = int(total)
    done = int(done or 0)
    avg = mysql_rows(
        "SELECT IFNULL(ROUND(AVG(TIMESTAMPDIFF(SECOND, start_time, finish_time)),1),0) "
        "FROM wms_agv_task WHERE status=6 AND start_time IS NOT NULL AND finish_time IS NOT NULL;")[0][0]
    fault = int(mysql_rows("SELECT COUNT(*) FROM wms_agv_log WHERE log_type='故障';")[0][0])
    alert = int(mysql_rows("SELECT COUNT(*) FROM wms_agv_log WHERE log_type='告警';")[0][0])
    enabled = int(mysql_rows("SELECT COUNT(*) FROM wms_agv_device WHERE enabled=1;")[0][0])

    rows = mysql_rows(
        "SELECT status, IFNULL(DATE_FORMAT(start_time,'%Y-%m-%d %H:%i:%s'),'-'), "
        "IFNULL(DATE_FORMAT(finish_time,'%Y-%m-%d %H:%i:%s'),'-') FROM wms_agv_task;")

    def parse(s):
        return None if not s or s == "-" else time.mktime(time.strptime(s, "%Y-%m-%d %H:%M:%S"))

    now = time.time()
    window_start = now - 24 * 3600
    starts = [parse(r[1]) for r in rows if len(r) >= 3]
    starts = [s for s in starts if s is not None and s > window_start]
    window = max(3600, now - min(starts)) if starts else 3600

    busy = 0.0
    for status, st, fi in rows:
        st = parse(st)
        if st is None or st > now:
            continue
        if fi:
            end = parse(fi)
        elif status.isdigit() and 1 <= int(status) <= 5:
            end = now
        else:
            continue
        s = max(st, window_start)
        if end and end > s:
            busy += end - s
    util = 0 if enabled <= 0 else min(100.0, busy / (enabled * window) * 100)

    return {
        "totalTask": total,
        "totalDone": done,
        "completionRate": 0 if total == 0 else round(done * 100.0 / total, 1),
        "avgDurationSec": float(avg),
        "faultCount": fault,
        "alertCount": alert,
        "enabledAgv": enabled,
        "utilization": round(util, 1),
    }


def main():
    token = bench.login()
    bench.call("POST", "/agv/task/reset", {"agvCount": FLEET, "strategy": "nearest"}, token)
    docks, shelves = bench.resolve_scene(token)
    routes = bench.build_routes(docks, shelves, 6, random.Random(20261201))
    for r in routes:
        bench.call("POST", "/agv/task/batch",
                   {"count": 1, "fromLocationId": r[0], "toLocationId": r[1],
                    "priority": 0, "taskType": "M6.5统计对账"}, token)

    end = time.time() + 420
    while time.time() < end:
        rows = bench.task_rows(token)
        if rows and all(r.get("status") in (6, 7) for r in rows):
            break
        time.sleep(2)

    a = bench.call("GET", "/agv/task/stat", None, token)["data"]
    time.sleep(2)
    b = bench.call("GET", "/agv/task/stat", None, token)["data"]
    db = sql_metrics()

    checks = []

    def add(name, api_val, db_val, tol, note=""):
        ok = api_val is not None and abs(float(api_val) - float(db_val)) <= tol
        checks.append((name, ok, api_val, db_val, tol, note))

    add("总任务数", a.get("totalTask"), db["totalTask"], 0)
    add("已完成数", a.get("totalDone"), db["totalDone"], 0)
    add("完成率(%)", a.get("completionRate"), db["completionRate"], 0.1)
    add("平均耗时(s)", a.get("avgDurationSec"), db["avgDurationSec"], 1.5, "data drift")
    add("故障数", a.get("faultCount"), db["faultCount"], 0)
    add("告警数", a.get("alertCount"), db["alertCount"], 0)
    add("利用率(%)", a.get("utilization"), db["utilization"], 1.0, "now()-drift")
    add("启用车辆", a.get("enabledAgv"), db["enabledAgv"], 0)

    stable = all(a.get(k) == b.get(k) for k in
                 ("totalTask", "totalDone", "completionRate", "faultCount", "alertCount", "enabledAgv"))
    ok = all(c[1] for c in checks) and stable

    lines = ["# M6.5 统计指标对账（接口 vs SQL 直算）", "",
             f"- 时间：{time.strftime('%Y-%m-%d %H:%M:%S')}",
             f"- 场景：{FLEET} 车、6 条任务（等待收敛后快照）", "",
             "| 指标 | 接口值 | SQL 直算 | 容差 | 结果 |", "|---|---|---|---|---|"]
    for name, passed, api, dbv, tol, _note in checks:
        lines.append(f"| {name} | {api} | {dbv} | ±{tol} | {'PASS' if passed else 'FAIL'} |")
    lines += ["", f"- 接口两次快照稳定：{'是' if stable else '否'}", "",
              f"## 结论：{'PASS' if ok else 'FAIL'}", "",
              "口径说明：完成率=已完成/总任务；平均耗时仅取 start/finish 都有的已完成任务；",
              "利用率按 AgvStats 规则（近 24h 忙碌秒 /（启用车数×窗口），窗口=最早 start→now，最小 1h）在 Python 独立复算；",
              "告警/故障数取 `wms_agv_log.log_type`。", ""]
    text = "\n".join(lines)
    print(text)
    open(EVID, "w", encoding="utf-8", newline="\n").write(text)
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main())
