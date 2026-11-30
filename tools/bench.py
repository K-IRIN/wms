# -*- coding: utf-8 -*-
"""M0 基准测试骨架：一键 重置 -> 建单 -> 等收敛 -> 输出指标。

用法示例：
  python tools/bench.py --fleet 12 --tasks 12 --strategy nearest --repeat 3
  python tools/bench.py --fleet 8  --tasks 8  --strategy batch   --repeat 3 --seed 7

设计约束（M0）：
  - 只做测量，不改调度逻辑；
  - 场景与路线由 seed 决定，同一 seed 的建单集合完全一致；
  - makespan = 最后一单 dropDoneTime（缺省 finishTime）− 第一单 createTime；
  - cancelled 单独统计，绝不并入 done；
  - 指标口径见 docs/多AGV调度-最优方案-v3.md §6.3。
"""
import argparse
import csv
import datetime
import json
import os
import random
import statistics
import sys
import time
import urllib.error
import urllib.request

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(0, os.path.join(ROOT, "tools"))
import api  # noqa: E402

BASE = "http://localhost:8080/api"
DEFAULT_CSV = os.path.join(ROOT, "docs", "evidence", "M0-bench.csv")
DEFAULT_MD = os.path.join(ROOT, "docs", "evidence", "M0-bench.md")

# 4 个月台：inbound = 月台 -> 货位；outbound = 货位 -> 月台
INBOUND = ["A01-DOCK", "A01-DOCK-N"]
OUTBOUND = ["A01-DOCK-OUT", "A01-DOCK-NOUT"]
FIELDS = [
    "ts", "layout", "fleet", "tasks", "strategy", "seed", "repeat",
    "converged", "makespan_s", "wall_s", "done", "cancelled", "total",
    "completion_rate", "avg_wait_s", "p95_wait_s", "empty_rate",
    "fleet_util", "deadlock_breaks", "congestion", "replans",
    "charge_queue_s", "tick_p99_ms", "min_battery",
]


def call(method, path, body=None, token=None):
    data = None if body is None else json.dumps(body).encode("utf-8")
    req = urllib.request.Request(BASE + path, data=data, method=method)
    req.add_header("Content-Type", "application/json")
    if token:
        req.add_header("Authorization", "Bearer " + token)
    try:
        with urllib.request.urlopen(req, timeout=30) as resp:
            return json.loads(resp.read().decode("utf-8"))
    except urllib.error.HTTPError as e:
        return json.loads(e.read().decode("utf-8") or "{}")


def login():
    api.do_login("admin", "123456")
    return api.read_token()


def locations(token):
    rows = call("GET", "/base/location/all", None, token).get("data") or []
    if isinstance(rows, dict):
        rows = rows.get("records") or []
    return rows


def resolve_scene(token):
    rows = locations(token)
    by_code = {r.get("locationCode"): r for r in rows}
    docks = {}
    for code in INBOUND + OUTBOUND:
        if code not in by_code:
            raise SystemExit("缺少月台 %s：请先执行 sql/wms.sql 的月台数据" % code)
        docks[code] = by_code[code]["id"]
    shelves = sorted({r["id"] for r in rows
                      if str(r.get("locationCode", "")).startswith("A02-")
                      and r.get("posY", r.get("pos_y")) != 0})
    if len(shelves) < 24:
        raise SystemExit("货位不足 24 个，实际 %d" % len(shelves))
    return docks, shelves


