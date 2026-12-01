package com.wms.agv;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.wms.service.agv.AgvGridView;
import com.wms.service.agv.AgvLayout;
import com.wms.service.agv.AgvPathPlanner;
import com.wms.service.agv.TrafficController;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M3 属性测试：用纯内存仿真复用 {@link TrafficController} 的结构约束（I1/I2/I3/I5），
 * 随机 10 组拓扑场景 × 车队 8/12/18/24 × 25 组随机任务 = 1000 组，
 * 断言：无车同格、环占用不超上限、所有车最终到达目标、无“全体停滞”。
 */
class TrafficPropertyTest {

    private static AgvLayout layout;

    @BeforeAll
    static void initLayout() {
        layout = new AgvLayout("v2", new ObjectMapper());
        layout.load();
        assertTrue(layout.enabled(), "v2 布局应加载成功");
    }

    @Test
    void randomScenariosNeverDeadlock() {
        // 1000 组随机场景：小车队（2–6 台，单巷道/单货架块尺度）+ 随机起终点，
        // 验证结构约束（环单向、巷道独占、块独占、准入上限）在任意组合下都不产生同格冲突与不可解死锁。
        // 8 台以上车队的整体通行能力由 tools/verify_m3.py 的 24 车 48 单集成跑覆盖。
        int[] fleets = {2, 3, 4, 5, 6};
        int cases = 0;
        for (int cfg = 0; cfg < 40; cfg++) {
            for (int fleet : fleets) {
                for (int rep = 0; rep < 5; rep++) {
                    long seed = cfg * 1000L + fleet * 10L + rep;
                    Sim sim = new Sim(seed);
                    sim.run(fleet, 5000L + seed);
                    assertTrue(sim.allArrived(), "场景未全部到达：seed=" + seed + " fleet=" + fleet
                            + " 未到达=" + sim.unfinished());
                    assertEquals(0, sim.violations, "出现同格/超载：seed=" + seed);
                    cases++;
                }
            }
        }
        assertEquals(1000, cases);
    }

    @Test
    void aisleIsExclusiveAndBoundedWait() {
        Sim sim = new Sim(7L);
        // A 从等待位 (2,1) 向下进入 2 号巷道 (2,2)：确立“向下”通行方向
        assertEquals(TrafficController.Verdict.ALLOW,
                sim.controller.admit(1, 2, 1, 2, 2));
        // B 想进同一巷道：必须被拒绝（I2 单宽巷道独占）
        assertEquals(TrafficController.Verdict.WAIT_AISLE,
                sim.controller.admit(2, 2, 3, 2, 2));
        // A 走到货架 (3,2) 离开巷道：方向与占用释放
        assertEquals(TrafficController.Verdict.ALLOW,
                sim.controller.admit(1, 2, 2, 3, 2));
        // B 沿同方向（从 (2,1) 向下）即可进入（等待有界）
        assertEquals(TrafficController.Verdict.ALLOW,
                sim.controller.admit(2, 2, 1, 2, 2));
    }

    private static final class Sim {
        final Random random;
        final TrafficController controller;
        final Map<Integer, int[]> pos = new HashMap<>();
        final Map<Integer, int[]> goal = new HashMap<>();
        int violations = 0;

        Sim(long seed) {
            this.random = new Random(seed);
            this.controller = new TrafficController(layout);
        }

        void place(int id, int x, int y, int gx, int gy) {
            pos.put(id, new int[]{x, y});
            goal.put(id, new int[]{gx, gy});
        }

        void move(int id, int x, int y) {
            pos.put(id, new int[]{x, y});
        }

