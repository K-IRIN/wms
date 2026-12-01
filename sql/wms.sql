-- ============================================================
-- WMS 智能仓储管理系统 数据库脚本
-- 数据库：wms    字符集：utf8mb4
-- 内容：建库 + 25 张表 + 初始化数据（含 v2.0 AGV 扩展增量）
-- 执行方式：mysql -uroot -p --default-character-set=utf8mb4 < sql/wms.sql
-- ============================================================

CREATE DATABASE IF NOT EXISTS wms DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci;
USE wms;

-- ----------------------------
-- 一、权限相关（5 张表）
-- ----------------------------

-- 用户表
CREATE TABLE sys_user (
    id               BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键',
    username         VARCHAR(50)  NOT NULL COMMENT '登录账号',
    password         VARCHAR(100) NOT NULL COMMENT '密码（BCrypt加密）',
    nickname         VARCHAR(50)  DEFAULT NULL COMMENT '昵称',
    real_name        VARCHAR(50)  DEFAULT NULL COMMENT '姓名',
    dept             VARCHAR(50)  DEFAULT NULL COMMENT '部门',
    phone            VARCHAR(20)  DEFAULT NULL COMMENT '手机号',
    avatar           VARCHAR(255) DEFAULT NULL COMMENT '头像URL',
    status           TINYINT      NOT NULL DEFAULT 1 COMMENT '状态：0禁用 1启用 2锁定',
    login_fail_count INT          NOT NULL DEFAULT 0 COMMENT '连续登录失败次数',
    lock_time        DATETIME     DEFAULT NULL COMMENT '锁定时间',
    last_login_time  DATETIME     DEFAULT NULL COMMENT '最后登录时间',
    last_login_ip    VARCHAR(50)  DEFAULT NULL COMMENT '最后登录IP',
    create_time      DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    update_time      DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    PRIMARY KEY (id),
    UNIQUE KEY uk_username (username)
) ENGINE = InnoDB COMMENT = '用户表';

-- 角色表
CREATE TABLE sys_role (
    id          BIGINT      NOT NULL AUTO_INCREMENT COMMENT '主键',
    role_code   VARCHAR(50) NOT NULL COMMENT '角色编码：ADMIN/MANAGER/OPERATOR/GUEST',
    role_name   VARCHAR(50) NOT NULL COMMENT '角色名称',
    description VARCHAR(255) DEFAULT NULL COMMENT '角色描述',
    status      TINYINT     NOT NULL DEFAULT 1 COMMENT '状态：0禁用 1启用',
    create_time DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    update_time DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    PRIMARY KEY (id),
    UNIQUE KEY uk_role_code (role_code)
) ENGINE = InnoDB COMMENT = '角色表';

-- 菜单表（含按钮权限）
CREATE TABLE sys_menu (
    id          BIGINT      NOT NULL AUTO_INCREMENT COMMENT '主键',
    parent_id   BIGINT      NOT NULL DEFAULT 0 COMMENT '父菜单ID，0为顶级',
    menu_name   VARCHAR(50) NOT NULL COMMENT '菜单名称',
    menu_type   CHAR(1)     NOT NULL DEFAULT 'C' COMMENT '类型：M目录 C菜单 F按钮',
    path        VARCHAR(200) DEFAULT NULL COMMENT '前端路由地址',
    icon        VARCHAR(50)  DEFAULT NULL COMMENT '图标',
    perms       VARCHAR(100) DEFAULT NULL COMMENT '权限标识，如 wms:material:list',
    sort        INT         NOT NULL DEFAULT 0 COMMENT '排序',
    status      TINYINT     NOT NULL DEFAULT 1 COMMENT '状态：0隐藏 1显示',
    create_time DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    update_time DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    PRIMARY KEY (id)
) ENGINE = InnoDB COMMENT = '菜单权限表';

-- 用户-角色关联表
CREATE TABLE sys_user_role (
    id      BIGINT NOT NULL AUTO_INCREMENT COMMENT '主键',
    user_id BIGINT NOT NULL COMMENT '用户ID',
    role_id BIGINT NOT NULL COMMENT '角色ID',
    PRIMARY KEY (id),
    UNIQUE KEY uk_user_role (user_id, role_id)
) ENGINE = InnoDB COMMENT = '用户角色关联表';

-- 角色-菜单关联表
CREATE TABLE sys_role_menu (
    id      BIGINT NOT NULL AUTO_INCREMENT COMMENT '主键',
    role_id BIGINT NOT NULL COMMENT '角色ID',
    menu_id BIGINT NOT NULL COMMENT '菜单ID',
    PRIMARY KEY (id),
    UNIQUE KEY uk_role_menu (role_id, menu_id)
) ENGINE = InnoDB COMMENT = '角色菜单关联表';

-- ----------------------------
-- 二、基础资料（7 张表）
-- ----------------------------

-- 仓库表
CREATE TABLE wms_warehouse (
    id             BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键',
    warehouse_code VARCHAR(50)  NOT NULL COMMENT '仓库编号',
    warehouse_name VARCHAR(100) NOT NULL COMMENT '仓库名称',
    address        VARCHAR(255) DEFAULT NULL COMMENT '仓库地址',
    warehouse_type VARCHAR(50)  DEFAULT NULL COMMENT '仓库类型：原料仓/半成品仓/成品仓/综合仓',
    manager        VARCHAR(50)  DEFAULT NULL COMMENT '负责人',
    phone          VARCHAR(20)  DEFAULT NULL COMMENT '联系电话',
    status         TINYINT      NOT NULL DEFAULT 1 COMMENT '状态：0停用 1启用',
    remark         VARCHAR(500) DEFAULT NULL COMMENT '备注',
    create_time    DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    update_time    DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    PRIMARY KEY (id),
    UNIQUE KEY uk_warehouse_code (warehouse_code)
) ENGINE = InnoDB COMMENT = '仓库表';

