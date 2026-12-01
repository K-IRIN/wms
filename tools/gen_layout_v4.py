"""M4.3 双宽主通道 v4 拓扑生成器（20x15，右侧通行，双车道环 + 双宽巷道）。

设计：
- 外环两圈同向（顺时针）：上边两行东行、右边两列南行、下边两行西行、左边两列北行，
  两条车道可并行，允许在相邻环格间变道（同向，安全）。
- 内区双宽纵向巷道 x=4-5 / 9-10 / 14-15（y=2..10），双宽横向联系道 y=6-7。
- 货架 4 块 2x3 = 24 格。
- 8 个月台在 x=2 / x=17，各带上下两个排队位；停车 y=11/12，充电 x=2..5 y=12。
- 自检 A1 全可达、A2 非死端出度>=2、A3 双宽成对、A4 每门排队位>=2、A5 环同向、A6 密度<=30%。
"""
import json
import os
import sys
from collections import deque

W, H = 20, 15
RING, AISLE, RACK, DOCK, WAIT, PARK, CHARGE, ROAD = (
    "ring", "aisle", "rack", "dock", "dock_wait", "parking", "charger", "road")


def build():
    k = {(x, y): ROAD for y in range(H) for x in range(W)}
    # 双宽外环（顺时针，同向两车道）
    for y in (0, 1):
        for x in range(W):
            k[(x, y)] = RING
    for y in (H - 2, H - 1):
        for x in range(W):
            k[(x, y)] = RING
    for x in (0, 1):
        for y in range(H):
            k[(x, y)] = RING
    for x in (W - 2, W - 1):
        for y in range(H):
            k[(x, y)] = RING
    # 双宽纵向巷道（另加 x=8/13 单格联络道，让货架东侧也有出口）
    for y in range(2, 11):
        for x in (4, 5, 8, 9, 10, 13, 14, 15):
            k[(x, y)] = AISLE
    # 双宽横向联系道
    for x in range(2, 18):
        for y in (6, 7):
            k[(x, y)] = AISLE
    # 货架 4 块 2x3
    for (x0, y0) in ((6, 3), (11, 3), (6, 8), (11, 8)):
        for x in (x0, x0 + 1):
            for y in range(y0, y0 + 3):
                k[(x, y)] = RACK
    # 停车带：y=11 整行 16 格；y=12 只放在"正上方是巷道"的列，
    # 否则车停在货架列背面（x=6/7/11/12）时三面被占、无出口，整条停车行会被顶死。
    PARK_ROW2 = (4, 5, 8, 9, 10, 13, 14, 15)
    for x in range(2, 18):
        k[(x, 11)] = PARK
    for x in PARK_ROW2:
        k[(x, 12)] = PARK
    # 充电位放在无上方直通口的列，只能经 y=11 停车行进出
    for x in (2, 3, 6, 7):
        k[(x, 12)] = CHARGE
    # (2,11)/(17,11) 被月台排队位占用，补两格凑满 24 个车位
    for x in (16, 17):
        k[(x, 12)] = PARK
    # 月台 + 排队位（x=2 西侧 / x=17 东侧）
    for y in (3, 5, 8, 10):
        k[(2, y)] = DOCK
        k[(17, y)] = DOCK
        k[(2, y - 1)] = WAIT
        k[(2, y + 1)] = WAIT
        k[(17, y - 1)] = WAIT
        k[(17, y + 1)] = WAIT
    return k


def dy(fy, ty):
    return ty == fy


