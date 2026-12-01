# -*- coding: utf-8 -*-
"""阶段 9.6 验收：多车路径优化（A 视觉已在 9.5、B 物理一致、C A*+预约、D 批量匹配）。

验收口径（A + B 双重，必须同时满足）：
  A：48 单场景中，batch 完成时间 <= nearest 的 80%
  B：48 单全部收敛，且 batch 平均等待车数 <= nearest 的 80%

场景：4 个月台 x 12 单，单向流
  - 西侧两个月台（A01-DOCK、A01-DOCK-N）是收货口：月台 -> 货位
  - 东侧两个月台（A01-DOCK-OUT、A01-DOCK-NOUT）是发货口：货位 -> 月台
所有路线引用真实库位，禁止 resolvePos 兜底坐标。
"""
import datetime
import json
import os
import sys
import time
import urllib.request
import urllib.error

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(0, os.path.join(ROOT, "tools"))
import api  # noqa: E402

BASE = "http://localhost:8080/api"
EVIDENCE = "docs/evidence/阶段9.6-路径优化.md"
LOG = []

# 4 个月台：代码 -> 方向（inbound=月台到货位，outbound=货位到月台）
DOCK_CODES = ["A01-DOCK", "A01-DOCK-N", "A01-DOCK-OUT", "A01-DOCK-NOUT"]
INBOUND = {"A01-DOCK", "A01-DOCK-N"}
TASKS_PER_DOCK = 12


def log(line=""):
    print(line, flush=True)
    LOG.append(line)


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


def login(user, pwd):
    api.do_login(user, pwd)
    return api.read_token()


def metrics(token):
    return call("GET", "/agv/engine/metrics", None, token).get("data") or {}


def tasks(token):
    r = call("GET", "/agv/task/page?pageNum=1&pageSize=200", None, token)
    return (r.get("data") or {}).get("records") or []


def locations(token):
    r = call("GET", "/base/location/all", None, token)
    rows = r.get("data") or []
    if isinstance(rows, dict):
        rows = rows.get("records") or []
    return rows


def resolve_scene(token):
    """按 location_code 解析月台与货位 id，杜绝拿不存在的 id 去兜底。"""
    rows = locations(token)
    by_code = {r.get("locationCode"): r for r in rows}
    missing = [c for c in DOCK_CODES if c not in by_code]
    if missing:
        raise SystemExit("缺少月台：%s（先执行 sql 里新增的 4 个月台）" % missing)
    docks = {c: by_code[c]["id"] for c in DOCK_CODES}
    shelves = [r["id"] for r in rows
               if str(r.get("locationCode", "")).startswith("A02-") and r.get("posY", r.get("pos_y")) != 0]
    shelves = sorted(set(shelves))
    if len(shelves) < 24:
        raise SystemExit("货位不足 24 个，实际 %d" % len(shelves))
    return docks, shelves


# 策略编码 -> 引擎返回的中文标签（用于校验"切了策略"不是嘴上说说）
STRATEGY_LABEL = {
    "nearest": "就近分配",
    "nearest-load": "就近+负载惩罚",
    "batch": "BFS距离+匈牙利批量匹配",
}


def build_routes(docks, shelves):
    """4 门 x 12 单，单向流；相邻两门共用一组货位，避免同一货位被双向同时占用。"""
    half = shelves[:12]
    other = shelves[12:24]
    routes = []
    for code in DOCK_CODES:
        did = docks[code]
        pool = half if code in ("A01-DOCK", "A01-DOCK-OUT") else other
        for shelf in pool:
            routes.append((did, shelf) if code in INBOUND else (shelf, did))
    return routes


def _parse_dt(value):
    if not value:
        return None
    try:
        return datetime.datetime.fromisoformat(str(value).replace("Z", "+00:00"))
    except ValueError:
        return None


def compute_makespan(rows):
    """makespan = 最后一单 dropDoneTime（缺省 finishTime）− 第一单 createTime。

    未收敛时调用方写 None，禁止拿墙钟冒充 makespan。
    """
    starts = [_parse_dt(r.get("createTime")) for r in rows]
    ends = []
    for r in rows:
        if r.get("status") != 6:
            continue
        end = _parse_dt(r.get("dropDoneTime")) or _parse_dt(r.get("finishTime"))
        if end:
            ends.append(end)
    starts = [t for t in starts if t]
    if not starts or not ends:
        return None
    return round((max(ends) - min(starts)).total_seconds(), 1)


def run_experiment(token, strategy, routes, max_seconds=600, agv_count=24):
    call("POST", "/agv/task/reset", {"agvCount": agv_count, "strategy": strategy}, token)
    time.sleep(2)
    for f, t in routes:
        call("POST", "/agv/task/batch",
             {"count": 1, "fromLocationId": f, "toLocationId": t,
              "priority": 1, "taskType": "9.6-" + strategy}, token)
    start = time.time()
    done = 0
    cancelled = 0
    converged = False
    rows = []
    while time.time() - start < max_seconds:
        rows = tasks(token)
        alive = [r for r in rows if r.get("status") in (0, 1, 2, 3, 4, 5)]
        done = len([r for r in rows if r.get("status") == 6])
        cancelled = len([r for r in rows if r.get("status") == 7])
        if rows and not alive:
            converged = True
            break
        time.sleep(2)
    wall_s = round(time.time() - start, 1)
    makespan = compute_makespan(rows) if converged else None
    m = metrics(token)
    return {
        "strategy": strategy,
        "wall_s": wall_s,
        "makespan": makespan,
        "done": done,
        "cancelled": cancelled,
        "converged": converged,
        "total": len(rows),
        "deadlock": m.get("deadlockCount"),
        "congestion": m.get("congestionCount"),
        "avgWait": m.get("avgWaitAgvsPerTick"),
        "reserved": m.get("reservationCells"),
        "label": m.get("assignStrategyLabel"),
    }


