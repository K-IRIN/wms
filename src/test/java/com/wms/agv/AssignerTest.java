package com.wms.agv;

import com.wms.service.agv.AgvAssigner;
import com.wms.service.agv.AgvGridView;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 阶段 9.6b：BFS 真实距离 + 匈牙利批量匹配。
 */
class AssignerTest {

    private AgvGridView grid(int maxX, int maxY, Set<String> blocked) {
        return AgvGridView.of(maxX, maxY, Set.of(), blocked);
    }

    @Test
    void distanceCountsRealStepsAroundObstacle() {
        // (0,0) → (2,0) 直线被 (1,0) 挡住，必须绕行 4 步
        AgvGridView g = grid(4, 4, Set.of("1,0"));
        assertEquals(4, AgvAssigner.distance(g, 0, 0, 2, 0));
        assertEquals(2, AgvAssigner.distance(g, 0, 0, 0, 2));
    }

    @Test
    void hungarianMinimizesTotalCost() {
        // 贪心会把 task0 配给 agv0（1），task1 只剩 agv1（100）；最优是交叉配对（2+2）
        int[][] cost = {
                {1, 2},
                {2, 100},
        };
        int[] match = AgvAssigner.solve(cost);
        assertEquals(1, match[0]);
        assertEquals(0, match[1]);
    }

    @Test
    void assignReturnsMinusOneWhenMoreTasksThanVehicles() {
        AgvGridView g = grid(6, 6, Set.of());
        List<int[]> starts = List.of(new int[]{0, 0});
        List<int[]> targets = List.of(new int[]{3, 0}, new int[]{0, 3});
        int[] match = AgvAssigner.assign(g, starts, targets);
        assertEquals(2, match.length);
        long assigned = java.util.Arrays.stream(match).filter(v -> v >= 0).count();
        assertEquals(1, assigned);
    }

    @Test
    void assignPrefersNearVehicle() {
        AgvGridView g = grid(8, 8, Set.of());
        List<int[]> starts = List.of(new int[]{0, 0}, new int[]{7, 7});
        List<int[]> targets = List.of(new int[]{7, 6});
        int[] match = AgvAssigner.assign(g, starts, targets);
        assertEquals(1, match[0]);
        assertTrue(AgvAssigner.distance(g, 7, 7, 7, 6) < AgvAssigner.distance(g, 0, 0, 7, 6));
    }
}
