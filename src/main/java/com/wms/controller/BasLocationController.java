package com.wms.controller;

import com.wms.annotation.OperationLog;
import com.wms.annotation.RequireRole;
import com.wms.common.BizException;
import com.wms.common.Result;
import com.wms.entity.WmsArea;
import com.wms.entity.WmsInventory;
import com.wms.entity.WmsLocation;
import com.wms.entity.WmsMaterial;
import com.wms.entity.WmsWarehouse;
import com.wms.service.WmsAreaService;
import com.wms.service.WmsInventoryService;
import com.wms.service.WmsLocationService;
import com.wms.service.WmsMaterialService;
import com.wms.service.WmsWarehouseService;
import com.wms.vo.LocationTreeVO;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import com.wms.dto.request.*;

/**
 * 库区库位管理：仓库→库区→库位 三级树形结构维护
 */
@Tag(name = "库区库位管理")
@RestController
@RequestMapping("/base/location")
@RequiredArgsConstructor
public class BasLocationController {

    private final WmsWarehouseService warehouseService;
    private final WmsAreaService areaService;
    private final WmsLocationService locationService;
    private final WmsInventoryService inventoryService;
    private final WmsMaterialService materialService;

    @Operation(summary = "库区库位树（仓库→库区→库位，库位节点带库存摘要）")
    @GetMapping("/tree")
    public Result<List<LocationTreeVO>> tree() {
        List<WmsWarehouse> warehouses = warehouseService.lambdaQuery().orderByAsc(WmsWarehouse::getId).list();
        List<WmsArea> areas = areaService.lambdaQuery().orderByAsc(WmsArea::getId).list();
        List<WmsLocation> locations = locationService.lambdaQuery().orderByAsc(WmsLocation::getId).list();
        // 一次性把全部库存拉出来按库位分组，用于库位节点的库存摘要（种类数、总数量、是否有冻结）
        List<WmsInventory> allInventory = inventoryService.list();

        Map<Long, List<WmsArea>> areaMap = areas.stream().collect(Collectors.groupingBy(WmsArea::getWarehouseId));
        Map<Long, List<WmsLocation>> locMap = locations.stream().collect(Collectors.groupingBy(WmsLocation::getAreaId));
        Map<Long, List<WmsInventory>> invByLoc = allInventory.stream()
                .collect(Collectors.groupingBy(WmsInventory::getLocationId));

        List<LocationTreeVO> tree = warehouses.stream().map(w -> {
            LocationTreeVO wNode = new LocationTreeVO();
            wNode.setId(w.getId());
            wNode.setNodeType("warehouse");
            wNode.setLabel(w.getWarehouseName());
            wNode.setCode(w.getWarehouseCode());
            wNode.setStatus(w.getStatus());
            for (WmsArea a : areaMap.getOrDefault(w.getId(), List.of())) {
                LocationTreeVO aNode = new LocationTreeVO();
                aNode.setId(a.getId());
                aNode.setNodeType("area");
                aNode.setLabel(a.getAreaName());
                aNode.setCode(a.getAreaCode());
                aNode.setStatus(a.getStatus());
                aNode.setWarehouseId(a.getWarehouseId());
                for (WmsLocation l : locMap.getOrDefault(a.getId(), List.of())) {
                    LocationTreeVO lNode = new LocationTreeVO();
                    lNode.setId(l.getId());
                    lNode.setNodeType("location");
                    lNode.setLabel(l.getLocationCode());
                    lNode.setCode(l.getLocationCode());
                    lNode.setStatus(l.getStatus());
                    lNode.setAreaId(l.getAreaId());
                    lNode.setCapacity(l.getCapacity());
                    lNode.setGoodsType(l.getGoodsType());
                    lNode.setRemark(l.getRemark());
                    // 库存摘要：物料种类数 / 总数量 / 是否有冻结
                    List<WmsInventory> invs = invByLoc.getOrDefault(l.getId(), List.of());
                    lNode.setStockSkuCount(invs.stream().map(WmsInventory::getMaterialId).distinct().toList().size());
                    lNode.setStockTotalQty(invs.stream().mapToInt(WmsInventory::getQuantity).sum());
                    lNode.setHasFrozen(invs.stream().anyMatch(i -> i.getFrozenQty() != null && i.getFrozenQty() > 0));
                    aNode.getChildren().add(lNode);
                }
                wNode.getChildren().add(aNode);
            }
            return wNode;
        }).collect(Collectors.toList());
        return Result.ok(tree);
    }