-- 库区表
CREATE TABLE wms_area (
    id          BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键',
    warehouse_id BIGINT      NOT NULL COMMENT '所属仓库ID',
    area_code   VARCHAR(50)  NOT NULL COMMENT '库区编号',
    area_name   VARCHAR(100) NOT NULL COMMENT '库区名称',
    status      TINYINT      NOT NULL DEFAULT 1 COMMENT '状态：0停用 1启用',
    remark      VARCHAR(500) DEFAULT NULL COMMENT '备注',
    create_time DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    update_time DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    PRIMARY KEY (id),
    UNIQUE KEY uk_wh_area (warehouse_id, area_code)
) ENGINE = InnoDB COMMENT = '库区表';

-- 库位表
CREATE TABLE wms_location (
    id            BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键',
    area_id       BIGINT       NOT NULL COMMENT '所属库区ID',
    location_code VARCHAR(50)  NOT NULL COMMENT '库位编号',
    capacity      DECIMAL(10,2) DEFAULT NULL COMMENT '库位容量',
    goods_type    VARCHAR(100) DEFAULT NULL COMMENT '可存放物料类型',
    status        TINYINT      NOT NULL DEFAULT 0 COMMENT '状态：0空闲 1占用 2禁用',
    remark        VARCHAR(500) DEFAULT NULL COMMENT '备注',
    create_time   DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    update_time   DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    PRIMARY KEY (id),
    UNIQUE KEY uk_area_location (area_id, location_code)
) ENGINE = InnoDB COMMENT = '库位表';

-- 物料分类表
CREATE TABLE wms_material_category (
    id            BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键',
    parent_id     BIGINT       NOT NULL DEFAULT 0 COMMENT '父分类ID，0为顶级',
    category_name VARCHAR(100) NOT NULL COMMENT '分类名称',
    sort          INT          NOT NULL DEFAULT 0 COMMENT '排序',
    status        TINYINT      NOT NULL DEFAULT 1 COMMENT '状态：0停用 1启用',
    create_time   DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    update_time   DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    PRIMARY KEY (id)
) ENGINE = InnoDB COMMENT = '物料分类表';

-- 物料SKU表
CREATE TABLE wms_material (
    id             BIGINT        NOT NULL AUTO_INCREMENT COMMENT '主键',
    material_code  VARCHAR(50)   NOT NULL COMMENT '物料编号',
    material_name  VARCHAR(100)  NOT NULL COMMENT '物料名称',
    spec           VARCHAR(100)  DEFAULT NULL COMMENT '规格型号',
    unit           VARCHAR(20)   DEFAULT NULL COMMENT '计量单位',
    purchase_price DECIMAL(10,2) DEFAULT 0.00 COMMENT '采购单价',
    sale_price     DECIMAL(10,2) DEFAULT 0.00 COMMENT '销售单价',
    category_id    BIGINT        DEFAULT NULL COMMENT '物料分类ID',
    shelf_life     INT           DEFAULT NULL COMMENT '保质期（天），NULL表示无保质期',
    stock_upper    INT           DEFAULT NULL COMMENT '库存上限（预警用）',
    stock_lower    INT           DEFAULT NULL COMMENT '库存下限（预警用）',
    status         TINYINT       NOT NULL DEFAULT 1 COMMENT '状态：0停用 1启用',
    remark         VARCHAR(500)  DEFAULT NULL COMMENT '备注',
    create_time    DATETIME      NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    update_time    DATETIME      NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    PRIMARY KEY (id),
    UNIQUE KEY uk_material_code (material_code)
) ENGINE = InnoDB COMMENT = '物料SKU表';

-- 供应商表
CREATE TABLE wms_supplier (
    id               BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键',
    supplier_code    VARCHAR(50)  NOT NULL COMMENT '供应商编号',
    supplier_name    VARCHAR(100) NOT NULL COMMENT '供应商名称',
    contact          VARCHAR(50)  DEFAULT NULL COMMENT '联系人',
    phone            VARCHAR(20)  DEFAULT NULL COMMENT '联系电话',
    address          VARCHAR(255) DEFAULT NULL COMMENT '地址',
    cooperate_status TINYINT      NOT NULL DEFAULT 1 COMMENT '合作状态：0终止合作 1合作中',
    remark           VARCHAR(500) DEFAULT NULL COMMENT '备注',
    create_time      DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    update_time      DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    PRIMARY KEY (id),
    UNIQUE KEY uk_supplier_code (supplier_code)
) ENGINE = InnoDB COMMENT = '供应商表';

-- 客户表
CREATE TABLE wms_customer (
    id            BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键',
    customer_code VARCHAR(50)  NOT NULL COMMENT '客户编号',
    customer_name VARCHAR(100) NOT NULL COMMENT '客户名称',
    contact       VARCHAR(50)  DEFAULT NULL COMMENT '联系人',
    phone         VARCHAR(20)  DEFAULT NULL COMMENT '联系电话',
    address       VARCHAR(255) DEFAULT NULL COMMENT '地址',
    level         VARCHAR(20)  DEFAULT '普通' COMMENT '合作等级：普通/银牌/金牌',
    status        TINYINT      NOT NULL DEFAULT 1 COMMENT '状态：0停用 1启用',
    remark        VARCHAR(500) DEFAULT NULL COMMENT '备注',
    create_time   DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    update_time   DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    PRIMARY KEY (id),
    UNIQUE KEY uk_customer_code (customer_code)
) ENGINE = InnoDB COMMENT = '客户表';

-- ----------------------------
-- 三、业务单据（7 张表）
-- ----------------------------

