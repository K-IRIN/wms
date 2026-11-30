"""生成 v3 拓扑（贯通式货架 + 双宽巷道 + 月台独立匝道）并自检。

相对首版的关键改动：8 个月台从环列 x=0 / x=17 移到**独立匝道** x=1 / x=16，
环只走通过车流，离场车流与月台作业车流不再共用同一列单宽环。
"""
import json
import os
import sys
from collections import deque

W, H = 18, 13
RING, AISLE, RACK, DOCK, WAIT, PARK, CHARGE, CORRIDOR, LANE, ROAD = (
    "ring", "aisle", "rack", "dock", "dock_wait", "parking", "charger", "corridor", "lane", "road")


def build():
    kinds = {(x, y): ROAD for y in range(H) for x in range(W)}
    for x in range(W):
        kinds[(x, 0)] = RING
        kinds[(x, 10)] = RING
    for y in range(H - 2):
        kinds[(0, y)] = RING
        kinds[(W - 1, y)] = RING
    for y in range(1, 10):
        for x in (2, 3, 6, 7, 10, 11):
            kinds[(x, y)] = AISLE
        kinds[(1, y)] = LANE
        kinds[(16, y)] = LANE
    for (x0, y0) in ((4, 2), (8, 2), (4, 6), (8, 6)):
        for x in (x0, x0 + 1):
            for y in range(y0, y0 + 3):
                kinds[(x, y)] = RACK
    for x in range(4, 15):
        kinds[(x, 5)] = CORRIDOR
    for y in range(1, 10):
        kinds[(15, y)] = LANE
    # 月台移到独立匝道（x=1 / x=16），等待位放在两月台之间
    for i, y in enumerate((1, 3, 5, 7)):
        kinds[(1, y)] = DOCK
        kinds[(16, y)] = DOCK
        kinds[(1, y + 1)] = WAIT
        kinds[(16, y + 1)] = WAIT
    for x in range(W):
        kinds[(x, 11)] = PARK
    for x in range(0, 6):
        kinds[(x, 12)] = PARK
    for x in range(12, 16):
        kinds[(x, 12)] = CHARGE
    return kinds


def allow(k, fx, fy, tx, ty):
    if (tx, ty) not in k:
        return False
    if abs(tx - fx) + abs(ty - fy) != 1:
        return False
    f, t = k[(fx, fy)], k[(tx, ty)]
    if f == ROAD or t == ROAD:
        return False
    # 环：顺时针
    if f == RING and t == RING:
        if fy == 0 and fx < W - 1:
            return dy(fy, ty) and tx == fx + 1
        if fx == W - 1 and fy < 10:
            return tx == fx and ty == fy + 1
        if fy == 10 and fx > 0:
            return ty == fy and tx == fx - 1
        if fx == 0 and fy > 0:
            return tx == fx and ty == fy - 1
        return False
    # 环 <-> 匝道 / 月台 / 等待位 / 停车 / 充电：上下端开口
    if f == RING and t in (LANE, DOCK, WAIT, PARK, CHARGE):
        return tx == fx and ((fy == 0 and ty == 1) or (fy == 10 and ty == 9)
                             or (fy == 10 and ty == 11))
    if f in (LANE, DOCK, WAIT, PARK, CHARGE) and t == RING:
        return fx == tx and ((fy == 1 and ty == 0) or (fy == 9 and ty == 10)
                             or (fy == 11 and ty == 10))
    # 环 <-> 巷道：只在 y=1 / y=9
    if f == RING and t == AISLE:
        return fx == tx and ((fy == 0 and ty == 1) or (fy == 10 and ty == 9))
    if f == AISLE and t == RING:
        return fx == tx and ((fy == 1 and ty == 0) or (fy == 9 and ty == 10))
    # 匝道内竖直双向
    if f == LANE and t == LANE:
        return tx == fx
    # 匝道 <-> 月台 / 等待位
    if f == LANE and t in (DOCK, WAIT):
        return True
    if f in (DOCK, WAIT) and t == LANE:
        return True
    if f == DOCK and t == WAIT:
        return True
    if f == WAIT and t == DOCK:
        return True
    # 匝道/月台 <-> 巷道
    if f in (LANE, DOCK) and t == AISLE:
        return (fx == 1 and tx == 2) or (fx == 16 and tx == 11)
    if f == AISLE and t in (LANE, DOCK):
        return (fx == 2 and tx == 1) or (fx == 11 and tx == 16)
    # 巷道内双向
    if f == AISLE and t == AISLE:
        return True
    # 巷道 <-> 货架
    if f == AISLE and t == RACK:
        return True
    if f == RACK and t == AISLE:
        return True
    # 货架块内只能由西向东
    if f == RACK and t == RACK:
        return dy(fy, ty) and tx == fx + 1
    # 货架 <-> 走廊
    if f == RACK and t == CORRIDOR:
        return True
    if f == CORRIDOR and t == RACK:
        return True
    # 走廊单向东行
    if f == CORRIDOR and t == CORRIDOR:
        return dy(fy, ty) and tx == fx + 1
    if f == CORRIDOR and t == LANE:
        return True
    if f == LANE and t == CORRIDOR:
        return True
    # 停车/充电：同列竖直死端
    if f in (PARK, CHARGE) and t in (PARK, CHARGE):
        return tx == fx
    return False