    @Operation(summary = "库位全量列表（AGV 仓库地图用，含 pos_x/pos_y 坐标）")
    @GetMapping("/all")
    public Result<List<WmsLocation>> all() {
        return Result.ok(locationService.lambdaQuery().orderByAsc(WmsLocation::getId).list());
    }

    @Operation(summary = "库位库存明细（库位信息 + 该库位所有物料库存 + 合计）")
    @GetMapping("/{id}/stock")
    public Result<Map<String, Object>> stock(@PathVariable Long id) {
        WmsLocation loc = locationService.getById(id);
        if (loc == null) {
            throw new BizException("库位不存在");
        }
        WmsArea area = areaService.getById(loc.getAreaId());
        String warehouseName = "";
        String areaName = area == null ? "" : area.getAreaName();
        if (area != null) {
            WmsWarehouse w = warehouseService.getById(area.getWarehouseId());
            warehouseName = w == null ? "" : w.getWarehouseName();
        }
        // 该库位所有库存记录
        List<WmsInventory> invs = inventoryService.lambdaQuery()
                .eq(WmsInventory::getLocationId, id)
                .orderByDesc(WmsInventory::getUpdateTime)
                .list();
        // 批量拿物料信息
        List<Long> materialIds = invs.stream().map(WmsInventory::getMaterialId).distinct().toList();
        Map<Long, WmsMaterial> materialMap = materialIds.isEmpty()
                ? Map.of()
                : materialService.listByIds(materialIds).stream()
                        .collect(Collectors.toMap(WmsMaterial::getId, m -> m));

        List<Map<String, Object>> items = new ArrayList<>();
        int totalQty = 0;
        int totalFrozen = 0;
        for (WmsInventory inv : invs) {
            WmsMaterial m = materialMap.get(inv.getMaterialId());
            Map<String, Object> row = new HashMap<>();
            row.put("inventoryId", inv.getId());
            row.put("materialId", inv.getMaterialId());
            row.put("materialCode", m == null ? "" : m.getMaterialCode());
            row.put("materialName", m == null ? "(已删除)" : m.getMaterialName());
            row.put("spec", m == null ? "" : m.getSpec());
            row.put("unit", m == null ? "" : m.getUnit());
            row.put("quantity", inv.getQuantity());
            int frozen = inv.getFrozenQty() == null ? 0 : inv.getFrozenQty();
            row.put("frozenQty", frozen);
            row.put("availableQty", inv.getQuantity() - frozen);
            row.put("createTime", inv.getCreateTime());
            row.put("updateTime", inv.getUpdateTime());
            items.add(row);
            totalQty += inv.getQuantity();
            totalFrozen += frozen;
        }
        Map<String, Object> result = new HashMap<>();
        result.put("locationId", loc.getId());
        result.put("locationCode", loc.getLocationCode());
        result.put("capacity", loc.getCapacity());
        result.put("goodsType", loc.getGoodsType());
        result.put("status", loc.getStatus());
        result.put("areaName", areaName);
        result.put("warehouseName", warehouseName);
        result.put("items", items);
        result.put("totalQty", totalQty);
        result.put("totalFrozen", totalFrozen);
        result.put("totalAvailable", totalQty - totalFrozen);
        result.put("skuCount", items.size());
        return Result.ok(result);
    }

    // ==================== 库区 ====================

    @Operation(summary = "新增库区")
    @OperationLog("新增库区")
    @RequireRole({"ADMIN", "MANAGER"})
    @PostMapping("/area/add")
    public Result<Void> addArea(@RequestBody AreaDTO req) {
        WmsArea entity = new WmsArea();
        cn.hutool.core.bean.BeanUtil.copyProperties(req, entity);
        if (entity.getWarehouseId() == null) {
            throw new BizException("请选择所属仓库");
        }
        long count = areaService.lambdaQuery()
                .eq(WmsArea::getWarehouseId, entity.getWarehouseId())
                .eq(WmsArea::getAreaCode, entity.getAreaCode())
                .count();
        if (count > 0) {
            throw new BizException("该仓库下库区编号已存在：" + entity.getAreaCode());
        }
        entity.setId(null);
        if (entity.getStatus() == null) {
            entity.setStatus(1);
        }
        areaService.save(entity);
        return Result.ok();
    }