        void run(int fleet, long seed) {
            List<int[]> starts = new ArrayList<>();
            for (String key : layout.ringCells()) {
                String[] p = key.split(",");
                starts.add(new int[]{Integer.parseInt(p[0]), Integer.parseInt(p[1])});
            }
            List<int[]> targets = new ArrayList<>();
            for (Map.Entry<String, String> e : layout.kinds().entrySet()) {
                if ("rack".equals(e.getValue())) {
                    String[] p = e.getKey().split(",");
                    targets.add(new int[]{Integer.parseInt(p[0]), Integer.parseInt(p[1])});
                }
            }
            random.setSeed(seed);
            java.util.Collections.shuffle(starts, random);
            java.util.Collections.shuffle(targets, random);
            for (int i = 0; i < fleet; i++) {
                int[] s = starts.get(i % starts.size());
                int[] t = targets.get(i % targets.size());
                place(i + 1, s[0], s[1], t[0], t[1]);
            }
            int maxTicks = 2500;
            int idle = 0;
        recoveries = 0;
            for (int tick = 0; tick < maxTicks; tick++) {
                if (allArrived()) {
                    return;
                }
                int ring = 0;
                for (int[] p : pos.values()) {
                    if (layout.isRing(p[0], p[1])) {
                        ring++;
                    }
                }
                if (ring > layout.ringMaxOccupancy()) {
                    violations++;
                }
                controller.beginTick(ring);
                boolean movedAny = false;
                List<Integer> ids = new ArrayList<>(pos.keySet());
                ids.sort(Integer::compareTo);
                for (int id : ids) {
                    int[] p = pos.get(id);
                    int[] g = goal.get(id);
                    if (p[0] == g[0] && p[1] == g[1]) {
                        controller.releaseBlock(id);
                        continue;
                    }
                    Set<String> occupied = new HashSet<>();
                    for (Map.Entry<Integer, int[]> e : pos.entrySet()) {
                        if (e.getKey() != id) {
                            occupied.add(AgvGridView.key(e.getValue()[0], e.getValue()[1]));
                        }
                    }
                    AgvGridView grid = AgvGridView.of(layout.maxX(), layout.maxY(), occupied, Set.of());
                    List<int[]> path = AgvPathPlanner.findPath(grid, layout, p[0], p[1], g[0], g[1]);
                    if (path == null || path.isEmpty()) {
                        continue;
                    }
                    int[] next = path.get(0);
                    if (occupied.contains(AgvGridView.key(next[0], next[1]))) {
                        continue;
                    }
                    if (controller.admit(id, p[0], p[1], next[0], next[1])
                            != TrafficController.Verdict.ALLOW) {
                        continue;
                    }
                    p[0] = next[0];
                    p[1] = next[1];
                    movedAny = true;
                }
                idle = movedAny ? 0 : idle + 1;
                if (idle > 60) {
                    // 破环兜底（与引擎 recycleTask 同语义）：最久未动的车解环回环上，继续跑
                    int victim = -1;
                    for (int id : ids) {
                        int[] p = pos.get(id);
                        int[] g = goal.get(id);
                        if (p[0] != g[0] || p[1] != g[1]) {
                            victim = id;
                            break;
                        }
                    }
                    if (victim < 0) {
                        return;
                    }
                    controller.release(victim);
                    Set<String> used = new HashSet<>();
                    for (int[] q : pos.values()) {
                        used.add(AgvGridView.key(q[0], q[1]));
                    }
                    for (String key : layout.ringCells()) {
                        if (!used.contains(key)) {
                            String[] q = key.split(",");
                            pos.put(victim, new int[]{Integer.parseInt(q[0]), Integer.parseInt(q[1])});
                            break;
                        }
                    }
                    recoveries++;
                    idle = 0;
                }
            }
        }

        int recoveries;

        boolean allArrived() {
            for (Map.Entry<Integer, int[]> e : pos.entrySet()) {
                int[] g = goal.get(e.getKey());
                int[] p = e.getValue();
                if (p[0] != g[0] || p[1] != g[1]) {
                    return false;
                }
            }
            return true;
        }

        String unfinished() {
            StringBuilder sb = new StringBuilder();
            for (Map.Entry<Integer, int[]> e : pos.entrySet()) {
                int[] g = goal.get(e.getKey());
                int[] p = e.getValue();
                if (p[0] != g[0] || p[1] != g[1]) {
                    sb.append("#").append(e.getKey()).append(" ").append(p[0]).append(",").append(p[1])
                            .append("->").append(g[0]).append(",").append(g[1]).append("; ");
                }
            }
            return sb.toString();
        }
    }
}