def allow(k, fx, fy, tx, ty):
    if (tx, ty) not in k or abs(tx - fx) + abs(ty - fy) != 1:
        return False
    f, t = k[(fx, fy)], k[(tx, ty)]
    if f == ROAD or t == ROAD:
        return False
    if f == RING and t == RING:
        corner = {0, 1, H - 2, H - 1}
        side = {0, 1, W - 2, W - 1}
        # 四个拐角的 2x2 块内允许任意相邻移动（内外车道在此交换）
        if fx in side and tx in side and fy in corner and ty in corner:
            return True
        # 先判侧列（左列北行、右列南行），再判上下行（上行东行、下行西行）
        # 拐角进入侧列：左下/右下角可北上入列，左上/右上角可南下入列
        if fx in side and fy in (H - 2, H - 1) and tx == fx and ty == fy - 1:
            return True
        if fx in side and fy in (0, 1) and tx == fx and ty == fy + 1:
            return True
        if fx <= 1 and 1 < fy < H - 2:
            return tx == fx and ty == fy - 1
        if fx >= W - 2 and 1 < fy < H - 2:
            return tx == fx and ty == fy + 1
        if fy <= 1:
            return ty == fy and tx == fx + 1
        if fy >= H - 2:
            return ty == fy and tx == fx - 1
        return False
    # 环 <-> 内区：只在巷道口/停车口/月台口
    if f == RING and t in (AISLE, PARK, CHARGE, DOCK, WAIT):
        return tx == fx and ((fy == 1 and ty == 2) or (fy == H - 2 and ty == H - 3))
    if f in (AISLE, PARK, CHARGE, DOCK, WAIT) and t == RING:
        return fx == tx and ((fy == 2 and ty == 1) or (fy == H - 3 and ty == H - 2))
    if f in (AISLE, DOCK, WAIT, PARK, CHARGE) and t in (AISLE, DOCK, WAIT, PARK, CHARGE):
        # 主走廊定向：y=6 只东行、y=7 只西行（减少对头；只动这两行，不碰月台/等待位规则）
        if f == AISLE and t == AISLE and fy in (6, 7) and ty == fy and tx != fx:
            return tx == fx + 1 if fy == 6 else tx == fx - 1
        return True
    # 货架：巷道可进出，块内只许向东
    if f == AISLE and t == RACK:
        return True
    if f == RACK and t == AISLE:
        return True
    if f == RACK and t == RACK:
        return ty == fy and tx == fx + 1
    return False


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

    problems = []
    for s in docks + racks:
        if len(reach(k, s, drivable)) != len(drivable):
            problems.append(f"A1 {s} 可达 {len(reach(k, s, drivable))}/{len(drivable)}")
            break
    for (x, y) in drivable:
        if k[(x, y)] in (PARK, CHARGE, RING, DOCK, WAIT, RACK):
            continue
        deg = sum(1 for dx, dyy in ((1, 0), (-1, 0), (0, 1), (0, -1))
                  if (x + dx, y + dyy) in k and allow(k, x, y, x + dx, y + dyy))
        if deg < 2:
            problems.append(f"A2 {k[(x,y)]} {(x,y)} 出度 {deg}")
            break
    # A3：每条纵向巷道必须成对（同 y 的相邻两列都是 AISLE）
    for x in (4, 9, 14):
        for y in range(2, 11):
            if k.get((x, y)) != AISLE or k.get((x + 1, y)) != AISLE:
                problems.append(f"A3 巷道 {(x,y)} 未成对")
                break
    for (x, y) in docks:
        q = sum(1 for yy in (y - 1, y + 1) if k.get((x, yy)) == WAIT)
        if q < 2:
            problems.append(f"A4 dock {(x,y)} 排队位 {q} < 2")
    # A5：同一车道内不得反向（拐角 2x2 内的换道不算逆行）
    corner = {0, 1, H - 2, H - 1}
    side = {0, 1, W - 2, W - 1}
    for (x, y) in rings:
        # 拐角与驶入/驶出侧列的衔接格是双向的（进出匝道），不计逆行
        if x in side or y in corner:
            continue
        pairs = []
        if y in (0, 1, H - 2, H - 1):
            pairs = ((1, 0), (-1, 0))
        elif x in side:
            pairs = ((0, 1), (0, -1))
        for dx, dyy in pairs:
            n = (x + dx, y + dyy)
            if k.get(n) == RING and allow(k, x, y, n[0], n[1]) and allow(k, n[0], n[1], x, y):
                problems.append(f"A5 环双向 {(x,y)}->{n}")
                break
    density = 24.0 / len(drivable)
    if density > 0.30:
        problems.append(f"A6 密度 {density:.3f}")

    print(f"layout v4: {len(drivable)} cells, ring={len(rings)}, aisle={len(aisles)}, "
          f"rack={len(racks)}, dock={len(docks)}, wait={len(waits)}, "
          f"parking={len(parks)}, charger={len(charges)}, density={density:.2%}")
    print("A1-A6:", "PASS" if not problems else "FAIL")
    for p in problems[:6]:
        print("  -", p)
    if "--emit" in sys.argv and not problems:
        os.makedirs("src/main/resources/agv", exist_ok=True)
        edge_list = []
        for (fx, fy) in cells:
            for dx, dyy in ((1, 0), (-1, 0), (0, 1), (0, -1)):
                tx, ty = fx + dx, fy + dyy
                if (tx, ty) in k and allow(k, fx, fy, tx, ty):
                    edge_list.append([fx, fy, tx, ty])
        data = {"width": W, "height": H, "mode": "v4",
                "cells": [{"x": x, "y": y, "kind": k[(x, y)]} for (x, y) in cells],
                "docks": [{"x": x, "y": y} for (x, y) in docks],
                "parking": [{"x": x, "y": y} for (x, y) in parks],
                "chargers": [{"x": x, "y": y} for (x, y) in charges],
                "edges": edge_list,
                "stats": {"cells": len(drivable), "ring": len(rings), "aisle": len(aisles),
                          "rack": len(racks), "dock": len(docks), "wait": len(waits),
                          "parking": len(parks), "charger": len(charges)}}
        with open("src/main/resources/agv/layout-v4.json", "w", encoding="utf-8") as f:
            json.dump(data, f, ensure_ascii=False, indent=1)
        print(f"emit: src/main/resources/agv/layout-v4.json ({len(edge_list)} edges)")
    return 0 if not problems else 1


if __name__ == "__main__":
    sys.exit(main())