    @Operation(summary = "编辑库区")
    @OperationLog("编辑库区")
    @RequireRole({"ADMIN", "MANAGER"})
    @PutMapping("/area/update")
    public Result<Void> updateArea(@RequestBody AreaDTO req) {
        WmsArea entity = new WmsArea();
        cn.hutool.core.bean.BeanUtil.copyProperties(req, entity);
        if (entity.getId() == null) {
            throw new BizException("缺少库区ID");
        }
        areaService.updateById(entity);
        return Result.ok();
    }

    @Operation(summary = "删除库区")
    @OperationLog("删除库区")
    @RequireRole({"ADMIN", "MANAGER"})
    @DeleteMapping("/area/{id}")
    public Result<Void> deleteArea(@PathVariable Long id) {
        long count = locationService.lambdaQuery().eq(WmsLocation::getAreaId, id).count();
        if (count > 0) {
            throw new BizException("该库区下还有 " + count + " 个库位，请先删除库位");
        }
        areaService.removeById(id);
        return Result.ok();
    }

    // ==================== 库位 ====================

    @Operation(summary = "新增库位")
    @OperationLog("新增库位")
    @RequireRole({"ADMIN", "MANAGER"})
    @PostMapping("/add")
    public Result<Void> addLocation(@RequestBody LocationDTO req) {
        WmsLocation entity = new WmsLocation();
        cn.hutool.core.bean.BeanUtil.copyProperties(req, entity);
        if (entity.getAreaId() == null) {
            throw new BizException("请选择所属库区");
        }
        long count = locationService.lambdaQuery()
                .eq(WmsLocation::getAreaId, entity.getAreaId())
                .eq(WmsLocation::getLocationCode, entity.getLocationCode())
                .count();
        if (count > 0) {
            throw new BizException("该库区下库位编号已存在：" + entity.getLocationCode());
        }
        entity.setId(null);
        if (entity.getStatus() == null) {
            entity.setStatus(0);
        }
        parsePosFromCode(entity);
        locationService.save(entity);
        return Result.ok();
    }

    @Operation(summary = "编辑库位")
    @OperationLog("编辑库位")
    @RequireRole({"ADMIN", "MANAGER"})
    @PutMapping("/update")
    public Result<Void> updateLocation(@RequestBody LocationDTO req) {
        WmsLocation entity = new WmsLocation();
        cn.hutool.core.bean.BeanUtil.copyProperties(req, entity);
        if (entity.getId() == null) {
            throw new BizException("缺少库位ID");
        }
        parsePosFromCode(entity);
        locationService.updateById(entity);
        return Result.ok();
    }

    /**
     * 解析库位地图坐标：<b>手工坐标优先，缺失时才按编号回推</b>。
     *
     * <p>编号规则：{@code A02-01-03} → pos_y=01、pos_x=03（第 2 段为行号 y，第 3 段为列号 x）。
     *
     * <p>改造原因：原实现无条件用编号覆盖坐标，管理员手工把库位挪到 (5,3) 后一保存就被打回原位，
     * 重启后也回退，无法做库位重排。本实现只在手工坐标缺失的那一维上按编号补齐，
     * 保证"人工摆放优先、编号兜底"。
     */
    private void parsePosFromCode(WmsLocation location) {
        // 手工坐标已完整给出 → 直接尊重人工摆放，不再按编号覆盖
        if (location.getPosX() != null && location.getPosY() != null) {
            return;
        }
        if (location.getLocationCode() == null) {
            return;
        }
        try {
            String[] parts = location.getLocationCode().split("-");
            if (parts.length >= 3) {
                if (location.getPosY() == null) {
                    location.setPosY(Integer.parseInt(parts[1].trim()));
                }
                if (location.getPosX() == null) {
                    location.setPosX(Integer.parseInt(parts[2].trim()));
                }
            }
        } catch (NumberFormatException ignored) {
            // 编号不符合规则时坐标留空，AGV 调度会将其视为月台位置
        }
    }

    @Operation(summary = "删除库位")
    @OperationLog("删除库位")
    @RequireRole({"ADMIN", "MANAGER"})
    @DeleteMapping("/{id}")
    public Result<Void> deleteLocation(@PathVariable Long id) {
        locationService.removeById(id);
        return Result.ok();
    }
}
