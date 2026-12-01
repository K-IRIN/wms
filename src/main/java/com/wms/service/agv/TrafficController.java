package com.wms.service.agv;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * M3 交通内核：把「准入控制 / 巷道独占 / 跟随」做成结构约束。
 *
 * <p>不变式：</p>
 * <ul>
 *   <li>I1 单向环：由 {@link AgvLayout#allow} 提供，环上只能顺时针；</li>
 *   <li>I2 巷道独占：一条巷道同一时刻只允许一台车进入，进入后巷道内不再申请新资源；</li>
 *   <li>I3 准入控制：环上车辆数不得超过 {@code 0.6 × 环格数}，超限时在停车位/月台等待；</li>
 *   <li>I4 缓冲隔离：会让车停下的格子由 {@code LayoutTest} 断言不在环上；</li>
 *   <li>I5 跟随：环上不做超车，占位即等待（由引擎的双格预留保证）。</li>
 * </ul>
 *
 * <p>控制器只做“能不能迈这一步”的判定，不直接移动车辆；移动仍由引擎完成，
 * 因此可以脱离 Spring/DB 在单元测试里复用同一套规则。</p>
 */
@Component
@RequiredArgsConstructor
public class TrafficController {

    public enum Verdict {
        ALLOW,
        WAIT_AISLE,
        WAIT_ADMISSION,
        WAIT_BLOCK
    }

    private final AgvLayout layout;

    /** 巷道编号 -> 当前通行方向（+1 向下、-1 向上）。 */
    private final Map<Integer, Integer> aisleDir = new ConcurrentHashMap<>();
    /** 巷道编号 -> 正在巷道内的车。 */
    private final Map<Integer, java.util.Set<Long>> aisleUsers = new ConcurrentHashMap<>();
    /** 货架块 -> 占用车（块内是死端房间，只允许一台车进入）。 */
    private final Map<Integer, Long> blockOwner = new ConcurrentHashMap<>();
    private final Map<Long, Integer> ownedBlock = new ConcurrentHashMap<>();

    private final AtomicLong admissionWaits = new AtomicLong();
    private final AtomicLong aisleWaits = new AtomicLong();
    private final AtomicLong blockWaits = new AtomicLong();

    private volatile int ringOccupancy;

    public void beginTick(int ringOccupancy) {
        this.ringOccupancy = Math.max(0, ringOccupancy);
    }

    /**
     * 判定从 (fx,fy) 迈到 (tx,ty) 这一步是否被交通规则允许。
     * 只处理结构性资源（巷道、环准入），格子占用由引擎的双格预留处理。
     */
    public Verdict admit(long agvId, int fx, int fy, int tx, int ty) {
        if (!layout.enabled()) {
            return Verdict.ALLOW;
        }
        if (AgvLayout.V3.equals(layout.mode()) || AgvLayout.V4.equals(layout.mode())) {
            // v3 双宽巷道 + 贯通块：车道由路径层区分，资源冲突交给引擎的双格预留与破环兜底
            return Verdict.ALLOW;
        }
        boolean fromAisle = layout.isAisle(fx, fy);
        boolean toAisle = layout.isAisle(tx, ty);

        // I2：单宽巷道按方向共享——同向可跟随；仅在自己一台车时才允许原地掉头
        if (toAisle) {
            int id = layout.aisleId(tx, ty);
            int dir = Integer.compare(ty, fy);
            if (dir == 0) {
                dir = 1;
            }
            Integer current = aisleDir.get(id);
            java.util.Set<Long> users = aisleUsers.computeIfAbsent(id, k -> ConcurrentHashMap.newKeySet());
            if (current != null && current != dir) {
                boolean alone = users.isEmpty() || (users.size() == 1 && users.contains(agvId));
                if (!alone) {
                    aisleWaits.incrementAndGet();
                    return Verdict.WAIT_AISLE;
                }
            }
            aisleDir.put(id, dir);
            users.add(agvId);
        }
        if (fromAisle && !toAisle) {
            // 离开巷道列后才释放，避免巷道内让行时被别的车插入
            int id = layout.aisleId(fx, fy);
            java.util.Set<Long> users = aisleUsers.get(id);
            if (users != null) {
                users.remove(agvId);
                if (users.isEmpty()) {
                    aisleUsers.remove(id, users);
                    aisleDir.remove(id);
                }
            }
        }

        // I3：从非环进入环时做准入
        if (!layout.isRing(fx, fy) && layout.isRing(tx, ty)) {
            if (ringOccupancy >= layout.ringMaxOccupancy()) {
                admissionWaits.incrementAndGet();
                return Verdict.WAIT_ADMISSION;
            }
        }

        // 货架块独占：块内是死端房间，两台车进去会互相堵死
        boolean fromBlock = layout.isRack(fx, fy);
        boolean toBlock = layout.isRack(tx, ty);
        if (toBlock && !fromBlock) {
            int id = layout.rackBlockId(tx, ty);
            Long owner = blockOwner.get(id);
            if (owner != null && owner != agvId) {
                blockWaits.incrementAndGet();
                return Verdict.WAIT_BLOCK;
            }
            blockOwner.put(id, agvId);
            ownedBlock.put(agvId, id);
        } else if (fromBlock && !toBlock) {
            Integer id = ownedBlock.remove(agvId);
            if (id != null) {
                blockOwner.remove(id, agvId);
            }
        }
        return Verdict.ALLOW;
    }

    /** 车辆在块内到达目标并停稳后释放货架块（块内不再移动，锁无意义）。 */
    public void releaseBlock(long agvId) {
        Integer block = ownedBlock.remove(agvId);
        if (block != null) {
            blockOwner.remove(block, agvId);
        }
    }

    /** 任务完成/回收/重置时释放该车持有的巷道与货架块。 */
    public void release(long agvId) {
        for (Map.Entry<Integer, java.util.Set<Long>> e : aisleUsers.entrySet()) {
            e.getValue().remove(agvId);
            if (e.getValue().isEmpty()) {
                aisleUsers.remove(e.getKey(), e.getValue());
                aisleDir.remove(e.getKey());
            }
        }
        Integer block = ownedBlock.remove(agvId);
        if (block != null) {
            blockOwner.remove(block, agvId);
        }
    }

    public void releaseAll() {
        aisleDir.clear();
        aisleUsers.clear();
        blockOwner.clear();
        ownedBlock.clear();
    }

    public boolean isAisleLocked(int id) {
        return aisleDir.containsKey(id);
    }

    public Map<String, Object> metrics() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ringOccupancy", ringOccupancy);
        m.put("ringMaxOccupancy", layout.ringMaxOccupancy());
        m.put("ringSize", layout.ringSize());
        m.put("admissionWaits", admissionWaits.get());
        m.put("aisleWaits", aisleWaits.get());
        m.put("blockWaits", blockWaits.get());
        m.put("lockedAisles", aisleDir.size());
        m.put("lockedBlocks", blockOwner.size());
        return m;
    }
}