def dy(fy, ty):
    return ty == fy


def reach(k, s, targets):
    seen = {s}
    q = deque([s])
    while q:
        x, y = q.popleft()
        for dx, dyy in ((1, 0), (-1, 0), (0, 1), (0, -1)):
            n = (x + dx, y + dyy)
            if n in seen or n not in k:
                continue
            if allow(k, x, y, n[0], n[1]):
                seen.add(n)
                q.append(n)
    return {t for t in targets if t in seen}


def main():
    k = build()
    cells = sorted(k, key=lambda p: (p[1], p[0]))
    drivable = [c for c in cells if k[c] != ROAD]
    rings = [c for c in cells if k[c] == RING]
    racks = [c for c in cells if k[c] == RACK]
    docks = [c for c in cells if k[c] == DOCK]
    waits = [c for c in cells if k[c] == WAIT]
    parks = [c for c in cells if k[c] == PARK]
    charges = [c for c in cells if k[c] == CHARGE]
    aisles = [c for c in cells if k[c] == AISLE]
    lanes = [c for c in cells if k[c] == LANE]

    problems = []
    for s in docks + racks:
        if len(reach(k, s, drivable)) != len(drivable):
            problems.append(f"A1 {s} 可达 {len(reach(k, s, drivable))}/{len(drivable)}")
            break
    for (x, y) in drivable:
        if k[(x, y)] in (PARK, CHARGE, RING, CORRIDOR, RACK):
            continue
        deg = sum(1 for dx, dyy in ((1, 0), (-1, 0), (0, 1), (0, -1))
                  if (x + dx, y + dyy) in k and allow(k, x, y, x + dx, y + dyy))
        if deg < 2:
            problems.append(f"A2 {k[(x,y)]} {(x,y)} 出度 {deg}")
            break
    for (x, y) in docks:
        if k.get((x, y + 1)) != WAIT:
            problems.append(f"A4 dock {(x,y)} 无等待位")
    for (x, y) in rings:
        for dx, dyy in ((1, 0), (-1, 0), (0, 1), (0, -1)):
            n = (x + dx, y + dyy)
            if k.get(n) == RING and allow(k, x, y, n[0], n[1]) and allow(k, n[0], n[1], x, y):
                problems.append(f"A5 环双向 {(x,y)}->{n}")
                break

    density = 24.0 / len(drivable)
    if density > 0.30:
        problems.append(f"A6 密度 {density:.3f}")
    stats = dict(cells=len(drivable), ring=len(rings), aisle=len(aisles), lane=len(lanes),
                 rack=len(racks), dock=len(docks), wait=len(waits), parking=len(parks),
                 charger=len(charges), density=round(density, 4))
    print(f"layout v3.2: {len(drivable)} cells, ring={len(rings)}, aisle={len(aisles)}, "
          f"lane={len(lanes)}, rack={len(racks)}, dock={len(docks)}, parking={len(parks)}, charger={len(charges)}")
    print(f"density={density:.3%}")
    print("A1-A6:", "PASS" if not problems else "FAIL")
    for p in problems[:6]:
        print("  -", p)
    if "--emit" in sys.argv and not problems:
        os.makedirs("src/main/resources/agv", exist_ok=True)
        data = {"width": W, "height": H, "mode": "v3",
                "cells": [{"x": x, "y": y, "kind": k[(x, y)]} for (x, y) in cells],
                "docks": [{"x": x, "y": y} for (x, y) in docks],
                "parking": [{"x": x, "y": y} for (x, y) in parks],
                "chargers": [{"x": x, "y": y} for (x, y) in charges],
                "stats": stats}
        with open("src/main/resources/agv/layout-v3.json", "w", encoding="utf-8") as f:
            json.dump(data, f, ensure_ascii=False, indent=1)
        print("emit: src/main/resources/agv/layout-v3.json")
    return 0 if not problems else 1


if __name__ == "__main__":
    sys.exit(main())
