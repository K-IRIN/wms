package com.wms.agv;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.wms.service.agv.AgvGridView;
import com.wms.service.agv.AgvLayout;
import com.wms.service.agv.AgvPathPlanner;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * M2：布局 v2 下的寻路行为（任意两格可达、环方向、出入口约束）。
 */
class PlannerV2Test {

    private AgvLayout layout;
    private AgvGridView grid;

    @BeforeEach
    void setUp() {
        layout = new AgvLayout("v2", new ObjectMapper());
        layout.load();
        grid = AgvGridView.of(layout.maxX(), layout.maxY(), Set.of(), Set.of());
    }

    @Test
    void allRackAndDockPairsAreReachable() {
        for (int x = 1; x <= layout.maxX() - 1; x++) {
            for (int y = 1; y <= layout.maxY() - 1; y++) {
                String kind = layout.kind(x, y);
                if (!"rack".equals(kind) && !"dock".equals(kind) && !"dock_wait".equals(kind)) {
                    continue;
                }
                List<int[]> path = AgvPathPlanner.findPath(grid, layout, 0, 0, x, y);
                assertNotNull(path, "v2 任意货位/月台必须可达：" + x + "," + y + " (" + kind + ")");
                assertFalse(path.isEmpty());
            }
        }
    }

    @Test
    void ringStepIsClockwiseOnly() {
        // 北环向西一步不允许：必须绕整圈或走内部通道
        List<int[]> path = AgvPathPlanner.findPath(grid, layout, 5, 0, 4, 0);
        assertNotNull(path);
        assertTrue(path.size() > 1, "环上不允许直接向西，路径长度应大于 1");
        // 顺时针一步允许
        List<int[]> east = AgvPathPlanner.findPath(grid, layout, 5, 0, 6, 0);
        assertNotNull(east);
        assertEquals(1, east.size());
    }

    @Test
    void ringCanOnlyLeaveAtGates() {
        // (1,0) 相邻格 (1,1) 是月台，不是出入口 → 不允许直接离开环
        assertFalse(layout.allow(1, 0, 1, 1), "非出入口不允许下环");
        // 巷道口 (2,0) → (2,1) 是出入口
        assertTrue(layout.allow(2, 0, 2, 1), "巷道口应允许换道");
    }
}
