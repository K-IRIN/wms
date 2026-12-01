package com.wms.service.agv;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 顶点预约表（阶段 9.6c）。
 *
 * <p>每辆 AGV 规划出路径后，把沿途格子按“预计到达 tick”预约下来；
 * 其它车规划时避开这些格子，从而把“先到先得、现场避让”升级为“按时间错峰”。
 *
 * <p>纯内存、非持久化：进程重启即清空，符合演示系统定位。
 */
@org.springframework.stereotype.Component
public class AgvReservationTable {

    /** 一条预约：谁占用、占用到第几个 tick（含） */
    public record Reservation(Long agvId, long untilTick) {
    }

    private final Map<String, Reservation> cells = new ConcurrentHashMap<>();

    /** 把一条路径预约下来：第 i 个格子在 tick + (i+1)*ticksPerCell 前归该车 */
    public void reserve(Long agvId, List<int[]> path, long tick, int ticksPerCell) {
        if (path == null || path.isEmpty()) {
            return;
        }
        long t = tick;
        for (int[] cell : path) {
            t += Math.max(1, ticksPerCell);
            cells.put(AgvPathPlanner.cellKey(cell[0], cell[1]), new Reservation(agvId, t));
        }
    }

    /** 该格子在 tick 时刻是否可由 selfId 进入 */
    public boolean isFree(int x, int y, long tick, Long selfId) {
        Reservation r = cells.get(AgvPathPlanner.cellKey(x, y));
        if (r == null) {
            return true;
        }
        if (r.agvId() != null && r.agvId().equals(selfId)) {
            return true;
        }
        return r.untilTick() < tick;
    }

    /** 释放某辆车的全部预约（任务完成/回收/重规划时调用） */
    public void release(Long agvId) {
        if (agvId == null) {
            return;
        }
        cells.entrySet().removeIf(e -> agvId.equals(e.getValue().agvId()));
    }

    public void clear() {
        cells.clear();
    }

    public int size() {
        return cells.size();
    }

    /** 仅测试/诊断用：列出某车当前预约的格子数 */
    public int reservedCount(Long agvId) {
        List<String> keys = new ArrayList<>();
        cells.forEach((k, v) -> {
            if (agvId != null && agvId.equals(v.agvId())) {
                keys.add(k);
            }
        });
        return keys.size();
    }
}