def build_routes(docks, shelves, count, rng):
    """按 seed 生成 count 条路线，四种门轮转，货位随机不重复。"""
    pool = list(shelves)
    rng.shuffle(pool)
    routes = []
    for i in range(count):
        shelf = pool[i % len(pool)]
        if i % 2 == 0:
            dock = INBOUND[(i // 2) % len(INBOUND)]
            routes.append((docks[dock], shelf))
        else:
            dock = OUTBOUND[(i // 2) % len(OUTBOUND)]
            routes.append((shelf, docks[dock]))
    return routes


def parse_dt(value):
    if not value:
        return None
    try:
        return datetime.datetime.fromisoformat(str(value).replace("Z", "+00:00"))
    except ValueError:
        return None


def task_rows(token):
    r = call("GET", "/agv/task/page?pageNum=1&pageSize=500", None, token)
    return (r.get("data") or {}).get("records") or []


def compute(rows):
    total = len(rows)
    done = [r for r in rows if r.get("status") == 6]
    cancelled = [r for r in rows if r.get("status") == 7]
    makespan = None
    if done and total:
        starts = [parse_dt(r.get("createTime")) for r in rows]
        ends = []
        for r in done:
            end = parse_dt(r.get("dropDoneTime")) or parse_dt(r.get("finishTime"))
            if end:
                ends.append(end)
        starts = [t for t in starts if t]
        if starts and ends:
            makespan = round((max(ends) - min(starts)).total_seconds(), 1)
    waits = []
    for r in rows:
        start = parse_dt(r.get("startTime"))
        create = parse_dt(r.get("createTime"))
        if start and create:
            waits.append(max(0.0, (start - create).total_seconds()))
    waits_sorted = sorted(waits)
    p95 = None
    if waits_sorted:
        idx = min(len(waits_sorted) - 1, max(0, int(round(0.95 * (len(waits_sorted) - 1)))))
        p95 = round(waits_sorted[idx], 1)
    empty = sum((r.get("emptyDistance") or 0) for r in rows)
    loaded = sum((r.get("loadedDistance") or 0) for r in rows)
    distance = empty + loaded
    return {
        "done": len(done),
        "cancelled": len(cancelled),
        "total": total,
        "completion_rate": round(100.0 * len(done) / total, 1) if total else 0.0,
        "makespan_s": makespan,
        "avg_wait_s": round(statistics.mean(waits), 2) if waits else None,
        "p95_wait_s": p95,
        "empty_rate": round(100.0 * empty / distance, 1) if distance else None,
    }


def one_run(token, docks, shelves, args, repeat_index):
    rng = random.Random(args.seed)
    routes = build_routes(docks, shelves, args.tasks, rng)
    call("POST", "/agv/task/reset",
         {"agvCount": args.fleet, "strategy": args.strategy}, token)
    time.sleep(2)
    for f, t in routes:
        r = call("POST", "/agv/task/batch",
                 {"count": 1, "fromLocationId": f, "toLocationId": t,
                  "priority": 1, "taskType": "M0-" + args.strategy}, token)
        if r.get("code") != 200:
            print("建单失败：%s %s" % (r.get("code"), r.get("msg")), flush=True)
    start = time.time()
    rows = []
    converged = False
    while time.time() - start < args.timeout:
        rows = task_rows(token)
        alive = [r for r in rows if r.get("status") in (0, 1, 2, 3, 4, 5)]
        if rows and not alive:
            converged = True
            break
        time.sleep(2)
    wall_s = round(time.time() - start, 1)
    m = call("GET", "/agv/engine/metrics", None, token).get("data") or {}
    c = compute(rows)
    fleet_util = None
    if c["makespan_s"] and args.fleet:
        busy = 0.0
        for r in rows:
            a, b = parse_dt(r.get("startTime")), parse_dt(r.get("finishTime"))
            if a and b:
                busy += (b - a).total_seconds()
        fleet_util = round(100.0 * busy / (args.fleet * c["makespan_s"]), 1)
    return {
        "ts": time.strftime("%Y-%m-%d %H:%M:%S"),
        "layout": args.layout,
        "fleet": args.fleet,
        "tasks": args.tasks,
        "strategy": args.strategy,
        "seed": args.seed,
        "repeat": repeat_index,
        "converged": converged,
        "makespan_s": c["makespan_s"],
        "wall_s": wall_s,
        "done": c["done"],
        "cancelled": c["cancelled"],
        "total": c["total"],
        "completion_rate": c["completion_rate"],
        "avg_wait_s": c["avg_wait_s"],
        "p95_wait_s": c["p95_wait_s"],
        "empty_rate": c["empty_rate"],
        "fleet_util": fleet_util,
        "deadlock_breaks": m.get("deadlockCount"),
        "congestion": m.get("congestionCount"),
        "replans": m.get("replanCount"),
        "charge_queue_s": m.get("chargeQueueSec"),
        "tick_p99_ms": m.get("tickP99Ms"),
        "min_battery": m.get("minBattery"),
    }


def write_csv(path, rows):
    os.makedirs(os.path.dirname(path), exist_ok=True)
    new = not os.path.exists(path)
    with open(path, "a", encoding="utf-8-sig", newline="") as fp:
        w = csv.DictWriter(fp, fieldnames=FIELDS)
        if new:
            w.writeheader()
        for r in rows:
            w.writerow({k: r.get(k) for k in FIELDS})


def summarize(rows):
    """按 (fleet, tasks, strategy) 聚合：中位数 ± 标准差。"""
    groups = {}
    for r in rows:
        groups.setdefault((r["fleet"], r["tasks"], r["strategy"]), []).append(r)
    lines = ["| 车队 | 任务 | 策略 | 次数 | makespan 中位(s) | 完成率(%) | 取消 | 平均等待(s) | 空驶率(%) | tickP99(ms) |",
             "|---|---|---|---|---|---|---|---|---|---|"]
    for key in sorted(groups):
        g = groups[key]
        ms = [x["makespan_s"] for x in g if x["makespan_s"] is not None]
        cr = [x["completion_rate"] for x in g if x["completion_rate"] is not None]
        aw = [x["avg_wait_s"] for x in g if x["avg_wait_s"] is not None]
        er = [x["empty_rate"] for x in g if x["empty_rate"] is not None]
        tp = [x["tick_p99_ms"] for x in g if x["tick_p99_ms"] is not None]
        canc = sum(x["cancelled"] or 0 for x in g)
        def med(v):
            return "%.1f ± %.1f" % (statistics.median(v), statistics.pstdev(v)) if len(v) > 1 else (
                "%.1f" % v[0] if v else "-")
        lines.append("| %s | %s | %s | %d | %s | %s | %d | %s | %s | %s |" % (
            key[0], key[1], key[2], len(g), med(ms), med(cr), canc, med(aw), med(er), med(tp)))
    return "\n".join(lines)


def main():
    ap = argparse.ArgumentParser(description="M0 确定性基准")
    ap.add_argument("--fleet", type=int, required=True)
    ap.add_argument("--tasks", type=int, required=True)
    ap.add_argument("--strategy", default="nearest",
                    choices=["nearest", "nearest-load", "batch"])
    ap.add_argument("--seed", type=int, default=20261130)
    ap.add_argument("--repeat", type=int, default=1)
    ap.add_argument("--timeout", type=int, default=600)
    ap.add_argument("--layout", default="v1")
    ap.add_argument("--csv", default=DEFAULT_CSV)
    ap.add_argument("--md", default=DEFAULT_MD)
    args = ap.parse_args()

    token = login()
    docks, shelves = resolve_scene(token)
    rows = []
    for i in range(args.repeat):
        r = one_run(token, docks, shelves, args, i + 1)
        rows.append(r)
        print("[%d/%d] fleet=%s tasks=%s strategy=%s makespan=%ss done=%s/%s cancelled=%s converged=%s wall=%ss"
              % (i + 1, args.repeat, args.fleet, args.tasks, args.strategy,
                 r["makespan_s"], r["done"], r["total"], r["cancelled"],
                 r["converged"], r["wall_s"]), flush=True)
        write_csv(args.csv, [r])

    print()
    print(summarize(rows))
    signature = {k: [x[k] for x in rows] for k in
                 ("makespan_s", "done", "cancelled", "total", "avg_wait_s", "empty_rate")}
    same = all(len(set(str(v) for v in vals)) == 1 for vals in signature.values())
    print("\n三次结果是否完全一致（makespan/done/cancelled/total/avg_wait/empty_rate）：%s"
          % ("是" if same else "否"))
    os.makedirs(os.path.dirname(args.md), exist_ok=True)
    with open(args.md, "w", encoding="utf-8") as fp:
        fp.write("# M0 bench：%s\n\n" % time.strftime("%Y-%m-%d %H:%M:%S"))
        fp.write("参数：fleet=%s tasks=%s strategy=%s seed=%s repeat=%s layout=%s\n\n"
                 % (args.fleet, args.tasks, args.strategy, args.seed, args.repeat, args.layout))
        fp.write(summarize(rows) + "\n\n")
        fp.write("三次一致：%s\n" % ("是" if same else "否"))
    print("CSV: %s\nMD : %s" % (args.csv, args.md))
    sys.exit(0 if same else 2)


if __name__ == "__main__":
    main()