-- 入库单主表
CREATE TABLE wms_inbound_order (
    id            BIGINT        NOT NULL AUTO_INCREMENT COMMENT '主键',
    order_no      VARCHAR(50)   NOT NULL COMMENT '入库单号，规则RK+日期+序号',
    supplier_id   BIGINT        NOT NULL COMMENT '供应商ID',
    warehouse_id  BIGINT        NOT NULL COMMENT '入库仓库ID',
    order_date    DATE          NOT NULL COMMENT '入库日期',
    total_amount  DECIMAL(12,2) NOT NULL DEFAULT 0.00 COMMENT '入库总金额',
    status        TINYINT       NOT NULL DEFAULT 0 COMMENT '单据状态：0待审核 1已审核 2已驳回 3已完成',
    applicant     VARCHAR(50)   DEFAULT NULL COMMENT '制单人',
    auditor       VARCHAR(50)   DEFAULT NULL COMMENT '审核人',
    audit_time    DATETIME      DEFAULT NULL COMMENT '审核时间',
    audit_remark  VARCHAR(500)  DEFAULT NULL COMMENT '审核意见',
    invalid_flag  TINYINT       NOT NULL DEFAULT 0 COMMENT '作废标记：0正常 1已作废',
    invalid_reason VARCHAR(500) DEFAULT NULL COMMENT '作废原因',
    remark        VARCHAR(500)  DEFAULT NULL COMMENT '备注',
    create_time   DATETIME      NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    update_time   DATETIME      NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    PRIMARY KEY (id),
    UNIQUE KEY uk_order_no (order_no)
) ENGINE = InnoDB COMMENT = '入库单主表';

-- 入库单明细表
CREATE TABLE wms_inbound_item (
    id             BIGINT        NOT NULL AUTO_INCREMENT COMMENT '主键',
    order_id       BIGINT        NOT NULL COMMENT '入库单ID',
    material_id    BIGINT        NOT NULL COMMENT '物料ID',
    quantity       INT           NOT NULL COMMENT '入库数量',
    price          DECIMAL(10,2) NOT NULL DEFAULT 0.00 COMMENT '入库单价',
    amount         DECIMAL(12,2) NOT NULL DEFAULT 0.00 COMMENT '金额=数量×单价',
    quality_status TINYINT       NOT NULL DEFAULT 0 COMMENT '质检状态：0待质检 1合格 2不合格',
    location_id    BIGINT        DEFAULT NULL COMMENT '上架库位ID',
    shelf_status   TINYINT       NOT NULL DEFAULT 0 COMMENT '上架状态：0未上架 1已上架',
    remark         VARCHAR(500)  DEFAULT NULL COMMENT '备注',
    create_time    DATETIME      NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    update_time    DATETIME      NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    PRIMARY KEY (id),
    KEY idx_order_id (order_id)
) ENGINE = InnoDB COMMENT = '入库单明细表';

-- 出库单主表
CREATE TABLE wms_outbound_order (
    id             BIGINT        NOT NULL AUTO_INCREMENT COMMENT '主键',
    order_no       VARCHAR(50)   NOT NULL COMMENT '出库单号，规则CK+日期+序号',
    customer_id    BIGINT        NOT NULL COMMENT '客户ID',
    warehouse_id   BIGINT        NOT NULL COMMENT '出库仓库ID',
    order_date     DATE          NOT NULL COMMENT '出库日期',
    total_amount   DECIMAL(12,2) NOT NULL DEFAULT 0.00 COMMENT '出库总金额',
    status         TINYINT       NOT NULL DEFAULT 0 COMMENT '单据状态：0待审核 1已审核 2已驳回 3已完成',
    pick_status    TINYINT       NOT NULL DEFAULT 0 COMMENT '拣货状态：0未拣货 1拣货中 2已拣货',
    review_status  TINYINT       NOT NULL DEFAULT 0 COMMENT '复核状态：0未复核 1已复核',
    applicant      VARCHAR(50)   DEFAULT NULL COMMENT '制单人',
    auditor        VARCHAR(50)   DEFAULT NULL COMMENT '审核人',
    audit_time     DATETIME      DEFAULT NULL COMMENT '审核时间',
    audit_remark   VARCHAR(500)  DEFAULT NULL COMMENT '审核意见',
    invalid_flag   TINYINT       NOT NULL DEFAULT 0 COMMENT '作废标记：0正常 1已作废',
    invalid_reason VARCHAR(500)  DEFAULT NULL COMMENT '作废原因',
    remark         VARCHAR(500)  DEFAULT NULL COMMENT '备注',
    create_time    DATETIME      NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    update_time    DATETIME      NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    PRIMARY KEY (id),
    UNIQUE KEY uk_order_no (order_no)
) ENGINE = InnoDB COMMENT = '出库单主表';

-- 出库单明细表
CREATE TABLE wms_outbound_item (
    id          BIGINT        NOT NULL AUTO_INCREMENT COMMENT '主键',
    order_id    BIGINT        NOT NULL COMMENT '出库单ID',
    material_id BIGINT        NOT NULL COMMENT '物料ID',
    location_id BIGINT        DEFAULT NULL COMMENT '拣货库位ID',
    quantity    INT           NOT NULL COMMENT '出库数量',
    picked_qty  INT           NOT NULL DEFAULT 0 COMMENT '已拣数量',
    price       DECIMAL(10,2) NOT NULL DEFAULT 0.00 COMMENT '出库单价',
    amount      DECIMAL(12,2) NOT NULL DEFAULT 0.00 COMMENT '金额=数量×单价',
    remark      VARCHAR(500)  DEFAULT NULL COMMENT '备注',
    create_time DATETIME      NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    update_time DATETIME      NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    PRIMARY KEY (id),
    KEY idx_order_id (order_id)
) ENGINE = InnoDB COMMENT = '出库单明细表';

