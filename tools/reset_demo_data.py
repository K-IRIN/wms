#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""
演示数据重置：把历次验收/压测造出来的测试单据从"待办列表"里清掉，
保留已审核的历史单据，并把 AGV 车队恢复成 8 台可用、任务/日志清空。

特点：
  * 只改数据，不改表结构；
  * 测试单据只做"作废"（invalid_flag=1 + 原因），不物理删除，可追溯；
  * 幂等：重复执行结果一致；
  * 默认 --dry-run 只打印将影响的行数，加 --apply 才写库。

用法：
  python tools/reset_demo_data.py --dry-run
  python tools/reset_demo_data.py --apply
  python tools/reset_demo_data.py --apply --seed 6
"""

import argparse
import json
import os
import subprocess
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
LAYOUT = os.path.join(ROOT, "src", "main", "resources", "agv", "layout-v4.json")

DB = os.environ.get("WMS_DB", "wms")
USER = os.environ.get("DB_USER", "root")
PWD = os.environ.get("DB_PASSWORD", "123456")

# 测试单据的备注特征（与 verify_*.py / seed_demo_data.py / bench.py 造单一致）
TEST_LIKE = "阶段|验收|验证|压测|bench|演示测试|P0-"
TEST_SQL = "remark REGEXP '%s'" % TEST_LIKE


def mysql(sql, scalar=False):
    cmd = [
        "mysql", "--default-character-set=utf8mb4", "-N", "-B",
        "-u%s" % USER, "-p%s" % PWD, DB, "-e", sql,
    ]
    out = subprocess.run(cmd, capture_output=True, text=True, encoding="utf-8", errors="replace")
    if out.returncode != 0:
        raise RuntimeError((out.stderr or "").strip()[:500])
    text = (out.stdout or "").strip()
    if scalar:
        return text.splitlines()[0].strip() if text else ""
    return text


def scalar(sql, default=0):
    v = mysql(sql, scalar=True)
    try:
        return int(float(v))
    except (TypeError, ValueError):
        return default


def snapshot():
    return {
        "入库-待审核": scalar("SELECT COUNT(*) FROM wms_inbound_order WHERE status=0 AND invalid_flag=0"),
        "入库-已作废": scalar("SELECT COUNT(*) FROM wms_inbound_order WHERE invalid_flag=1"),
        "出库-待审核": scalar("SELECT COUNT(*) FROM wms_outbound_order WHERE status=0 AND invalid_flag=0"),
        "盘点-未完成": scalar("SELECT COUNT(*) FROM wms_check_order WHERE status IN (0,1) AND invalid_flag=0"),
        "移库单": scalar("SELECT COUNT(*) FROM wms_move_order WHERE invalid_flag=0"),
        "今日入库单": scalar(
            "SELECT COUNT(*) FROM wms_inbound_order WHERE invalid_flag=0 AND DATE(create_time)=CURDATE()"),
        "库存行": scalar("SELECT COUNT(*) FROM wms_inventory"),
        "冻结库存": scalar("SELECT COALESCE(SUM(frozen_qty),0) FROM wms_inventory"),
        "空闲货架": scalar(
            "SELECT COUNT(*) FROM wms_location l WHERE l.location_code LIKE 'A02-%' AND l.status<>2 "
            "AND NOT EXISTS (SELECT 1 FROM wms_inventory i WHERE i.location_id=l.id AND i.quantity>0)"),
        "启用AGV": scalar("SELECT COUNT(*) FROM wms_agv_device WHERE enabled=1"),
        "任务数": scalar("SELECT COUNT(*) FROM wms_agv_task"),
        "日志数": scalar("SELECT COUNT(*) FROM wms_agv_log"),
    }


def pending_inbound_to_clear():
    return scalar("SELECT COUNT(*) FROM wms_inbound_order WHERE status IN (0,2) AND invalid_flag=0 AND %s" % TEST_SQL)


def pending_outbound_to_clear():
    return scalar("SELECT COUNT(*) FROM wms_outbound_order WHERE status IN (0,2) AND invalid_flag=0 AND %s" % TEST_SQL)


def plan_rows():
    plan = {
        "作废-入库(待审核/驳回)": pending_inbound_to_clear(),
        "作废-出库(待审核/驳回)": pending_outbound_to_clear(),
        "作废-盘点(待盘点/盘点中)": scalar(
            "SELECT COUNT(*) FROM wms_check_order WHERE status IN (0,1) AND invalid_flag=0 AND %s" % TEST_SQL),
        "作废-移库": scalar("SELECT COUNT(*) FROM wms_move_order WHERE invalid_flag=0 AND %s" % TEST_SQL),
        "重置-AGV启用数": 8,
        "清空-AGV任务": scalar("SELECT COUNT(*) FROM wms_agv_task"),
        "清空-AGV日志": scalar("SELECT COUNT(*) FROM wms_agv_log"),
    }
    return plan


REASON = "演示数据重置（测试单据）"


def apply_reset():
    stmts = [
        "UPDATE wms_inbound_order SET invalid_flag=1, invalid_reason='%s' "
        "WHERE status IN (0,2) AND invalid_flag=0 AND %s" % (REASON, TEST_SQL),
        "UPDATE wms_outbound_order SET invalid_flag=1, invalid_reason='%s' "
        "WHERE status IN (0,2) AND invalid_flag=0 AND %s" % (REASON, TEST_SQL),
        "UPDATE wms_check_order SET invalid_flag=1, invalid_reason='%s' "
        "WHERE status IN (0,1) AND invalid_flag=0 AND %s" % (REASON, TEST_SQL),
        "UPDATE wms_move_order SET invalid_flag=1, invalid_reason='%s' "
        "WHERE invalid_flag=0 AND %s" % (REASON, TEST_SQL),
        # 冻结列归零（重置前先释放预占，避免 frozen>quantity）
        "UPDATE wms_inventory SET frozen_qty=0 WHERE frozen_qty<>0",
        "DELETE FROM wms_agv_task",
        "DELETE FROM wms_agv_log",
    ]
    for s in stmts:
        mysql(s)
    reset_inventory_for_free_racks()
    reconcile_location_status()
    reset_devices()


def reconcile_location_status():
    """库位状态回写：有货=1、无货=0（status=2 锁定不动）。

    验收脚本与日常使用都会把「货清空了但 status 仍是 1」的库位留在库里，
    导致上架时提示“没有空闲库位”、阶段 8 找不到可移库的目标位。
    """
    mysql(
        "UPDATE wms_location l SET l.status = CASE WHEN EXISTS ("
        "  SELECT 1 FROM wms_inventory i WHERE i.location_id = l.id AND i.quantity > 0"
        ") THEN 1 ELSE 0 END "
        "WHERE l.location_code LIKE 'A02-%%' AND l.status <> 2")


def reset_inventory_for_free_racks(need=12):
    """保证至少 need 个空货架位：把数量最小的若干货架行清零。"""
    free = scalar(
        "SELECT COUNT(*) FROM wms_location l WHERE l.location_code LIKE 'A02-%' AND l.status<>2 "
        "AND NOT EXISTS (SELECT 1 FROM wms_inventory i WHERE i.location_id=l.id AND i.quantity>0)")
    if free >= need:
        return 0
    short = need - free
    ids = mysql(
        "SELECT i.location_id FROM wms_inventory i JOIN wms_location l ON l.id=i.location_id "
        "WHERE l.location_code LIKE 'A02-%%' AND i.quantity>0 ORDER BY i.quantity ASC LIMIT %d" % short)
    id_list = [x.strip() for x in ids.splitlines() if x.strip()]
    if id_list:
        mysql("UPDATE wms_inventory SET quantity=0, frozen_qty=0 WHERE location_id IN (%s)"
              % ",".join(id_list))
    return len(id_list)


def reset_devices():
    with open(LAYOUT, encoding="utf-8") as f:
        layout = json.load(f)
    parks = layout.get("parking") or []
    DEMO_FLEET = 8
    rows = mysql("SELECT id FROM wms_agv_device ORDER BY agv_code")
    ids = [int(x) for x in rows.splitlines() if x.strip()]
    for idx, dev_id in enumerate(ids):
        enabled = 1 if idx < min(DEMO_FLEET, len(parks)) else 0
        p = parks[idx % len(parks)] if parks else {"x": 0, "y": 11}
        mysql(
            "UPDATE wms_agv_device SET enabled=%d, status=0, battery=100, "
            "pos_x=%d, pos_y=%d, home_x=%d, home_y=%d WHERE id=%d"
            % (enabled, p["x"], p["y"], p["x"], p["y"], dev_id))


def seed_inventory():
    """给 12 个空货架铺上多物料库存，让看板/库存页有内容（演示数据，可 repeat）。"""
    # 只在"已有货"的货架上加不同物料，避免占用留白的空闲货架（否则上架验收会缺空位）
    rows = mysql(
        "SELECT DISTINCT location_id FROM wms_inventory WHERE quantity>0 "
        "ORDER BY location_id LIMIT 8")
    locs = [int(x) for x in rows.splitlines() if x.strip()]
    if not locs:
        print("  ! 没有已占用货架，跳过铺库存")
        return 0
    # 物料 id 不连续（有删除），必须从库里取真实 id
    mrows = mysql("SELECT id FROM wms_material WHERE status=1 ORDER BY id")
    mids = [int(x) for x in mrows.splitlines() if x.strip()]
    if not mids:
        print("  ! 没有可用物料，跳过铺库存")
        return 0
    n = 0
    for idx, loc in enumerate(locs):
        for j in range(2):
            mid = mids[(idx * 2 + j) % len(mids)]
            qty = 90 + (idx * 137 + j * 41) % 700
            mysql(
                "INSERT INTO wms_inventory (warehouse_id, location_id, material_id, quantity, frozen_qty) "
                "VALUES (1, %d, %d, %d, 0) ON DUPLICATE KEY UPDATE quantity=%d, frozen_qty=0"
                % (loc, mid, qty, qty))
            n += 1
    print("  已铺演示库存：%d 条（8 个货架 × 2 种物料，物料 1..12）" % n)
    return n


def seed_history(days=7, per_day=3):
    """造过去 N 天的"已完成"出入库单，让趋势图有形状；按备注可重复清理。"""
    import datetime
    mysql("DELETE FROM wms_inbound_item WHERE order_id IN "
          "(SELECT id FROM wms_inbound_order WHERE remark LIKE '演示-历史%%')")
    mysql("DELETE FROM wms_outbound_item WHERE order_id IN "
          "(SELECT id FROM wms_outbound_order WHERE remark LIKE '演示-历史%%')")
    mysql("DELETE FROM wms_inbound_order WHERE remark LIKE '演示-历史%%'")
    mysql("DELETE FROM wms_outbound_order WHERE remark LIKE '演示-历史%%'")

    today = datetime.date.today()
    made = 0
    for d in range(days, 0, -1):
        day = today - datetime.timedelta(days=d)
        ds = day.strftime("%Y%m%d")
        for k in range(per_day):
            mid = 1 + (d * 3 + k) % 12
            qty = 4 + (d * 5 + k * 3) % 12
            price = 8 + (k % 5) * 4
            amount = qty * price
            no = "RK%s%02d%02d" % (ds, d, k)
            ts = "%s %02d:%02d:00" % (day.strftime("%Y-%m-%d"), 9 + k * 2, 15 + d % 40)
            mysql(
                "INSERT INTO wms_inbound_order (order_no, supplier_id, warehouse_id, order_date, "
                "total_amount, status, applicant, auditor, audit_time, remark, create_time, update_time) "
                "VALUES ('%s', 1, 1, '%s', %.2f, 3, '演示数据', '演示数据', '%s', '演示-历史-入库', '%s', '%s')"
                % (no, day, amount, ts, ts, ts))
            oid = mysql("SELECT id FROM wms_inbound_order WHERE order_no='%s'" % no).strip()
            mysql(
                "INSERT INTO wms_inbound_item (order_id, material_id, quantity, price, amount, "
                "quality_status, shelf_status) VALUES (%s, %d, %d, %.2f, %.2f, 1, 1)"
                % (oid, mid, qty, price, amount))
            made += 1

            ono = "CK%s%02d%02d" % (ds, d, k)
            oamount = (qty - 1) * (price + 2)
            mysql(
                "INSERT INTO wms_outbound_order (order_no, customer_id, warehouse_id, order_date, "
                "total_amount, status, pick_status, review_status, applicant, auditor, audit_time, "
                "remark, create_time, update_time) "
                "VALUES ('%s', 1, 1, '%s', %.2f, 3, 2, 1, '演示数据', '演示数据', '%s', "
                "'演示-历史-出库', '%s', '%s')"
                % (ono, day, oamount, ts, ts, ts))
            ooid = mysql("SELECT id FROM wms_outbound_order WHERE order_no='%s'" % ono).strip()
            mysql(
                "INSERT INTO wms_outbound_item (order_id, material_id, quantity, picked_qty, price, amount) "
                "VALUES (%s, %d, %d, %d, %.2f, %.2f)"
                % (ooid, mid, qty - 1, qty - 1, price + 2, oamount))
    print("  已造演示历史单：入库 %d 张、出库 %d 张（近 %d 天）" % (made, made, days))
    return made


def seed_demo(count):
    """通过真实接口补少量"待审核"演示单，让列表看起来像在用的系统。"""
    sys.path.insert(0, os.path.join(ROOT, "tools"))
    import api as A  # noqa: E402
    import time

    if A.do_login("admin", "123456") != 0:
        print("  ! 登录失败，跳过 seed（后端是否在跑？）")
        return 0
    tok = A.read_token()
    if not tok:
        print("  ! 未拿到 token，跳过 seed")
        return 0
    today = time.strftime("%Y-%m-%d")
    # 幂等：先作废上一轮 seed 的演示单，避免重复堆叠
    mysql("UPDATE wms_inbound_order SET invalid_flag=1, invalid_reason='演示数据重置（重复 seed）' "
          "WHERE remark LIKE '演示-12月%%' AND invalid_flag=0")
    mysql("UPDATE wms_outbound_order SET invalid_flag=1, invalid_reason='演示数据重置（重复 seed）' "
          "WHERE remark LIKE '演示-12月%%' AND invalid_flag=0")
    made = 0
    mrows = mysql("SELECT id FROM wms_material WHERE status=1 ORDER BY id")
    mids = [int(x) for x in mrows.splitlines() if x.strip()] or [1]
    for i in range(count):
        body = {
            "supplierId": 1, "warehouseId": 1, "orderDate": today,
            "remark": "演示-12月-%02d" % (i + 1),
            "items": [{"materialId": mids[i % len(mids)], "quantity": 3 + i, "price": 10.0 + i * 2}],
        }
        res = A.request("POST", "/inbound/create", body, token=tok)
        if res.get("code") == 200:
            made += 1
        else:
            print("  建单失败：", res.get("msg"))

    out_n = max(1, count // 2)
    made_out = 0
    for i in range(out_n):
        body = {
            "customerId": 1, "warehouseId": 1, "orderDate": today,
            "remark": "演示-12月-出库-%02d" % (i + 1),
            "items": [{"materialId": mids[i % len(mids)], "quantity": 1 + i, "price": 12.0}],
        }
        res = A.request("POST", "/outbound/create", body, token=tok)
        if res.get("code") == 200:
            made_out += 1
        else:
            print("  出库建单失败：", res.get("msg"))
    print("  已补出库演示单：%d 张" % made_out)
    return made


def print_table(title, data):
    print("\n" + title)
    width = max(len(k) for k in data) if data else 10
    for k, v in data.items():
        print("  %-*s : %s" % (width, k, v))


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--apply", action="store_true", help="真正写库（默认 dry-run）")
    ap.add_argument("--dry-run", action="store_true", help="显式 dry-run（默认行为）")
    ap.add_argument("--seed", type=int, default=0, help="重置后补 N 张演示入库单")
    args = ap.parse_args()

    before = snapshot()
    plan = plan_rows()
    print_table("当前数据", before)
    print_table("本次计划", plan)

    if not args.apply:
        print("\n[dry-run] 未写库。确认无误后执行：python tools/reset_demo_data.py --apply")
        return 0

    apply_reset()
    seeded = 0
    if args.seed:
        seed_inventory()
        seed_history()
        seeded = seed_demo(args.seed)

    after = snapshot()
    print_table("重置后", after)
    if seeded:
        print("  已补演示入库单：%d 张" % seeded)

    ok = (
        after["入库-待审核"] <= 15
        and after["出库-待审核"] <= 15
        and after["盘点-未完成"] <= 15
        and after["冻结库存"] == 0
        and after["空闲货架"] >= 10
        and after["启用AGV"] == 8
        and after["任务数"] == 0
    )
    print("\n结论：%s" % ("OK 演示数据已就绪" if ok else "WARN 仍有指标不达标，见上表"))
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main())
