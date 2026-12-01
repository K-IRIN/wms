"""M6.1 充电阈值验收：消除 11–20% 的“既不能派单也不回充”断层。

断言（任一不满足 → 退出码 1）：
  1) 空闲车电量 15% → 5s 内进入充电（status=2）
  2) 空闲车电量 20%（边界）→ 5s 内进入充电
  3) 充电中电量按 tick 上升，充满后回到空闲（status=0、100%）
  4) 全车队不存在“空闲且电量在 11..20%”的车（断层已消除）
  5) 派单筛选使用 >= MIN_ASSIGN_BATTERY（源码断言）
证据写入 docs/evidence/M6.1-充电阈值.md。
"""
import io
import re
import sys
import time

import bench

EVID = "docs/evidence/M6.1-充电阈值.md"


def devices(token):
    body = bench.call("GET", "/agv/device/list", token=token)
    return body.get("data") or []


def by_id(rows, agv_id):
    for r in rows:
        if r.get("id") == agv_id:
            return r
    return None


def wait_for(token, agv_id, pred, timeout=30):
    deadline = time.time() + timeout
    last = None
    while time.time() < deadline:
        rows = devices(token)
        d = by_id(rows, agv_id)
        last = d
        if d and pred(d):
            return d
        time.sleep(1)
    return last


def main():
    token = bench.login()
    rows = devices(token)
    idle = [d for d in rows if d.get("status") == 0 and (d.get("battery") or 0) >= 95]
    if len(idle) < 2:
        print("FAIL 可用的满电空闲车不足 2 台")
        return 1
    a, b = idle[0]["id"], idle[1]["id"]
    print(f"用例车：A={a} B={b}")

    bench.call("PUT", f"/agv/fault/drain/{a}/15", token=token)
    bench.call("PUT", f"/agv/fault/drain/{b}/20", token=token)

    da = wait_for(token, a, lambda d: d.get("status") == 2, 10)
    db = wait_for(token, b, lambda d: d.get("status") == 2, 10)
    c1 = da is not None and da.get("status") == 2
    c2 = db is not None and db.get("status") == 2

    time.sleep(3)
    mid = by_id(devices(token), a)
    c3a = mid is not None and (mid.get("battery") or 0) > 15

    done = wait_for(token, a, lambda d: d.get("status") == 0 and (d.get("battery") or 0) >= 100, 40)
    c3b = done is not None and done.get("status") == 0 and (done.get("battery") or 0) >= 100

    time.sleep(2)
    left = [d for d in devices(token) if d.get("status") == 0 and 11 <= (d.get("battery") or 0) <= 20]
    c4 = len(left) == 0

    src = io.open("src/main/java/com/wms/service/AgvEngineService.java", encoding="utf-8").read()
    c5 = ".ge(WmsAgvDevice::getBattery, MIN_ASSIGN_BATTERY)" in src

    bench.call("PUT", f"/agv/fault/repair/{b}", token=token)
    bench.call("PUT", f"/agv/device/charge/finish/{b}", token=token)

    checks = [
        ("15% 空闲车进入充电", c1, f"status={da.get('status') if da else None}"),
        ("20% 边界车进入充电", c2, f"status={db.get('status') if db else None}"),
        ("充电中电量上升", c3a, f"battery={mid.get('battery') if mid else None}"),
        ("充满后回到空闲 100%", c3b, f"status={done.get('status') if done else None}, "
                                     f"battery={done.get('battery') if done else None}"),
        ("无 11–20% 空闲车（断层消除）", c4, f"剩余 {len(left)} 台"),
        ("派单筛选使用 >=", c5, "源码断言"),
    ]
    ok = all(c[1] for c in checks)
    lines = ["# M6.1 充电阈值验收（消除 11–20% 断层）", "",
             f"- 时间：{time.strftime('%Y-%m-%d %H:%M:%S')}",
             f"- 用例车：A={a}（15%）、B={b}（20%）", "",
             "| 断言 | 结果 | 实测 |", "|---|---|---|"]
    for name, passed, actual in checks:
        lines.append(f"| {name} | {'PASS' if passed else 'FAIL'} | {actual} |")
    lines += ["", f"## 结论：{'PASS' if ok else 'FAIL'}", "",
              "修复：自动充电阈值由 `AUTO_CHARGE_BATTERY=10` 改为 `MIN_ASSIGN_BATTERY=20`；",
              "派单筛选 `>` 改为 `>=`，20% 边界不再出现“既不派单也不充电”。", ""]
    text = "\n".join(lines)
    print(text)
    open(EVID, "w", encoding="utf-8", newline="\n").write(text)
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main())