-- 盘点单主表
CREATE TABLE wms_check_order (
    id            BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键',
    order_no      VARCHAR(50)  NOT NULL COMMENT '盘点单号，规则PD+日期+序号',
    warehouse_id  BIGINT       NOT NULL COMMENT '盘点仓库ID',
    scope_type    TINYINT      NOT NULL DEFAULT 1 COMMENT '盘点范围：1按仓库 2按库区 3按物料分类',
    area_id       BIGINT       DEFAULT NULL COMMENT '库区ID（按库区时必填）',
    category_id   BIGINT       DEFAULT NULL COMMENT '物料分类ID（按分类时必填）',
    check_period  VARCHAR(20)  DEFAULT NULL COMMENT '盘点周期：月度/季度/年度',
    status        TINYINT      NOT NULL DEFAULT 0 COMMENT '单据状态：0待盘点 1待审核 2已审核 3已完成',
    checker       VARCHAR(50)  DEFAULT NULL COMMENT '盘点人',
    auditor       VARCHAR(50)  DEFAULT NULL COMMENT '审核人',
    audit_time    DATETIME     DEFAULT NULL COMMENT '审核时间',
    audit_remark  VARCHAR(500) DEFAULT NULL COMMENT '审核意见',
    remark        VARCHAR(500) DEFAULT NULL COMMENT '备注',
    invalid_flag  TINYINT      NOT NULL DEFAULT 0 COMMENT '作废标记：0正常 1已作废',
    invalid_reason VARCHAR(500) DEFAULT NULL COMMENT '作废原因',
    create_time   DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    update_time   DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    PRIMARY KEY (id),
    UNIQUE KEY uk_order_no (order_no)
) ENGINE = InnoDB COMMENT = '盘点单主表';

-- 盘点单明细表
CREATE TABLE wms_check_item (
    id          BIGINT      NOT NULL AUTO_INCREMENT COMMENT '主键',
    order_id    BIGINT      NOT NULL COMMENT '盘点单ID',
    material_id BIGINT      NOT NULL COMMENT '物料ID',
    location_id BIGINT      DEFAULT NULL COMMENT '库位ID',
    book_qty    INT         NOT NULL DEFAULT 0 COMMENT '账面数量',
    actual_qty  INT         DEFAULT NULL COMMENT '实际数量',
    diff_qty    INT         DEFAULT NULL COMMENT '盈亏数量=实际-账面',
    reason      VARCHAR(500) DEFAULT NULL COMMENT '盈亏原因说明',
    create_time DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    update_time DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    PRIMARY KEY (id),
    KEY idx_order_id (order_id)
) ENGINE = InnoDB COMMENT = '盘点单明细表';

-- 移库单表
CREATE TABLE wms_move_order (
    id               BIGINT      NOT NULL AUTO_INCREMENT COMMENT '主键',
    order_no         VARCHAR(50) NOT NULL COMMENT '移库单号，规则YK+日期+序号',
    material_id      BIGINT      NOT NULL COMMENT '物料ID',
    from_location_id BIGINT      NOT NULL COMMENT '源库位ID',
    to_location_id   BIGINT      NOT NULL COMMENT '目标库位ID',
    quantity         INT         NOT NULL COMMENT '移库数量',
    status           TINYINT     NOT NULL DEFAULT 0 COMMENT '状态：0待确认 1已完成',
    operator         VARCHAR(50) DEFAULT NULL COMMENT '操作人',
    remark           VARCHAR(500) DEFAULT NULL COMMENT '备注',
    invalid_flag     TINYINT     NOT NULL DEFAULT 0 COMMENT '作废标记：0正常 1已作废',
    invalid_reason   VARCHAR(500) DEFAULT NULL COMMENT '作废原因',
    create_time      DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    update_time      DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    PRIMARY KEY (id),
    UNIQUE KEY uk_order_no (order_no)
) ENGINE = InnoDB COMMENT = '移库单表';

-- ----------------------------
-- 四、库存与日志（3 张表）
-- ----------------------------

-- 库存表
CREATE TABLE wms_inventory (
    id           BIGINT   NOT NULL AUTO_INCREMENT COMMENT '主键',
    warehouse_id BIGINT   NOT NULL COMMENT '仓库ID',
    location_id  BIGINT   NOT NULL COMMENT '库位ID',
    material_id  BIGINT   NOT NULL COMMENT '物料ID',
    quantity     INT      NOT NULL DEFAULT 0 COMMENT '库存数量',
    frozen_qty   INT      NOT NULL DEFAULT 0 COMMENT '冻结数量（不可出库）',
    create_time  DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    update_time  DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    PRIMARY KEY (id),
    UNIQUE KEY uk_wlm (warehouse_id, location_id, material_id)
) ENGINE = InnoDB COMMENT = '库存表';

-- 库存流水表
CREATE TABLE wms_inventory_log (
    id           BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键',
    material_id  BIGINT       NOT NULL COMMENT '物料ID',
    warehouse_id BIGINT       NOT NULL COMMENT '仓库ID',
    location_id  BIGINT       DEFAULT NULL COMMENT '库位ID',
    change_type  VARCHAR(20)  NOT NULL COMMENT '变动类型：入库/出库/移库/盘点/冻结/解冻',
    change_qty   INT          NOT NULL COMMENT '变动数量（正增负减）',
    before_qty   INT          NOT NULL COMMENT '变动前数量',
    after_qty    INT          NOT NULL COMMENT '变动后数量',
    order_no     VARCHAR(50)  DEFAULT NULL COMMENT '关联单据号',
    operator     VARCHAR(50)  DEFAULT NULL COMMENT '操作人',
    remark       VARCHAR(500) DEFAULT NULL COMMENT '备注',
    create_time  DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    PRIMARY KEY (id),
    KEY idx_material_id (material_id),
    KEY idx_order_no (order_no)
) ENGINE = InnoDB COMMENT = '库存流水表';

