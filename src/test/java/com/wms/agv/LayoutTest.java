package com.wms.agv;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.wms.service.agv.AgvLayout;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * M2 布局断言 A1–A6（与 tools/gen_layout.py 同源，验证运行时拓扑与生成器一致）。
 */
class LayoutTest {

    private AgvLayout layout;

    @BeforeEach
    void setUp() {
        layout = new AgvLayout("v2", new ObjectMapper());
        layout.load();
    }

    private List<int[]> neighbours(int x, int y) {
        List<int[]> out = new ArrayList<>();
        int[][] dirs = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};
        for (int[] d : dirs) {
            int nx = x + d[0];
            int ny = y + d[1];
            if (layout.allow(x, y, nx, ny)) {
                out.add(new int[]{nx, ny});
            }
        }
        return out;
    }

    private int undirectedDegree(int x, int y) {
        int n = 0;
        int[][] dirs = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};
        for (int[] d : dirs) {
            int nx = x + d[0];
            int ny = y + d[1];
            if (layout.allow(x, y, nx, ny) || layout.allow(nx, ny, x, y)) {
                n++;
            }
        }
        return n;
    }

    @Test
    void a1_everyCellReachableFromEveryDock() {
        List<int[]> docks = new ArrayList<>();
        for (int x = 0; x <= layout.maxX(); x++) {
            for (int y = 0; y <= layout.maxY(); y++) {
                if (layout.isDock(x, y)) {
                    docks.add(new int[]{x, y});
                }
            }
        }
        assertFalse(docks.isEmpty(), "布局必须包含月台");
        for (int[] d : docks) {
            Set<String> seen = new HashSet<>();
            ArrayDeque<int[]> q = new ArrayDeque<>();
            q.add(d);
            seen.add(d[0] + "," + d[1]);
            while (!q.isEmpty()) {
                int[] cur = q.poll();
                for (int[] n : neighbours(cur[0], cur[1])) {
                    String k = n[0] + "," + n[1];
                    if (seen.add(k)) {
                        q.add(n);
                    }
                }
            }
            assertEquals((layout.maxX() + 1) * (layout.maxY() + 1), seen.size(),
                    "A1：从月台 " + d[0] + "," + d[1] + " 出发应可达全部格子");
        }
    }

    @Test
    void a2_noDeadEndExceptParkingAndCharger() {
        for (int x = 0; x <= layout.maxX(); x++) {
            for (int y = 0; y <= layout.maxY(); y++) {
                String kind = layout.kind(x, y);
                if ("parking".equals(kind) || "charger".equals(kind)) {
                    continue;
                }
                assertTrue(undirectedDegree(x, y) >= 2,
                        "A2：(" + x + "," + y + ") 类型 " + kind + " 度=" + undirectedDegree(x, y));
            }
        }
    }

    @Test
    void a3_aisleMouthHasNonRingBuffer() {
        for (int x : new int[]{2, 5, 8, 11, 14}) {
            assertNotEquals("ring", layout.kind(x, 1), "A3：巷道口必须在环外（缓冲区）");
            assertTrue(layout.allow(x, 0, x, 1), "A3：巷道口必须与北环连通");
            assertTrue(layout.allow(x, 1, x, 0), "A3：巷道口必须能回到北环");
        }
    }

    @Test
    void a4_everyDockHasWaitingCell() {
        int docks = 0;
        for (int x = 0; x <= layout.maxX(); x++) {
            for (int y = 0; y <= layout.maxY(); y++) {
                if (!layout.isDock(x, y)) {
                    continue;
                }
                docks++;
                int[] wait = layout.waitOfDock(x, y);
                assertNotNull(wait, "A4：月台 (" + x + "," + y + ") 缺等待位");
                assertEquals("dock_wait", layout.kind(wait[0], wait[1]));
            }
        }
        assertEquals(8, docks, "布局 v2 应有 8 个月台");
    }

    @Test
    void a5_ringIsClockwiseOnly() {
        int ring = 0;
        for (int x = 0; x <= layout.maxX(); x++) {
            for (int y = 0; y <= layout.maxY(); y++) {
                if (!"ring".equals(layout.kind(x, y))) {
                    continue;
                }
                ring++;
                int[] fwd;
                if (y == 0 && x < layout.maxX()) {
                    fwd = new int[]{x + 1, 0};
                } else if (x == layout.maxX() && y < 10) {
                    fwd = new int[]{x, y + 1};
                } else if (y == 10 && x > 0) {
                    fwd = new int[]{x - 1, 10};
                } else if (x == 0) {
                    fwd = new int[]{0, y - 1};
                } else {
                    fwd = new int[]{x + 1, 0};
                }
                assertTrue(layout.allow(x, y, fwd[0], fwd[1]),
                        "A5：环格 (" + x + "," + y + ") 必须能顺时针前进");
            }
        }
        assertEquals(54, ring, "外环应为 54 格");
    }

    @Test
    void a6_densityWithinBudget() {
        int total = (layout.maxX() + 1) * (layout.maxY() + 1);
        assertEquals(234, total, "18x13=234 格");
        int fixed = 0;
        for (int x = 0; x <= layout.maxX(); x++) {
            for (int y = 0; y <= layout.maxY(); y++) {
                String k = layout.kind(x, y);
                if ("rack".equals(k) || "dock".equals(k) || "parking".equals(k) || "charger".equals(k)) {
                    fixed++;
                }
            }
        }
        int drivable = total - fixed;
        double density = 24.0 / drivable;
        assertTrue(density <= 0.30, "A6：24 车密度应 ≤30%，实际 " + Math.round(density * 1000) / 10.0 + "%");
    }
}
