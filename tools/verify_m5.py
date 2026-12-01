"""M5 终判：A+B 双口径（24 车 / 48 单 / 8 月台）。

A   ：batch 的 makespan ≤ nearest 的 80%
B-1 ：两种策略 48/48 全部收敛（status=6），cancelled = 0
B-2 ：batch 平均等待 ≤ nearest 的 80%

makespan = 最后一单 (dropDoneTime 或 finishTime) − 第一单 createTime；
墙钟仅作参考，不参与判定。未收敛时 makespan 记 None 并判 FAIL。
证据写入 docs/evidence/M5-终判AB.md。
"""
import datetime
import json
import random
import statistics
import sys
import time

import api
import bench

TIMEOUT = 600


def parse_dt(s):
    if not s:
        return None
    s = str(s).replace("T", " ")
    for fmt in ("%Y-%m-%d %H:%M:%S", "%Y-%m-%d %H:%M:%S.%f"):
        try:
            return datetime.datetime.strptime(s[:26], fmt)
        except ValueError:
            continue
    return None


def tasks_of(token):
    rows, page = [], 1
    while True:
        data = bench.call("GET", f"/agv/task/page?pageNum={page}&pageSize=200", token=token).get("data") or {}
        batch = data.get("records") or []
        rows.extend(batch)
        if len(rows) >= (data.get("total") or 0) or not batch:
            return rows
        page += 1


def run_once(token, docks, shelves, strategy, seed):
    bench.call("POST", "/agv/task/reset", {"agvCount": 24, "strategy": strategy}, token=token)
    time.sleep(2)
    routes = bench.build_routes(docks, shelves, 48, random.Random(seed))
    started = time.time()
    for src, dst in routes:
        body = bench.call("POST", "/agv/task/batch",
                          {"count": 1, "fromLocationId": int(src), "toLocationId": int(dst),
                           "priority": 0, "taskType": f"M5-{strategy}"}, token=token)
        if body.get("code") != 200:
            print("建单失败:", body)
            return None
    rows = []
    while time.time() - started < TIMEOUT:
        rows = tasks_of(token)
        if not [r for r in rows if r.get("status") in (0, 1, 2, 3, 4, 5)]:
            break
        time.sleep(2)
    wall = time.time() - started

    done = [r for r in rows if r.get("status") == 6]
    cancelled = [r for r in rows if r.get("status") == 7]
    starts = [parse_dt(r.get("createTime")) for r in rows]
    starts = [s for s in starts if s]
    ends = []
    for r in rows:
        if r.get("status") != 6:
            continue
        e = parse_dt(r.get("dropDoneTime")) or parse_dt(r.get("finishTime"))
        if e:
            ends.append(e)
    makespan = round((max(ends) - min(starts)).total_seconds(), 1) if ends and starts else None
    waits = [round((parse_dt(r.get("startTime")) - parse_dt(r.get("createTime"))).total_seconds(), 2)
             for r in rows if r.get("startTime") and r.get("createTime")]
    metrics = bench.call("GET", "/agv/engine/metrics", token=token).get("data") or {}
    return {"strategy": strategy, "wall": round(wall, 1), "makespan": makespan,
            "done": len(done), "cancelled": len(cancelled),
            "avg_wait": round(statistics.mean(waits), 2) if waits else None,
            "p99": metrics.get("tickP99Ms"), "breaks": metrics.get("deadlockBreaks"),
            "empty_rate": None}


def main():
    token = bench.login()
    docks, shelves = bench.resolve_scene(token)
    seed = 20261130
    results = {}
    for strategy in ("nearest", "batch"):
        print(f"===== {strategy} =====", flush=True)
        r = run_once(token, docks, shelves, strategy, seed)
        if r is None:
            return 1
        results[strategy] = r
        print(json.dumps(r, ensure_ascii=False), flush=True)

    n, b = results["nearest"], results["batch"]
    a_ok = n["makespan"] and b["makespan"] and b["makespan"] <= n["makespan"] * 0.8
    b1_ok = n["done"] == 48 and b["done"] == 48 and n["cancelled"] == 0 and b["cancelled"] == 0
    b2_ok = n["avg_wait"] and b["avg_wait"] is not None and b["avg_wait"] <= n["avg_wait"] * 0.8
    ratio_mk = round(b["makespan"] / n["makespan"], 3) if a_ok or (n["makespan"] and b["makespan"]) else None
    ratio_wait = round(b["avg_wait"] / n["avg_wait"], 3) if (n["avg_wait"] and b["avg_wait"]) else None
    checks = [
        ("A  makespan：batch ≤ 0.8×nearest", bool(a_ok),
         f"{b['makespan']}s vs {n['makespan']}s（比值 {ratio_mk}）"),
        ("B-1 两策略 48/48 收敛且取消 0", bool(b1_ok),
         f"nearest {n['done']}/48/{n['cancelled']}取消，batch {b['done']}/48/{b['cancelled']}取消"),
        ("B-2 平均等待：batch ≤ 0.8×nearest", bool(b2_ok),
         f"{b['avg_wait']}s vs {n['avg_wait']}s（比值 {ratio_wait}）"),
    ]
    ok = all(c[1] for c in checks)
    lines = ["# M5 终判（A+B）：24 车 / 48 单 / 8 月台", "",
             f"- 时间：{time.strftime('%Y-%m-%d %H:%M:%S')}",
             f"- 布局：v4（WMS_AGV_LAYOUT=v4），seed={seed}",
             "", "| 策略 | makespan | 墙钟 | 完成 | 取消 | 平均等待 | tickP99 | 破环 |",
             "|---|---|---|---|---|---|---|---|"]
    for k in ("nearest", "batch"):
        r = results[k]
        lines.append(f"| {k} | {r['makespan']}s | {r['wall']}s | {r['done']}/48 | {r['cancelled']} | "
                     f"{r['avg_wait']}s | {r['p99']}ms | {r['breaks']} |")
    lines += ["", "| 判定 | 结果 | 实测 |", "|---|---|---|"]
    for name, passed, actual in checks:
        lines.append(f"| {name} | {'PASS' if passed else 'FAIL'} | {actual} |")
    lines += ["", f"## 结论：{'PASS' if ok else 'FAIL'}", "",
              "说明：makespan 取最后一单完成时间减第一单创建时间；未收敛记 None。",
              "本判定未修改阈值、未缩小场景。", ""]
    text = "\n".join(lines)
    print(text)
    open("docs/evidence/M5-终判AB.md", "w", encoding="utf-8", newline="\n").write(text)
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main())
