-- 由 tools/gen_layout.py 生成：布局 v2（18x13）。只改坐标，不改表结构。
-- 执行前请确认 wms_location 已有下列 A02-* 货位行。
SET NAMES utf8mb4;
START TRANSACTION;
UPDATE wms_location SET pos_x=3, pos_y=2 WHERE location_code='A02-02-01';
UPDATE wms_location SET pos_x=4, pos_y=2 WHERE location_code='A02-02-02';
UPDATE wms_location SET pos_x=6, pos_y=2 WHERE location_code='A02-02-03';
UPDATE wms_location SET pos_x=7, pos_y=2 WHERE location_code='A02-02-04';
UPDATE wms_location SET pos_x=9, pos_y=2 WHERE location_code='A02-02-05';
UPDATE wms_location SET pos_x=10, pos_y=2 WHERE location_code='A02-02-06';
UPDATE wms_location SET pos_x=12, pos_y=2 WHERE location_code='A02-04-01';
UPDATE wms_location SET pos_x=13, pos_y=2 WHERE location_code='A02-04-02';
UPDATE wms_location SET pos_x=3, pos_y=3 WHERE location_code='A02-04-03';
UPDATE wms_location SET pos_x=4, pos_y=3 WHERE location_code='A02-04-04';
UPDATE wms_location SET pos_x=6, pos_y=3 WHERE location_code='A02-04-05';
UPDATE wms_location SET pos_x=7, pos_y=3 WHERE location_code='A02-04-06';
UPDATE wms_location SET pos_x=9, pos_y=3 WHERE location_code='A02-05-01';
UPDATE wms_location SET pos_x=10, pos_y=3 WHERE location_code='A02-05-02';
UPDATE wms_location SET pos_x=12, pos_y=3 WHERE location_code='A02-05-03';
UPDATE wms_location SET pos_x=13, pos_y=3 WHERE location_code='A02-05-04';
UPDATE wms_location SET pos_x=3, pos_y=4 WHERE location_code='A02-05-05';
UPDATE wms_location SET pos_x=4, pos_y=4 WHERE location_code='A02-05-06';
UPDATE wms_location SET pos_x=6, pos_y=4 WHERE location_code='A02-07-01';
UPDATE wms_location SET pos_x=7, pos_y=4 WHERE location_code='A02-07-02';
UPDATE wms_location SET pos_x=9, pos_y=4 WHERE location_code='A02-07-03';
UPDATE wms_location SET pos_x=10, pos_y=4 WHERE location_code='A02-07-04';
UPDATE wms_location SET pos_x=12, pos_y=4 WHERE location_code='A02-07-05';
UPDATE wms_location SET pos_x=13, pos_y=4 WHERE location_code='A02-07-06';
UPDATE wms_location SET pos_x=1, pos_y=1 WHERE location_code='A01-DOCK';
UPDATE wms_location SET pos_x=1, pos_y=3 WHERE location_code='A01-DOCK-N';
UPDATE wms_location SET pos_x=16, pos_y=1 WHERE location_code='A01-DOCK-OUT';
UPDATE wms_location SET pos_x=16, pos_y=3 WHERE location_code='A01-DOCK-NOUT';
INSERT INTO wms_location (area_id, location_code, capacity, goods_type, status, remark, pos_x, pos_y)
SELECT area_id, 'A01-DOCK-W3', 1, 'AGV虚拟月台', 0, '布局v2月台', 1, 5 FROM wms_location
 WHERE location_code='A01-DOCK' AND NOT EXISTS (SELECT 1 FROM wms_location x WHERE x.location_code='A01-DOCK-W3')
 LIMIT 1;
INSERT INTO wms_location (area_id, location_code, capacity, goods_type, status, remark, pos_x, pos_y)
SELECT area_id, 'A01-DOCK-W4', 1, 'AGV虚拟月台', 0, '布局v2月台', 1, 7 FROM wms_location
 WHERE location_code='A01-DOCK' AND NOT EXISTS (SELECT 1 FROM wms_location x WHERE x.location_code='A01-DOCK-W4')
 LIMIT 1;
INSERT INTO wms_location (area_id, location_code, capacity, goods_type, status, remark, pos_x, pos_y)
SELECT area_id, 'A01-DOCK-E3', 1, 'AGV虚拟月台', 0, '布局v2月台', 16, 5 FROM wms_location
 WHERE location_code='A01-DOCK' AND NOT EXISTS (SELECT 1 FROM wms_location x WHERE x.location_code='A01-DOCK-E3')
 LIMIT 1;
INSERT INTO wms_location (area_id, location_code, capacity, goods_type, status, remark, pos_x, pos_y)
SELECT area_id, 'A01-DOCK-E4', 1, 'AGV虚拟月台', 0, '布局v2月台', 16, 7 FROM wms_location
 WHERE location_code='A01-DOCK' AND NOT EXISTS (SELECT 1 FROM wms_location x WHERE x.location_code='A01-DOCK-E4')
 LIMIT 1;
COMMIT;