-- 操作日志表
CREATE TABLE sys_operation_log (
    id          BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键',
    user_id     BIGINT       DEFAULT NULL COMMENT '操作人ID',
    username    VARCHAR(50)  DEFAULT NULL COMMENT '操作人账号',
    operation   VARCHAR(200) NOT NULL COMMENT '操作内容',
    method      VARCHAR(200) DEFAULT NULL COMMENT '请求方式与路径',
    ip          VARCHAR(50)  DEFAULT NULL COMMENT '操作IP',
    params      TEXT         DEFAULT NULL COMMENT '请求参数',
    create_time DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '操作时间',
    PRIMARY KEY (id),
    KEY idx_username (username),
    KEY idx_create_time (create_time)
) ENGINE = InnoDB COMMENT = '操作日志表';

-- ============================================================
-- 初始化数据
-- ============================================================

-- 5 个角色（调度员 DISPATCHER 为 v1.1 新增，负责 AGV 搬运任务建单与队列调度）
INSERT INTO sys_role (id, role_code, role_name, description) VALUES
(1, 'ADMIN',    '管理员',     '拥有系统全部操作权限'),
(2, 'MANAGER',  '仓管员',     '管理库位、执行盘点、审核单据'),
(3, 'OPERATOR', '普通操作员', '仅可进行出入库操作、查看库存'),
(4, 'GUEST',    '访客',       '只读权限'),
(6, 'DISPATCHER','调度员',    '负责 AGV 搬运任务建单、待分配队列调度、地图与监控查看');

-- 管理员账号：admin / 123456（BCrypt 加密存储，登录模块上线后请立即修改）
INSERT INTO sys_user (id, username, password, nickname, real_name, dept, phone, status) VALUES
(1, 'admin', '$2b$12$MOW0do4DqzK3Q0pftJr0qubHaLMDMV46rXuq9Y2SYYO6gNHMw//h.', '系统管理员', '管理员', '信息部', '13800000000', 1);

-- admin 拥有管理员角色
INSERT INTO sys_user_role (user_id, role_id) VALUES (1, 1);

-- 菜单（9 大模块 + 系统管理）
INSERT INTO sys_menu (id, parent_id, menu_name, menu_type, path, icon, perms, sort) VALUES
(1,  0,  '数据看板',   'C', '/dashboard',       'Odometer',      'dashboard:view',      1),
(2,  0,  '基础资料',   'M', '/base',            'FolderOpened',  NULL,                 2),
(3,  2,  '仓库管理',   'C', '/base/warehouse',  'OfficeBuilding','wms:warehouse:list', 1),
(18, 2,  '库区库位',   'C', '/base/location',   'MapLocation',   'wms:location:list',  2),
(4,  2,  '物料管理',   'C', '/base/material',   'Goods',         'wms:material:list',  3),
(5,  2,  '供应商管理', 'C', '/base/supplier',   'Van',           'wms:supplier:list',  4),
(6,  2,  '客户管理',   'C', '/base/customer',   'User',          'wms:customer:list',  5),
(7,  0,  '采购入库',   'C', '/inbound',         'Download',      'wms:inbound:list',   3),
(8,  0,  '销售出库',   'C', '/outbound',        'Upload',        'wms:outbound:list',  4),
(9,  0,  '库存管理',   'C', '/inventory',       'Box',           'wms:inventory:list', 5),
(10, 0,  '条码管理',   'C', '/qrcode',          'FullScreen',    'wms:qrcode:view',    6),
(11, 0,  '库存盘点',   'C', '/check',           'DocumentChecked','wms:check:list',    7),
(12, 0,  '单据中心',   'C', '/doc',             'Tickets',       'wms:doc:list',       8),
(13, 0,  '操作日志',   'C', '/log',             'Memo',          'sys:log:list',       9),
(14, 0,  '系统管理',   'M', '/system',          'Setting',       NULL,                 10),
(15, 14, '用户管理',   'C', '/system/user',     'UserFilled',    'sys:user:list',      1),
(16, 14, '角色管理',   'C', '/system/role',     'Key',           'sys:role:list',      2),
(17, 14, '菜单管理',   'C', '/system/menu',     'Operation',     'sys:menu:list',      3);

-- 注：管理员的"拥有全部菜单"授权写在文件末尾的 v1.1 段落（那里才有完整的 24 条菜单），
-- 这里先不插，否则会与末尾的 INSERT 撞唯一键 uk_role_menu。

-- 示例仓库 → 库区 → 库位
INSERT INTO wms_warehouse (id, warehouse_code, warehouse_name, address, warehouse_type, manager, phone) VALUES
(1, 'WH001', '主仓库', 'XX市XX区物流园1号库', '综合仓', '张三', '13800000001');

INSERT INTO wms_area (id, warehouse_id, area_code, area_name) VALUES
(1, 1, 'A01', '收货区'),
(2, 1, 'A02', '存储区');

-- 存储库位在文件末尾的 v1.1 段落统一插入（双通道布局 24 个货架格 + 2 个月台），此处不再预置

-- 物料分类与测试物料
INSERT INTO wms_material_category (id, parent_id, category_name, sort) VALUES
(1, 0, '原材料', 1),
(2, 0, '半成品', 2),
(3, 0, '成品',   3);

INSERT INTO wms_material (id, material_code, material_name, spec, unit, purchase_price, sale_price, category_id, shelf_life, stock_upper, stock_lower) VALUES
(1, 'M001', '十字螺丝',   'M4×10mm',     '盒',  5.50,   8.00,   1, NULL, 5000, 200),
(2, 'M002', '主控电路板', 'PCB-V2.1',    '块',  45.00,  68.00,  1, 730,  1000, 50),
(3, 'M003', '包装纸箱',   '40×30×30cm',  '个',  2.00,   3.50,   1, NULL, 8000, 500),
(4, 'M004', '蓝牙音箱',   'BS-2026 黑色', '台', 120.00, 199.00, 3, 1095, 500,  20);

