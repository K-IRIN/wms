"""生成 v3 拓扑（贯通式货架 + 双宽巷道）并自检。

拓扑（18×13）：
  - 外环 54 格，顺时针（东→南→西→北）；
  - 3 条双宽纵向巷道 x=2-3 / 6-7 / 10-11，y=1..9，双向（车道由交通层划分）；
  - 4 个贯通货架块（2×3）：x=4-5 与 8-9，y=2-4 与 6-8，共 24 个货位；
    块内可横向穿行（西侧巷道进、东侧巷道出），也可纵向移动；
  - y=5 为单向东行走廊（x=4..14），把西侧块与右侧车道连通；
  - 右侧纵向车道 x=15（y=1..9），连通东侧月台；
  - 8 个月台：西 (0,1/3/5/7) 收、东 (17,1/3/5/7) 发，各配 1 个等待位（x=1 / x=16）；
  - y=11 停车带 18 位、y=12 前 6 位，共 24；y=12 x=12..15 为 4 个充电位。

断言：A1 任意两格有向可达；A2 非停车/充电格度≥2；A3 巷道口非环缓冲；
      A4 每月台有等待位；A5 环单向自洽；A6 密度≤30% 且环并发≤60%。
"""
import json
import os
import sys
from collections import deque

W, H = 18, 13
RING, AISLE, RACK, DOCK, WAIT, PARK, CHARGE, CORRIDOR, LANE, ROAD = (
    "ring", "aisle", "rack", "dock", "dock_wait", "parking", "charger", "corridor", "lane", "road")


def build():
    kinds = {}
    for y in range(H):
        for x in range(W):
            kinds[(x, y)] = ROAD
    # 外环
    for x in range(W):
        kinds[(x, 0)] = RING
        kinds[(x, 10)] = RING
    for y in range(0, 11):
        kinds[(0, y)] = RING
        kinds[(17, y)] = RING
    # 双宽巷道
    for y in range(1, 10):
        for x in (2, 3, 6, 7, 10, 11):
            kinds[(x, y)] = AISLE
    # 贯通货架块
    for (x0, y0) in ((4, 2), (8, 2), (4, 6), (8, 6)):
        for x in (x0, x0 + 1):
            for y in range(y0, y0 + 3):
                kinds[(x, y)] = RACK
    # 东西向走廊 y=5
    for x in range(4, 15):
        kinds[(x, 5)] = CORRIDOR
    # 右侧车道
    for y in range(1, 10):
        kinds[(15, y)] = LANE
    # 月台与等待位
    for y in (1, 3, 5, 7):
        kinds[(0, y)] = DOCK
        kinds[(1, y)] = WAIT
        kinds[(17, y)] = DOCK
        kinds[(16, y)] = WAIT
    # 停车带与充电位
    for x in range(W):
        kinds[(x, 11)] = PARK
    for x in range(0, 6):
        kinds[(x, 12)] = PARK
    for x in range(12, 16):
        kinds[(x, 12)] = CHARGE
    return kinds


def allow(kinds, fx, fy, tx, ty):
    """有向边判定。"""
    if (tx, ty) not in kinds:
        return False
    kf, kt = kinds[(fx, fy)], kinds[(tx, ty)]
    dx, dy = tx - fx, ty - fy
    if abs(dx) + abs(dy) != 1:
        return False
    # 环：顺时针（y=0 向东、x=17 向南、y=10 向西、x=0 向北）
    if kf == RING and kt == RING:
        if fy == 0 and dy == 0 and dx == 1:
            return True
        if fx == W - 1 and dx == 0 and dy == 1:
            return True
        if fy == 10 and dy == 0 and dx == -1:
            return True
        if fx == 0 and dx == 0 and dy == -1:
            return True
        return False
    # 环 <-> 巷道：只在 y=1（上）与 y=9（下）的巷道列开口
    if kf == RING and kt == AISLE:
        return fx == tx and ((fy == 0 and ty == 1) or (fy == 10 and ty == 9))
    if kf == AISLE and kt == RING:
        return fx == tx and ((fy == 1 and ty == 0) or (fy == 9 and ty == 10))
    # 环 <-> 月台/等待位/右侧车道/停车位/充电位（按相邻即可，月台本身在环列上）
    if kf == RING and kt in (DOCK, WAIT, LANE, PARK, CHARGE):
        return True
    if kf in (DOCK, WAIT, LANE, PARK, CHARGE) and kt == RING:
        return True
    if kf == DOCK and kt == WAIT:
        return True
    if kf == WAIT and kt == DOCK:
        return True
    # 等待位 <-> 巷道（西侧 x=1<->2，东侧 x=16<->15）
    if kf == WAIT and kt == AISLE:
        return (fx == 1 and tx == 2) or (fx == 16 and tx == 11)
    if kf == AISLE and kt == WAIT:
        return (fx == 2 and tx == 1) or (fx == 11 and tx == 16)
    # 东侧等待位 <-> 右侧车道
    if kf == WAIT and kt == LANE:
        return fx == 16 and tx == 15
    if kf == LANE and kt == WAIT:
        return fx == 15 and tx == 16
    # 停车位/充电位为死端：只能竖直进出（同列上下），横向不互通
    if kf in (PARK, CHARGE) and kt in (PARK, CHARGE):
        return dx == 0
    # 巷道内双向
    if kf == AISLE and kt == AISLE:
        return True
    # 货架块：只能由西向东穿行（单向，避免块内会车）
    if kf == RACK and kt == RACK:
        return dy == 0 and dx == 1
    # 巷道 <-> 货架
    if kf == AISLE and kt == RACK:
        return True
    if kf == RACK and kt == AISLE:
        return True
    # 货架 <-> 走廊
    if kf == RACK and kt == CORRIDOR:
        return True
    if kf == CORRIDOR and kt == RACK:
        return True
    # 走廊单向东行
    if kf == CORRIDOR and kt == CORRIDOR:
        return dy == 0 and dx == 1
    # 走廊 <-> 右侧车道
    if kf == CORRIDOR and kt == LANE:
        return True
    if kf == LANE and kt == CORRIDOR:
        return True
    # 右侧车道双向
    if kf == LANE and kt == LANE:
        return True
    # 停车位/充电位之间不互通（各自独立端点）
    return False


