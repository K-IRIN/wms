package com.wms.service.agv;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 投放策略（M4）：把"本轮能派多少单"从"有多少空闲车就派多少"改成按门容量与全局节奏放行。
 *
 * <p>背景：24 车同时扑向 8 个月台会形成门口排队，单宽匝道一堵就整列停摆（M3 实测 39–42/48）。
 * 本类与引擎解耦，纯函数，便于单测与调参。
 */
public final class AgvDispatchPolicy {

    /** 候选任务视图：只带决策需要的字段，避免把实体拖进来 */
    public record Candidate(long taskId, String dockKey, int priority, long waitingTicks) {
    }

    private AgvDispatchPolicy() {
    }

    /**
     * 选出本 tick 允许派车的任务 id（保持传入顺序，调用方按优先级排好）。
     *
     * @param candidates 已按优先级/等待时长排序的候选
     * @param dockLoad   每个取货格当前在途数（会被本方法按放行结果累加）
     * @param perDockCap 每个取货格允许的在途上限
     * @param releaseCap 单 tick 全局放行上限
     */
    public static List<Long> select(List<Candidate> candidates, Map<String, Integer> dockLoad,
                                    int perDockCap, int releaseCap) {
        List<Long> released = new ArrayList<>();
        if (candidates == null || candidates.isEmpty() || releaseCap <= 0) {
            return released;
        }
        Map<String, Integer> granted = new HashMap<>();
        for (Candidate c : candidates) {
            if (released.size() >= releaseCap) {
                break;
            }
            int load = dockLoad.getOrDefault(c.dockKey(), 0) + granted.getOrDefault(c.dockKey(), 0);
            if (load >= perDockCap) {
                continue;
            }
            granted.merge(c.dockKey(), 1, Integer::sum);
            released.add(c.taskId());
        }
        return released;
    }
}