def main():
    ok = True
    failed = []

    def check(cond, msg):
        nonlocal ok
        log(("  [ OK ] " if cond else "  [FAIL] ") + msg)
        if not cond:
            ok = False
            failed.append(msg)

    token = login("admin", "123456")
    docks, shelves = resolve_scene(token)
    routes = build_routes(docks, shelves)

    log("# 阶段 9.6 验收：多车路径优化")
    log("")
    log("- 时间：" + time.strftime("%Y-%m-%d %H:%M:%S"))
    log("- 场景：%d 个真实月台 x %d 单 = %d 单，单向流" % (len(DOCK_CODES), TASKS_PER_DOCK, len(routes)))
    log("- 月台 id：" + json.dumps(docks, ensure_ascii=False))
    log("")

    log("## 1. 策略开关")
    call("POST", "/agv/task/reset", {"agvCount": 24, "strategy": "nearest"}, token)
    time.sleep(1)
    m = metrics(token)
    check(m.get("assignStrategy") == "nearest", "可切回 nearest")
    check(m.get("assignStrategyLabel") == STRATEGY_LABEL["nearest"],
          "nearest 策略标签与策略对应：%r（期望 %r）" % (m.get("assignStrategyLabel"),
                                                       STRATEGY_LABEL["nearest"]))

    call("POST", "/agv/task/reset", {"agvCount": 24, "strategy": "batch"}, token)
    time.sleep(1)
    m = metrics(token)
    check(m.get("assignStrategy") == "batch", "可切到 batch（BFS+匈牙利）")
    label = m.get("assignStrategyLabel")
    check(bool(label) and label == STRATEGY_LABEL["batch"],
          "batch 策略标签与策略对应：%r（期望 %r）" % (label, STRATEGY_LABEL["batch"]))

    log("")
    log("## 2. 对照组 A：nearest（%d 单，4 门单向流）" % len(routes))
    a = run_experiment(token, "nearest", routes)
    log("  - makespan %ss，墙钟 %ss，完成 %s/%s，取消 %s，收敛 %s，deadlock %s 次，congestion %s 次，"
        "平均等待车数 %s，预约格 %s，标签 %r"
        % (a["makespan"], a["wall_s"], a["done"], a["total"], a["cancelled"], a["converged"],
           a["deadlock"], a["congestion"], a["avgWait"], a["reserved"], a["label"]))

    log("")
    log("## 3. 对照组 B：batch（%d 单，同路线）" % len(routes))
    b = run_experiment(token, "batch", routes)
    log("  - makespan %ss，墙钟 %ss，完成 %s/%s，取消 %s，收敛 %s，deadlock %s 次，congestion %s 次，"
        "平均等待车数 %s，预约格 %s，标签 %r"
        % (b["makespan"], b["wall_s"], b["done"], b["total"], b["cancelled"], b["converged"],
           b["deadlock"], b["congestion"], b["avgWait"], b["reserved"], b["label"]))

    log("")
    log("## 4. 对比（A + B 双重口径）")
    if a["done"] > 0 and b["done"] > 0 and a["avgWait"]:
        if a["makespan"] and b["makespan"]:
            ratio = b["makespan"] / a["makespan"]
            log("  - batch / nearest makespan 比 = %.3f" % ratio)
            check(b["makespan"] <= a["makespan"] * 0.8,
                  "A：batch makespan <= nearest 的 80%%（%ss vs %ss）"
                  % (b["makespan"], a["makespan"]))
        else:
            log("  - makespan 为 null（至少一组未收敛），A 无法比较")
            check(False, "A：batch makespan <= nearest 的 80%（未收敛，无法比较）")
        wait_ratio = (b["avgWait"] / a["avgWait"]) if a["avgWait"] else float("inf")
        log("  - batch / nearest 平均等待比 = %.3f" % wait_ratio)
        check(a["cancelled"] == 0 and b["cancelled"] == 0,
              "B-0：两组取消数必须为 0（nearest %s，batch %s）"
              % (a["cancelled"], b["cancelled"]))
        check(a["converged"] and b["converged"]
              and a["done"] == len(routes) and b["done"] == len(routes),
              "B-1：两组 %d 单全部收敛且全部完成（nearest %s/%s，batch %s/%s）"
              % (len(routes), a["done"], a["total"], b["done"], b["total"]))
        check(wait_ratio <= 0.8,
              "B-2：batch 平均等待 <= nearest 的 80%%（比 %.3f）" % wait_ratio)
    else:
        check(False, "对照组数据不完整，无法比较")

    log("")
    log("## 5. 结论")
    log("")
    if ok:
        log("**全部通过（A + B）**")
    else:
        log("**失败 %d 项**：" % len(failed))
        for f in failed:
            log("- " + f)
    log("")
    log("- 退出码：" + ("0" if ok else "1"))

    os.makedirs(os.path.dirname(EVIDENCE), exist_ok=True)
    with open(EVIDENCE, "w", encoding="utf-8") as fp:
        fp.write("\n".join(LOG) + "\n")
    print("证据已写入 " + EVIDENCE)
    sys.exit(0 if ok else 1)


if __name__ == "__main__":
    main()