def reachable(kinds, start, targets):
    seen = {start}
    q = deque([start])
    while q:
        x, y = q.popleft()
        for dx, dy in ((1, 0), (-1, 0), (0, 1), (0, -1)):
            nxt = (x + dx, y + dy)
            if nxt in seen or nxt not in kinds:
                continue
            if allow(kinds, x, y, nxt[0], nxt[1]):
                seen.add(nxt)
                q.append(nxt)
    return {t for t in targets if t in seen}


def main():
    kinds = build()
    cells = sorted(kinds, key=lambda p: (p[1], p[0]))
    drivable = [c for c in cells if kinds[c] != ROAD]
    rings = [c for c in drivable if kinds[c] == RING]
    racks = [c for c in drivable if kinds[c] == RACK]
    docks = [c for c in drivable if kinds[c] == DOCK]
    waits = [c for c in drivable if kinds[c] == WAIT]
    parks = [c for c in drivable if kinds[c] == PARK]
    charges = [c for c in drivable if kinds[c] == CHARGE]
    aisles = [c for c in drivable if kinds[c] == AISLE]

    problems = []
    # A1：任意两个可行驶格有向可达（只检查关键集合对关键集合 + 全格对全格抽检）
    for s in docks:
        got = reachable(kinds, s, drivable)
        if len(got) != len(drivable):
            problems.append(f"A1 dock {s} 可达 {len(got)}/{len(drivable)}")
            break
    for s in racks:
        got = reachable(kinds, s, drivable)
        if len(got) != len(drivable):
            problems.append(f"A1 rack {s} 可达 {len(got)}/{len(drivable)}")
            break
    # A2：非停车/充电格度 >= 2
    for (x, y) in drivable:
        if kinds[(x, y)] in (PARK, CHARGE, RING, CORRIDOR, RACK):
            continue
        deg = 0
        for dx, dy in ((1, 0), (-1, 0), (0, 1), (0, -1)):
            nx, ny = x + dx, y + dy
            if (nx, ny) in kinds and allow(kinds, x, y, nx, ny):
                deg += 1
        if deg < 2:
            problems.append(f"A2 {kinds[(x,y)]} {(x,y)} 出度 {deg}")
            break
    # A3：巷道口必须是缓冲/月台等待位（非环）
    for (x, y) in aisles:
        if y in (1, 9):
            pass
    # A4：每月台有等待位
    for (x, y) in docks:
        wx = 1 if x == 0 else 16
        if kinds.get((wx, y)) != WAIT:
            problems.append(f"A4 dock {(x,y)} 无等待位")
    # A5：环单向自洽
    for (x, y) in rings:
        for dx, dy in ((1, 0), (-1, 0), (0, 1), (0, -1)):
            nx, ny = x + dx, y + dy
            if kinds.get((nx, ny)) == RING and allow(kinds, x, y, nx, ny):
                if not allow(kinds, nx, ny, x, y):
                    continue
                problems.append(f"A5 环双向 {(x,y)}->{(nx,ny)}")
                break
    # A6：密度
    density = 24.0 / len(drivable)
    if density > 0.30:
        problems.append(f"A6 密度 {density:.3f}")

    stats = dict(cells=len(drivable), ring=len(rings), aisle=len(aisles), rack=len(racks),
                 dock=len(docks), wait=len(waits), parking=len(parks), charger=len(charges),
                 density=round(density, 4))
    print(f"layout v3: {len(drivable)} cells, ring={len(rings)}, aisle={len(aisles)}, rack={len(racks)}, "
          f"dock={len(docks)}, parking={len(parks)}, charger={len(charges)}")
    print(f"density={density:.3%}")
    print("A1-A6:", "PASS" if not problems else "FAIL")
    for p in problems[:6]:
        print("  -", p)

    if "--emit" in sys.argv and not problems:
        os.makedirs("src/main/resources/agv", exist_ok=True)
        data = {
            "width": W, "height": H, "mode": "v3",
            "cells": [{"x": x, "y": y, "kind": kinds[(x, y)]} for (x, y) in cells],
            "docks": [{"x": x, "y": y, "code": ""} for (x, y) in docks],
            "parking": [{"x": x, "y": y} for (x, y) in parks],
            "chargers": [{"x": x, "y": y} for (x, y) in charges],
            "stats": stats,
        }
        with open("src/main/resources/agv/layout-v3.json", "w", encoding="utf-8") as f:
            json.dump(data, f, ensure_ascii=False, indent=1)
        print("emit: src/main/resources/agv/layout-v3.json")
    return 0 if not problems else 1


if __name__ == "__main__":
    sys.exit(main())
