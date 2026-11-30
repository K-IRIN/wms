#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""M2 布局生成器：18x13 拓扑（单向外环 + 巷道 + 8 月台 + 停车带 + 充电位）。

设计约束见 docs/多AGV调度-最优方案-v3.md §2：
  y=0   北环（单向 ->）
  y=1..9 月台西 x4 / 货架 4 块 x 6 / 月台东 x4
  y=10  南环（单向 <-）
  y=11  停车带 24 位；y=12 第二排 6 位 + 4 充电位

用法：
  python tools/gen_layout.py --check          # 只跑断言，打印统计
  python tools/gen_layout.py --emit           # 生成 json + sql
  python tools/gen_layout.py --check --emit
"""
import argparse
import json
import os
import sys
from collections import deque

W, H = 18, 13
RING_DIR = {"E": (1, 0), "S": (0, 1), "W": (-1, 0), "N": (0, -1)}


def build():
    cells = {}  # (x,y) -> kind

    # 1) 外环（顺时针）：y=0 东行、x=17 南行、y=10 西行、x=0 北行
    for x in range(W):
        cells[(x, 0)] = "ring"
    for y in range(1, 11):
        cells[(17, y)] = "ring"
    for x in range(W - 1, -1, -1):
        cells[(x, 10)] = "ring"
    for y in range(10, 0, -1):
        cells[(0, y)] = "ring"

    # 2) 纵向巷道（单宽、独占）
    aisles = []
    for x in (2, 5, 8, 11, 14):
        for y in range(1, 10):
            cells[(x, y)] = "aisle"
            aisles.append((x, y))

    # 3) 货架 4 块 x 6 位（2 列 x 3 行）
    racks = []
    for bx in (3, 6, 9, 12):
        for x in (bx, bx + 1):
            for y in (2, 3, 4):
                cells[(x, y)] = "rack"
                racks.append((x, y))

    # 4) 月台：西 4 收、东 4 发，各带 1 个非环等待位
    docks = []
    for i, y in enumerate((1, 3, 5, 7)):
        docks.append({"side": "in", "x": 1, "y": y, "wait": [2, y], "idx": i})
        cells[(1, y)] = "dock"
        cells[(2, y)] = "dock_wait"
    for i, y in enumerate((1, 3, 5, 7)):
        docks.append({"side": "out", "x": 16, "y": y, "wait": [15, y], "idx": i})
        cells[(16, y)] = "dock"
        cells[(15, y)] = "dock_wait"

    # 5) 停车带：y=11 共 18 位，y=12 前 6 位
    parking = []
    for x in range(W):
        cells[(x, 11)] = "parking"
        parking.append((x, 11))
    for x in range(6):
        cells[(x, 12)] = "parking"
        parking.append((x, 12))

    # 6) 充电位：y=12 x=12..15
    chargers = []
    for x in range(12, 16):
        cells[(x, 12)] = "charger"
        chargers.append((x, 12))

    # 7) 其余格为通行地面（保持 234 格完整拓扑，便于密度核算）
    for x in range(W):
        for y in range(H):
            cells.setdefault((x, y), "road")

    return cells, aisles, racks, docks, parking, chargers


def kind_of(cells, xy):
    return cells.get(xy)


def ring_forward(cells, xy):
    """外环顺时针前进目标。"""
    x, y = xy
    if y == 0:
        return (x + 1, 0) if x < W - 1 else (17, 1)
    if x == 17:
        return (17, y + 1) if y < 10 else (16, 10)
    if y == 10:
        return (x - 1, 10) if x > 0 else (0, 9)
    if x == 0:
        return (0, y - 1)
    return None


def build_edges(cells):
    """有向边集合：环单向（仅固定出入口与非环相连），其余双向 4 邻接。"""
    edges = set()

    def add(a, b):
        if a in cells and b in cells:
            edges.add((a, b))

    gates = set()
    for x in (2, 5, 8, 11, 14):
        gates.add((x, 1))   # 北侧出入口
        gates.add((x, 9))   # 南侧出入口
    for x in (2, 8, 14):
        gates.add((x, 11))  # 停车带入口（3 个）
    gates.add((15, 1))      # 东侧月台缓冲列北口
    gates.add((15, 9))      # 东侧月台缓冲列南口

    for xy, kind in cells.items():
        x, y = xy
        nbrs = [(x + 1, y), (x - 1, y), (x, y + 1), (x, y - 1)]
        if kind == "ring":
            fwd = ring_forward(cells, xy)
            if fwd:
                add(xy, fwd)  # 环上只允许顺时针
            for n in nbrs:
                if n in cells and cells[n] != "ring" and n in gates:
                    add(xy, n)
                    add(n, xy)
        elif kind == "dock":
            for n in nbrs:
                if n in cells and cells[n] in ("dock_wait", "ring"):
                    add(xy, n)
                    add(n, xy)
        else:
            for n in nbrs:
                if n in cells and cells[n] != "dock":
                    add(xy, n)
                    add(n, xy)
    return edges


def reachable(start, edges):
    seen = {start}
    q = deque([start])
    while q:
        cur = q.popleft()
        for a, b in edges:
            if a == cur and b not in seen:
                seen.add(b)
                q.append(b)
    return seen


def out_degree(xy, edges):
    return sum(1 for a, _ in edges if a == xy)


def undirected_degree(xy, edges):
    return sum(1 for a, b in edges if a == xy or b == xy)


def validate(cells, aisles, racks, docks, parking, chargers):
    edges = build_edges(cells)
    problems = []

    # A1 强连通：从 (0,0) 出发可达全部；全部也能回到 (0,0)
    ref = (0, 0)
    fwd = reachable(ref, edges)
    missing = [c for c in cells if c not in fwd]
    if missing:
        problems.append("A1 正向不可达 %d 格：%s" % (len(missing), sorted(missing)[:10]))

    rev_edges = {(b, a) for a, b in edges}
    back = reachable(ref, rev_edges)
    missing2 = [c for c in cells if c not in back]
    if missing2:
        problems.append("A1 反向不可达 %d 格：%s" % (len(missing2), sorted(missing2)[:10]))

    # A2 非停车/充电格度 >= 2
    for xy, kind in cells.items():
        if kind in ("parking", "charger"):
            continue
        if undirected_degree(xy, edges) < 2:
            problems.append("A2 度不足 %s(%s)=%d" % (xy, kind, undirected_degree(xy, edges)))

    # A3 每个巷道口（x,1）是非环格且有环邻居 (x,0)
    for xy in aisles:
        if xy[1] == 1:
            if cells.get(xy) == "ring":
                problems.append("A3 巷道口在环上 %s" % (xy,))
            if (xy[0], 0) not in cells:
                problems.append("A3 巷道口无环邻居 %s" % (xy,))

    # A4 每月台有相邻等待位
    for d in docks:
        wy = tuple(d["wait"])
        if cells.get(wy) != "dock_wait":
            problems.append("A4 月台无等待位 %s" % (d,))

    # A5 环单向自洽：环格前进目标必须是环格，且不能有环->环的逆向边
    for xy, kind in cells.items():
        if kind != "ring":
            continue
        fwd = ring_forward(cells, xy)
        if fwd not in cells or cells[fwd] != "ring":
            problems.append("A5 环前进目标异常 %s -> %s" % (xy, fwd))
        for a, b in edges:
            if a == xy and b in cells and cells[b] == "ring" and b != fwd:
                problems.append("A5 环出现额外环内边 %s -> %s" % (xy, b))

    # A6 密度
    total = len(cells)
    fixed = len(racks) + len(docks) + len(parking) + len(chargers) + len(aisles)
    drivable = total - len(racks) - len(docks) - len(parking) - len(chargers)
    density = 24.0 / drivable if drivable else 1
    ring_cells = [c for c, k in cells.items() if k == "ring"]
    ring_conc = 24.0 / len(ring_cells) if ring_cells else 1
    if density > 0.30:
        problems.append("A6 车密度 %.1f%% 超 30%%" % (density * 100))
    if ring_conc > 0.60:
        problems.append("A6 环并发 %.1f%% 超 60%%" % (ring_conc * 100))

    stats = {
        "cells": total,
        "ring": len(ring_cells),
        "aisle": sum(1 for k in cells.values() if k == "aisle"),
        "rack": len(racks),
        "dock": len(docks),
        "dock_wait": sum(1 for k in cells.values() if k == "dock_wait"),
        "parking": len(parking),
        "charger": len(chargers),
        "fixed": fixed,
        "drivable": drivable,
        "density": round(density * 100, 1),
        "ring_concurrency": round(ring_conc * 100, 1),
        "edges": len(edges),
    }
    return problems, stats, edges


def dump_json(cells, docks, parking, chargers, stats, path):
    cells_out = []
    for (x, y), kind in sorted(cells.items(), key=lambda kv: (kv[0][1], kv[0][0])):
        item = {"x": x, "y": y, "kind": kind}
        if kind == "ring":
            item["dir"] = "EWSN"[0]  # 由 ring_forward 推导
            fx, fy = ring_forward(cells, (x, y))
            if fx == x + 1:
                item["dir"] = "E"
            elif fx == x - 1:
                item["dir"] = "W"
            elif fy == y + 1:
                item["dir"] = "S"
            else:
                item["dir"] = "N"
        cells_out.append(item)
    dock_out = []
    for d in docks:
        dock_out.append({
            "side": d["side"],
            "x": d["x"],
            "y": d["y"],
            "waitX": d["wait"][0],
            "waitY": d["wait"][1],
        })
    data = {
        "version": "v2",
        "width": W,
        "height": H,
        "stats": stats,
        "cells": cells_out,
        "docks": dock_out,
        "parking": [list(p) for p in parking],
        "chargers": [list(c) for c in chargers],
    }
    os.makedirs(os.path.dirname(path), exist_ok=True)
    with open(path, "w", encoding="utf-8") as f:
        json.dump(data, f, ensure_ascii=False, indent=2)
    return path


def dump_sql(cells, racks, docks, path):
    """只更新坐标/插入月台行，不动表结构。货位编码保持不变。"""
    rack_codes = [
        "A02-02-01", "A02-02-02", "A02-02-03", "A02-02-04", "A02-02-05", "A02-02-06",
        "A02-04-01", "A02-04-02", "A02-04-03", "A02-04-04", "A02-04-05", "A02-04-06",
        "A02-05-01", "A02-05-02", "A02-05-03", "A02-05-04", "A02-05-05", "A02-05-06",
        "A02-07-01", "A02-07-02", "A02-07-03", "A02-07-04", "A02-07-05", "A02-07-06",
    ]
    lines = [
        "-- 由 tools/gen_layout.py 生成：布局 v2（18x13）。只改坐标，不改表结构。",
        "-- 执行前请确认 wms_location 已有下列 A02-* 货位行。",
        "SET NAMES utf8mb4;",
        "START TRANSACTION;",
    ]
    # 24 货位按 (y,x) 排序映射到 4 块 x 6 位
    ordered = sorted(racks, key=lambda p: (p[1], p[0]))
    for code, (x, y) in zip(rack_codes, ordered):
        lines.append(
            "UPDATE wms_location SET pos_x=%d, pos_y=%d WHERE location_code='%s';" % (x, y, code)
        )
    # 4 个既有月台改到新坐标
    fixed = {
        "A01-DOCK": (1, 1),
        "A01-DOCK-N": (1, 3),
        "A01-DOCK-OUT": (16, 1),
        "A01-DOCK-NOUT": (16, 3),
    }
    for code, (x, y) in fixed.items():
        lines.append(
            "UPDATE wms_location SET pos_x=%d, pos_y=%d WHERE location_code='%s';" % (x, y, code)
        )
    # 新增 4 个月台（西 2、东 2），沿用既有月台的 area_id
    extra = {
        "A01-DOCK-W3": (1, 5),
        "A01-DOCK-W4": (1, 7),
        "A01-DOCK-E3": (16, 5),
        "A01-DOCK-E4": (16, 7),
    }
    for code, (x, y) in extra.items():
        lines.append(
            "INSERT INTO wms_location (area_id, location_code, capacity, goods_type, status, remark, pos_x, pos_y)\n"
            "SELECT area_id, '%s', 1, 'AGV虚拟月台', 0, '布局v2月台', %d, %d FROM wms_location\n"
            " WHERE location_code='A01-DOCK' AND NOT EXISTS (SELECT 1 FROM wms_location x WHERE x.location_code='%s')\n"
            " LIMIT 1;" % (code, x, y, code)
        )
    lines.append("COMMIT;")
    os.makedirs(os.path.dirname(path), exist_ok=True)
    with open(path, "w", encoding="utf-8", newline="\n") as f:
        f.write("\n".join(lines) + "\n")
    return path


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--check", action="store_true")
    ap.add_argument("--emit", action="store_true")
    args = ap.parse_args()
    if not args.check and not args.emit:
        args.check = True

    cells, aisles, racks, docks, parking, chargers = build()
    problems, stats, _ = validate(cells, aisles, racks, docks, parking, chargers)

    if args.check:
        print("layout v2: %d cells, ring=%d, aisle=%d, rack=%d, dock=%d, parking=%d, charger=%d"
              % (stats["cells"], stats["ring"], stats["aisle"], stats["rack"], stats["dock"],
                 stats["parking"], stats["charger"]))
        print("drivable=%d, density=%.1f%%, ring_concurrency=%.1f%%, edges=%d"
              % (stats["drivable"], stats["density"], stats["ring_concurrency"], stats["edges"]))
        if problems:
            print("FAIL:")
            for p in problems[:20]:
                print("  -", p)
        else:
            print("A1-A6: PASS")

    if args.emit and not problems:
        root = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
        j = dump_json(cells, docks, parking, chargers, stats,
                      os.path.join(root, "src", "main", "resources", "agv", "layout-v2.json"))
        s = dump_sql(cells, racks, docks, os.path.join(root, "sql", "layout_v2.sql"))
        print("written:", j)
        print("written:", s)

    if problems:
        sys.exit(1)


if __name__ == "__main__":
    main()