-- 示例供应商与客户
INSERT INTO wms_supplier (id, supplier_code, supplier_name, contact, phone, address, cooperate_status) VALUES
(1, 'S001', '深圳电子元件厂', '李经理', '13900000001', '深圳市宝安区XX工业园', 1);

INSERT INTO wms_customer (id, customer_code, customer_name, contact, phone, address, level) VALUES
(1, 'C001', '杭州贸易有限公司', '王总', '13900000002', '杭州市西湖区XX大厦', '金牌');

-- ============================================================
-- 完成！共 25 张表：
-- 权限 5 张：sys_user / sys_role / sys_menu / sys_user_role / sys_role_menu
-- 基础 7 张：wms_warehouse / wms_area / wms_location / wms_material_category / wms_material / wms_supplier / wms_customer
-- 单据 7 张：wms_inbound_order / wms_inbound_item / wms_outbound_order / wms_outbound_item / wms_check_order / wms_check_item / wms_move_order
-- 库存日志 3 张：wms_inventory / wms_inventory_log / sys_operation_log
-- AGV 3 张（v2.0 二期扩展）：wms_agv_device / wms_agv_task / wms_agv_log
-- ============================================================

-- ============================================================
-- 二期扩展 v2.0：WCS-AGV 设备调度模拟（增量部分，阶段 E1）
-- 新增 3 张表：wms_agv_device / wms_agv_task / wms_agv_log
-- 库位表增加地图坐标；新增"设备运维员"角色与"设备监控"菜单
-- ============================================================

-- 【E1.2】库位地图坐标（为 AGV 路径模拟做准备）
ALTER TABLE wms_location
    ADD COLUMN pos_x INT DEFAULT NULL COMMENT '地图X坐标（列）' AFTER remark,
    ADD COLUMN pos_y INT DEFAULT NULL COMMENT '地图Y坐标（行）' AFTER pos_x;

-- 注：坐标不再靠"编号回填"批量 UPDATE——v1.1 的库位在文件末尾按双通道布局显式写入 pos_x/pos_y，
-- 避免"手工坐标被编号覆盖"的老问题（见 BasLocationController.parsePosFromCode）。

-- 【E1.1】AGV 设备档案表
CREATE TABLE wms_agv_device (
    id          BIGINT        NOT NULL AUTO_INCREMENT COMMENT '主键',
    agv_code    VARCHAR(50)   NOT NULL COMMENT 'AGV编号',
    agv_name    VARCHAR(50)   DEFAULT NULL COMMENT 'AGV名称',
    max_load    DECIMAL(10,2) NOT NULL DEFAULT 500.00 COMMENT '最大载重(kg)',
    speed       DECIMAL(5,2)  NOT NULL DEFAULT 1.00 COMMENT '行驶速度(格/秒)',
    battery     INT           NOT NULL DEFAULT 100 COMMENT '电量(%)',
    status      TINYINT       NOT NULL DEFAULT 0 COMMENT '运行状态：0空闲 1运行中 2充电中 3故障',
    enabled     TINYINT       NOT NULL DEFAULT 1 COMMENT '是否启用：0停用 1启用',
    pos_x       INT           NOT NULL DEFAULT 0 COMMENT '当前X坐标',
    pos_y       INT           NOT NULL DEFAULT 0 COMMENT '当前Y坐标',
    home_x      INT           NOT NULL DEFAULT 0 COMMENT '待命区X坐标',
    home_y      INT           NOT NULL DEFAULT 0 COMMENT '待命区Y坐标',
    remark      VARCHAR(500)  DEFAULT NULL COMMENT '备注',
    create_time DATETIME      NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    update_time DATETIME      NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    PRIMARY KEY (id),
    UNIQUE KEY uk_agv_code (agv_code)
) ENGINE = InnoDB COMMENT = 'AGV设备档案表';

-- 【E1.1】AGV 搬运任务表
CREATE TABLE wms_agv_task (
    id               BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键',
    task_no          VARCHAR(50)  NOT NULL COMMENT '任务编号',
    task_type        VARCHAR(20)  NOT NULL COMMENT '任务类型：入库搬运/出库搬运/移库搬运',
    order_no         VARCHAR(50)  DEFAULT NULL COMMENT '关联WMS单据号',
    material_id      BIGINT       DEFAULT NULL COMMENT '搬运物料ID',
    from_location_id BIGINT       DEFAULT NULL COMMENT '起点库位ID',
    to_location_id   BIGINT       DEFAULT NULL COMMENT '终点库位ID',
    priority         TINYINT      NOT NULL DEFAULT 0 COMMENT '优先级：0普通 1紧急',
    status           TINYINT      NOT NULL DEFAULT 0 COMMENT '状态：0待分配 1前往取货 2取货中 3前往卸货 4卸货中 5返回待命区 6已完成 7已取消',
    agv_id           BIGINT       DEFAULT NULL COMMENT '执行AGV的ID',
    error_msg        VARCHAR(500) DEFAULT NULL COMMENT '异常信息',
    start_time       DATETIME     DEFAULT NULL COMMENT '开始执行时间',
    pick_time        DATETIME     DEFAULT NULL COMMENT '到达取货点时刻（阶段2.4 任务时间线）',
    pick_done_time   DATETIME     DEFAULT NULL COMMENT '取货完成时刻（阶段2.4 任务时间线）',
    drop_time        DATETIME     DEFAULT NULL COMMENT '到达卸货点时刻（阶段2.4 任务时间线）',
    drop_done_time   DATETIME     DEFAULT NULL COMMENT '卸货完成时刻（阶段2.4 任务时间线）',
    empty_distance   INT          NOT NULL DEFAULT 0 COMMENT '空驶里程（格，前往取货段，阶段5.2）',
    loaded_distance  INT          NOT NULL DEFAULT 0 COMMENT '载货里程（格，载货行驶段，阶段5.2）',
    finish_time      DATETIME     DEFAULT NULL COMMENT '完成时间',
    create_time      DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    update_time      DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    PRIMARY KEY (id),
    UNIQUE KEY uk_task_no (task_no),
    KEY idx_agv_id (agv_id),
    KEY idx_status (status),
    KEY idx_order_no (order_no)
) ENGINE = InnoDB COMMENT = 'AGV搬运任务表';

