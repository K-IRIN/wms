"""M6.3 异常四工况验收：故障 / 低电 / 通道堵塞 / 取货失败。

每个工况：重置 → 建 1 条 priority=2 任务 → 等它被派车 → 注入异常 → 断言
  ① 回收原因写回任务 errorMsg（故障/低电/取货失败）
  ② 优先级保持 2，不被降级
  ③ 设备侧状态正确（故障=3 且可修复回 0；低电电量为 8 且不再运行；取货失败回空闲）
  ④ 故障车不可能再接单 → 必由其他车接手并完成；低电/取货失败只要求最终完成
     （回收冷却 20s 后同车可再接单，这是设计行为，不用“必须换车”当断言）
  ⑤ 堵塞：封锁车辆当前格后，任务仍能绕行/等待并完成
证据：docs/evidence/M6.3-异常四工况.md
"""
import io
import random
import sys
import time
import traceback

import bench

EVID = "docs/evidence/M6.3-异常四工况.md"
FLEET = 8


def tasks(token):
    return bench.task_rows(token)


def find_task(token, task_no):
    for r in tasks(token):
        if r.get("taskNo") == task_no:
            return r
    return None


def create(token, route, priority=2):
    body = {
        "count": 1,
        "fromLocationId": route[0],
        "toLocationId": route[1],
        "priority": priority,
        "taskType": "M6.3异常验收",
    }
    data = bench.call("POST", "/agv/task/batch", body, token).get("data")
    if isinstance(data, list):
        return data[0] if data else None
    if isinstance(data, dict):
        nos = data.get("taskNos") or data.get("list") or []
        return nos[0] if nos else None
    return data


def wait_task(token, task_no, pred, timeout=150):
    end = time.time() + timeout
    last = None
    while time.time() < end:
        last = find_task(token, task_no)
        if last and pred(last):
            return last
        time.sleep(1)
    return last


def dev(token, agv_id):
    for d in bench.call("GET", "/agv/device/list", token=token).get("data") or []:
        if d.get("id") == agv_id:
            return d
    return None


def prepare(token):
    bench.call("POST", "/agv/task/reset", {"agvCount": FLEET, "strategy": "nearest"}, token)
    docks, shelves = bench.resolve_scene(token)
    routes = bench.build_routes(docks, shelves, 1, random.Random(20261201))
    return routes[0]


def run_case(token, name, inject, expect_msg, device_check, must_switch_agv):
    route = prepare(token)
    no = create(token, route, priority=2)
    if not no:
        return name, False, "建单失败"
    t = wait_task(token, no, lambda x: x.get("status") in (1, 2) and x.get("agvId"), 90)
    if not t or not t.get("agvId"):
        return name, False, f"任务未被派车：{t and t.get('status')}"
    old = t["agvId"]
    inject(old, dev(token, old))

    rec = wait_task(token, no, lambda x: expect_msg in (x.get("errorMsg") or ""), 30)
    if not rec or expect_msg not in (rec.get("errorMsg") or ""):
        return name, False, f"errorMsg 未记录回收原因：{rec and rec.get('errorMsg')}"
    if int(rec.get("priority") or 0) != 2:
        return name, False, f"优先级被改：{rec.get('priority')}"

    ok, detail = device_check(old, dev(token, old))
    if not ok:
        return name, False, f"设备状态不符：{detail}"

    finished = wait_task(token, no, lambda x: x.get("status") == 6, 420)
    if not finished or finished.get("status") != 6:
        return name, False, f"最终未完成：status={finished and finished.get('status')}"
    new_agv = finished.get("agvId")
    if must_switch_agv and new_agv == old:
        return name, False, "故障车仍接下该任务"
    return name, True, f"回收({expect_msg})→AGV-{old}→完成车 AGV-{new_agv}"


def main():
    token = bench.login()
    rows = []

    name, ok, detail = run_case(
        token, "故障停机",
        lambda i, d: bench.call("PUT", f"/agv/fault/inject/{i}/fault", token=token),
        "故障",
        lambda i, d: (d is not None and d.get("status") == 3, f"status={d and d.get('status')}"),
        True)
    rows.append((name, ok, detail))
    if ok:
        m = [s for s in detail.replace("AGV-", " ").split() if s.isdigit()]
        if m:
            bench.call("PUT", f"/agv/fault/repair/{m[0]}", token=token)

    rows.append(run_case(
        token, "电量不足",
        lambda i, d: bench.call("PUT", f"/agv/fault/inject/{i}/lowBattery", token=token),
        "电量不足",
        lambda i, d: (d is not None and int(d.get("battery") or 0) == 8 and d.get("status") != 1,
                      f"battery={d and d.get('battery')} status={d and d.get('status')}"),
        False))

    rows.append(run_case(
        token, "取货失败",
        lambda i, d: bench.call("PUT", f"/agv/fault/inject/{i}/pickFail", token=token),
        "取货失败",
        lambda i, d: (d is not None and d.get("status") == 0, f"status={d and d.get('status')}"),
        False))

    # 堵塞：封锁车辆当前格，任务仍应完成
    route = prepare(token)
    no = create(token, route, priority=2)
    t = wait_task(token, no, lambda x: x.get("status") in (1, 2) and x.get("agvId"), 90)
    if t and t.get("agvId"):
        d = dev(token, t["agvId"])
        bench.call("PUT", f"/agv/fault/inject/{t['agvId']}/block?x={d['posX']}&y={d['posY']}", token=token)
        fin = wait_task(token, no, lambda x: x.get("status") == 6, 300)
        rows.append(("通道堵塞", bool(fin and fin.get("status") == 6),
                     f"封锁 ({d['posX']},{d['posY']}) 后 status={fin and fin.get('status')}"))
    else:
        rows.append(("通道堵塞", False, "任务未被派车"))

    ok = all(r[1] for r in rows)
    lines = ["# M6.3 异常四工况验收", "",
             f"- 时间：{time.strftime('%Y-%m-%d %H:%M:%S')}",
             f"- 车队：{FLEET} 台；每工况 1 条 priority=2 任务", "",
             "| 工况 | 结果 | 证据 |", "|---|---|---|"]
    for n, passed, detail in rows:
        lines.append(f"| {n} | {'PASS' if passed else 'FAIL'} | {detail} |")
    lines += ["", f"## 结论：{'PASS' if ok else 'FAIL'}", "",
              "口径：errorMsg 记录回收原因、priority 不变、设备状态符合语义、任务最终 status=6；",
              "故障车不可能再接单所以断言“换车”，低电/取货失败按设计可在 20s 冷却后由同车再接。", ""]
    text = "\n".join(lines)
    print(text)
    open(EVID, "w", encoding="utf-8", newline="\n").write(text)
    return 0 if ok else 1


if __name__ == "__main__":
    try:
        sys.exit(main())
    except Exception:
        traceback.print_exc()
        sys.exit(1)
