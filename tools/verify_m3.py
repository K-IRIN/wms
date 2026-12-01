"""M3 交通内核验收：24 车 48 单，8 月台（4 收 4 发）单向流。

判定（任一不满足 → 退出码 1）：
  1) 48/48 全部完成（status=6）
  2) 取消数 = 0
  3) metrics.deadlockBreaks = 0（没有触发破环兜底）
  4) tickP99 < 200ms
  5) 同一 AGV 不得同时有 2 条活跃任务
证据写入 docs/evidence/M3-交通内核.md
"""
import json
import statistics
import sys
import time

import api
import bench

TIMEOUT = 600


def tasks_of(token, page_size=200):
    rows = []
    page = 1
    while True:
        body = bench.call("GET", f"/agv/task/page?pageNum={page}&pageSize={page_size}", token=token)
        data = body.get("data") or {}
        batch = data.get("records") or []
        rows.extend(batch)
        if len(rows) >= (data.get("total") or 0) or not batch:
            return rows
        page += 1


def main():
    token = bench.login()
    docks, shelves = bench.resolve_scene(token)
    bench.call("POST", "/agv/task/reset", {"agvCount": 24, "strategy": "nearest"}, token=token)

    # 8 月台 × 12 单，单向流：收货门 → 货位，货位 → 发货门
    routes = bench.build_routes(docks, shelves, 48, __import__("random").Random(20261130))
    started = time.time()
    for (src, dst) in routes:
        body = bench.call("POST", "/agv/task/batch",
                          {"count": 1, "fromLocationId": int(src), "toLocationId": int(dst),
                           "priority": 0, "taskType": "M3验收"}, token=token)
        if body.get("code") != 200:
            print("建单失败:", body)
            return 1

    rows = []
    while time.time() - started < TIMEOUT:
        rows = tasks_of(token)
        active = [r for r in rows if r.get("status") in (0, 1, 2, 3, 4, 5)]
        if not active:
            break
        time.sleep(2)
    wall = time.time() - started

    done = [r for r in rows if r.get("status") == 6]
    cancelled = [r for r in rows if r.get("status") == 7]
    metrics = bench.call("GET", "/agv/engine/metrics", token=token).get("data") or {}
    p99 = metrics.get("tickP99Ms") or 0
    breaks = metrics.get("deadlockBreaks") or 0
    traffic = metrics.get("traffic") or {}

    # 同一车辆重复派单
    by_agv = {}
    for r in rows:
        if r.get("status") in (1, 2, 3, 4, 5) and r.get("agvId"):
            by_agv.setdefault(r["agvId"], []).append(r["id"])
    dup = {k: v for k, v in by_agv.items() if len(v) > 1}

    checks = [
        ("48/48 完成", len(done) == 48, f"{len(done)}/48"),
        ("取消数 = 0", len(cancelled) == 0, str(len(cancelled))),
        ("deadlockBreaks = 0", breaks == 0, str(breaks)),
        ("tickP99 < 200ms", p99 < 200, f"{p99}ms"),
        ("无重复派单", not dup, json.dumps(dup, ensure_ascii=False)),
    ]
    ok = all(c[1] for c in checks)

    lines = ["# M3 交通内核验收（24 车 / 48 单 / 8 月台）", "",
             f"- 时间：{time.strftime('%Y-%m-%d %H:%M:%S')}",
             f"- 墙钟：{wall:.1f}s",
             f"- 完成：{len(done)}/48，取消：{len(cancelled)}",
             f"- tickP99：{p99}ms，deadlockBreaks：{breaks}，deadlockCount：{metrics.get('deadlockCount')}",
             f"- traffic：{json.dumps(traffic, ensure_ascii=False)}", "",
             "| 判定 | 结果 | 实测 |", "|---|---|---|"]
    for name, passed, actual in checks:
        lines.append(f"| {name} | {'PASS' if passed else 'FAIL'} | {actual} |")
    lines += ["", f"## 结论：{'PASS' if ok else 'FAIL'}", ""]

    text = "\n".join(lines)
    print(text)
    with open("docs/evidence/M3-交通内核.md", "w", encoding="utf-8") as f:
        f.write(text + "\n")
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main())