-- 【E1.1】AGV 运行与告警日志表
CREATE TABLE wms_agv_log (
    id          BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键',
    agv_id      BIGINT       DEFAULT NULL COMMENT 'AGV的ID',
    task_id     BIGINT       DEFAULT NULL COMMENT '关联任务ID',
    log_type    VARCHAR(20)  NOT NULL COMMENT '日志类型：状态变更/告警/故障/充电',
    content     VARCHAR(500) NOT NULL COMMENT '日志内容',
    create_time DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    PRIMARY KEY (id),
    KEY idx_agv_id (agv_id),
    KEY idx_task_id (task_id)
) ENGINE = InnoDB COMMENT = 'AGV运行日志表';

-- ============================================================
-- v1.1：双通道仓库布局 + 八台 AGV + 六角色菜单矩阵
-- 网格约定：x=列(0..7)  y=行(0..7)
--   x ∈ {0,7}      纵向主通道（双通道），贯通 y=0..7
--   y ∈ {0,1,3,6}  横向通道：y=0 月台行 / y=1 待命区 / y=3,y=6 作业横通道
--   其余格          货架行 y ∈ {2,4,5,7}，x ∈ {1..6}，共 24 个存储库位
-- ============================================================

-- 设备运维员角色
INSERT INTO sys_role (id, role_code, role_name, description) VALUES
(5, 'MAINTENANCE', '设备运维员', '负责 AGV 设备监控、异常注入与处理');

-- 设备监控目录 + 四个子页面（v1.1 补齐 perms，前端才能做按钮级权限）
INSERT INTO sys_menu (id, parent_id, menu_name, menu_type, path, icon, perms, sort) VALUES
(19, 0,  '设备监控',     'M', '/agv',        'Monitor',     NULL,                 11),
(20, 19, 'AGV 设备档案', 'C', '/agv/device', 'Van',         'agv:device:list',   1),
(21, 19, '仓库地图',     'C', '/agv/map',     'MapLocation', 'agv:map:view',      2),
(22, 19, '运行监控',     'C', '/agv/monitor', 'DataLine',    'agv:monitor:view',  3),
(23, 19, '搬运任务',     'C', '/agv/task',    'List',        'agv:task:list',     4),
(24, 19, '待分配队列',   'C', '/agv/queue',   'Sort',        'agv:queue:list',    5);

-- 八台 AGV：停放在双通道待命位，坐标与网格对齐
INSERT INTO wms_agv_device (agv_code, agv_name, max_load, speed, battery, status, enabled, pos_x, pos_y, home_x, home_y, remark) VALUES
('AGV-01', '搬运一号', 500.00, 1.00, 100, 0, 1, 0, 1, 0, 1, '西通道待命位'),
('AGV-02', '搬运二号', 500.00, 1.00, 90,  0, 1, 0, 2, 0, 2, '西通道待命位'),
('AGV-03', '搬运三号', 800.00, 0.80, 85,  0, 1, 7, 1, 7, 1, '东通道待命位·低速车'),
('AGV-04', '搬运四号', 800.00, 1.00, 100, 0, 1, 7, 2, 7, 2, '东通道待命位'),
('AGV-05', '搬运五号', 600.00, 1.00, 95,  0, 1, 0, 6, 0, 6, '西通道待命位'),
('AGV-06', '搬运六号', 600.00, 1.00, 100, 0, 1, 0, 4, 0, 4, '西通道待命位'),
('AGV-07', '搬运七号', 600.00, 1.00, 100, 0, 1, 7, 3, 7, 3, '东通道待命位'),
('AGV-08', '搬运八号', 600.00, 0.80, 100, 0, 1, 7, 6, 7, 6, '东通道待命位·低速车');

-- 四个虚拟月台：南侧一对（西收货 (0,0) / 东发货 (7,0)）+ 北侧一对（西收货 (0,8) / 东发货 (7,8)）
-- 北侧一对用于阶段 9.6 多车吞吐对照：48 单按 4 个门分流，避免全挤在单一门口
INSERT INTO wms_location (area_id, location_code, capacity, goods_type, status, remark, pos_x, pos_y) VALUES
(1, 'A01-DOCK',     NULL, 'AGV虚拟月台', 0, 'AGV 装卸货月台（西南，收货）', 0, 0),
(1, 'A01-DOCK-OUT', NULL, 'AGV虚拟月台', 0, 'AGV 装卸货月台（东南，发货）', 7, 0),
(1, 'A01-DOCK-N',     NULL, 'AGV虚拟月台', 0, 'AGV 装卸货月台（西北，收货）', 0, 8),
(1, 'A01-DOCK-NOUT',  NULL, 'AGV虚拟月台', 0, 'AGV 装卸货月台（东北，发货）', 7, 8);

