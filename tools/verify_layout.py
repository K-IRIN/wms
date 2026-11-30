#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""M2 布局 v2 验收：生成器断言 + 运行时拓扑 + 库位坐标一致性 + 前端着色源码。

前置：
  1. 已执行 sql/layout_v2.sql（更新 24 货位坐标 + 8 月台）
  2. 后端以 -Dwms.agv.layout=v2 启动
用法：python tools/verify_layout.py
"""
import json
import os
import subprocess
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import api  # noqa: E402

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
EVID = os.path.join(ROOT, "docs", "evidence", "M2-布局.md")

lines = []
results = []


def log(msg=""):
    print(msg)
    lines.append(msg)


def check(name, ok, detail=""):
    results.append((name, ok, detail))
    log("%s %s %s" % ("PASS" if ok else "FAIL", name, detail))
    return ok


def main():
    log("# M2 布局 v2 验收")
    log("")
    log("## 1. 生成器断言（A1–A6）")
    gen = subprocess.run([sys.executable, os.path.join(ROOT, "tools", "gen_layout.py"), "--check"],
                         capture_output=True, text=True, encoding="utf-8", errors="replace")
    log("```")
    log((gen.stdout or "").strip())
    log("```")
    check("gen_layout --check 退出码 0", gen.returncode == 0, "exit=%d" % gen.returncode)
    check("A1–A6 全过", "A1-A6: PASS" in (gen.stdout or ""))

    layout_path = os.path.join(ROOT, "src", "main", "resources", "agv", "layout-v2.json")
    with open(layout_path, encoding="utf-8") as f:
        layout = json.load(f)
    stats = layout.get("stats", {})
    check("拓扑 234 格", len(layout.get("cells", [])) == 234, "cells=%d" % len(layout.get("cells", [])))
    check("外环 54 格", stats.get("ring") == 54, "ring=%s" % stats.get("ring"))
    check("24 货位", stats.get("rack") == 24, "rack=%s" % stats.get("rack"))
    check("8 月台", stats.get("dock") == 8, "dock=%s" % stats.get("dock"))
    check("24 停车位", stats.get("parking") == 24, "parking=%s" % stats.get("parking"))
    check("4 充电位", stats.get("charger") == 4, "charger=%s" % stats.get("charger"))
    check("24 车密度 ≤30%", stats.get("density", 100) <= 30, "density=%s%%" % stats.get("density"))

    log("")
    log("## 2. 运行时拓扑接口")
    api.do_login("admin", "123456")
    tok = api.read_token()
    if not tok:
        check("admin 登录", False)
        return finish()
    check("admin 登录", True)
    info = api.request("GET", "/agv/layout", token=tok)
    data = info.get("data") or {}
    check("GET /agv/layout code=200", info.get("code") == 200)
    check("布局 v2 已启用", data.get("enabled") is True, "mode=%s" % data.get("mode"))
    check("接口返回 234 格", len(data.get("cells", [])) == 234, "cells=%d" % len(data.get("cells", [])))
    check("接口 8 月台", sum(1 for c in data.get("cells", []) if c.get("kind") == "dock") == 8)
    check("接口 24 停车位", sum(1 for c in data.get("cells", []) if c.get("kind") == "parking") == 24)
    check("接口 4 充电位", sum(1 for c in data.get("cells", []) if c.get("kind") == "charger") == 4)

    log("")
    log("## 3. 库位坐标与拓扑一致")
    loc = api.request("GET", "/base/location/all", token=tok)
    locs = loc.get("data") or []
    by_code = {l.get("locationCode"): l for l in locs}
    rack_cells = [(c["x"], c["y"]) for c in layout["cells"] if c["kind"] == "rack"]
    codes = ["A02-02-01", "A02-02-02", "A02-02-03", "A02-02-04", "A02-02-05", "A02-02-06",
             "A02-04-01", "A02-04-02", "A02-04-03", "A02-04-04", "A02-04-05", "A02-04-06",
             "A02-05-01", "A02-05-02", "A02-05-03", "A02-05-04", "A02-05-05", "A02-05-06",
             "A02-07-01", "A02-07-02", "A02-07-03", "A02-07-04", "A02-07-05", "A02-07-06"]
    mismatched = []
    for code, (x, y) in zip(codes, sorted(rack_cells, key=lambda p: (p[1], p[0]))):
        item = by_code.get(code)
        if not item or item.get("posX") != x or item.get("posY") != y:
            mismatched.append("%s 期望(%d,%d) 实际%s" % (
                code, x, y, (item.get("posX"), item.get("posY")) if item else "缺失"))
    check("24 货位坐标一致", not mismatched, "; ".join(mismatched[:4]))

    docks = [l for l in locs if l.get("goodsType") == "AGV虚拟月台"]
    check("库中 8 个月台", len(docks) == 8, "实际 %d" % len(docks))

    log("")
    log("## 4. 前端着色源码")
    vmap = os.path.join(ROOT, "wms-web", "src", "views", "agv", "map", "index.vue")
    with open(vmap, encoding="utf-8") as f:
        vue = f.read()
    check("地图页调用 /agv/layout", "getAgvLayout" in vue)
    check("存在 groundStyle 着色函数", "function groundStyle" in vue)
    check("地面层按 kind 渲染", "groundCells" in vue and "c.kind" in vue)

    return finish()


def finish():
    ok = all(r[1] for r in results)
    log("")
    log("## 结论")
    log("")
    passed = sum(1 for r in results if r[1])
    log("- 断言：%d/%d 通过" % (passed, len(results)))
    log("- 结果：**%s**" % ("全部通过" if ok else "存在失败项，未通过"))
    os.makedirs(os.path.dirname(EVID), exist_ok=True)
    with open(EVID, "w", encoding="utf-8") as f:
        f.write("\n".join(lines) + "\n")
    log("- 证据：docs/evidence/M2-布局.md")
    sys.exit(0 if ok else 1)


if __name__ == "__main__":
    main()