-- 24 个存储库位：编号规则 A02-{行号y}-{列号x}，与 BasLocationController.parsePosFromCode 一致
INSERT INTO wms_location (area_id, location_code, capacity, goods_type, status, remark, pos_x, pos_y) VALUES
(2, 'A02-02-01', 1000, '通用',     0, '货架行A-01', 1, 2),
(2, 'A02-02-02', 1000, '通用',     0, '货架行A-02', 2, 2),
(2, 'A02-02-03',  800, '电子元件', 0, '货架行A-03', 3, 2),
(2, 'A02-02-04',  800, '电子元件', 0, '货架行A-04', 4, 2),
(2, 'A02-02-05',  500, '原料',     0, '货架行A-05', 5, 2),
(2, 'A02-02-06',  500, '原料',     0, '货架行A-06', 6, 2),
(2, 'A02-04-01', 1000, '通用',     0, '货架行B-01', 1, 4),
(2, 'A02-04-02', 1000, '通用',     0, '货架行B-02', 2, 4),
(2, 'A02-04-03',  800, '电子元件', 0, '货架行B-03', 3, 4),
(2, 'A02-04-04',  800, '电子元件', 0, '货架行B-04', 4, 4),
(2, 'A02-04-05',  500, '原料',     0, '货架行B-05', 5, 4),
(2, 'A02-04-06',  500, '原料',     0, '货架行B-06', 6, 4),
(2, 'A02-05-01',  600, '半成品',   0, '货架行C-01', 1, 5),
(2, 'A02-05-02',  600, '半成品',   0, '货架行C-02', 2, 5),
(2, 'A02-05-03',  600, '半成品',   0, '货架行C-03', 3, 5),
(2, 'A02-05-04',  400, '成品',     0, '货架行C-04', 4, 5),
(2, 'A02-05-05',  400, '成品',     0, '货架行C-05', 5, 5),
(2, 'A02-05-06',  400, '成品',     0, '货架行C-06', 6, 5),
(2, 'A02-07-01',  300, '成品',     0, '货架行D-01', 1, 7),
(2, 'A02-07-02',  300, '成品',     0, '货架行D-02', 2, 7),
(2, 'A02-07-03',  300, '成品',     0, '货架行D-03', 3, 7),
(2, 'A02-07-04',  300, '成品',     0, '货架行D-04', 4, 7),
(2, 'A02-07-05',  300, '成品',     0, '货架行D-05', 5, 7),
(2, 'A02-07-06',  300, '成品',     0, '货架行D-06', 6, 7);

-- ============================================================
-- v1.1：六角色菜单授权矩阵
-- 菜单ID：1 数据看板 / 2 基础资料 / 3 仓库 / 4 物料 / 5 供应商 / 6 客户
--         7 采购入库 / 8 销售出库 / 9 库存 / 10 条码 / 11 盘点 / 12 单据 / 13 操作日志
--         14 系统管理 / 15 用户 / 16 角色 / 17 菜单 / 18 库区库位
--         19 设备监控(目录) / 20 设备档案 / 21 仓库地图 / 22 运行监控
--         23 搬运任务 / 24 待分配队列
-- ============================================================
-- 管理员：全部菜单
INSERT INTO sys_role_menu (role_id, menu_id) SELECT 1, id FROM sys_menu;
-- 仓管员：基础资料 + 全部单据 + 库存 + 日志 + 地图/监控
INSERT INTO sys_role_menu (role_id, menu_id) VALUES
(2, 1),(2, 2),(2, 3),(2, 18),(2, 4),(2, 5),(2, 6),
(2, 7),(2, 8),(2, 9),(2, 10),(2, 11),(2, 12),(2, 13),
(2, 19),(2, 21),(2, 22);
-- 普通操作员：仅出入库 + 库存 + 条码
INSERT INTO sys_role_menu (role_id, menu_id) VALUES
(3, 7),(3, 8),(3, 9),(3, 10);
-- 访客：数据看板 + 仓库地图 + 运行监控（只读）
INSERT INTO sys_role_menu (role_id, menu_id) VALUES
(4, 1),(4, 19),(4, 21),(4, 22);
-- 设备运维员：设备档案 + 地图 + 监控 + 数据看板
INSERT INTO sys_role_menu (role_id, menu_id) VALUES
(5, 1),(5, 19),(5, 20),(5, 21),(5, 22);
-- 调度员：搬运任务 + 待分配队列 + 地图 + 监控
INSERT INTO sys_role_menu (role_id, menu_id) VALUES
(6, 19),(6, 21),(6, 22),(6, 23),(6, 24);

-- ============================================================
-- v1.1：演示账号（六个角色各一个，口令统一 123456）
-- ============================================================
INSERT INTO sys_user (id, username, password, nickname, real_name, dept, phone, status) VALUES
(2, 'manager',    '$2b$12$MOW0do4DqzK3Q0pftJr0qubHaLMDMV46rXuq9Y2SYYO6gNHMw//h.', '仓管员',     '王仓管', '仓储部',   '13800000002', 1),
(3, 'operator',   '$2b$12$MOW0do4DqzK3Q0pftJr0qubHaLMDMV46rXuq9Y2SYYO6gNHMw//h.', '普通操作员', '李操作', '仓储部',   '13800000003', 1),
(4, 'guest',      '$2b$12$MOW0do4DqzK3Q0pftJr0qubHaLMDMV46rXuq9Y2SYYO6gNHMw//h.', '访客',       '陈访客', '外部',     '13800000004', 1),
(5, 'maintainer', '$2b$12$MOW0do4DqzK3Q0pftJr0qubHaLMDMV46rXuq9Y2SYYO6gNHMw//h.', '设备运维员', '刘运维', '设备部',   '13800000005', 1),
(6, 'dispatcher', '$2b$12$MOW0do4DqzK3Q0pftJr0qubHaLMDMV46rXuq9Y2SYYO6gNHMw//h.', '调度员',     '孙调度', '调度中心', '13800000006', 1);

INSERT INTO sys_user_role (user_id, role_id) VALUES
(2, 2),(3, 3),(4, 4),(5, 5),(6, 6);
