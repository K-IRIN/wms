package com.wms.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.wms.entity.WmsAgvDevice;
import com.wms.entity.WmsAgvLog;
import com.wms.entity.WmsAgvTask;
import com.wms.entity.WmsLocation;
import com.wms.service.agv.AgvAssigner;
import com.wms.service.agv.AgvDispatchPolicy;
import com.wms.service.agv.AgvGridView;
import com.wms.service.agv.AgvLayout;
import com.wms.service.agv.AgvPathPlanner;
import com.wms.service.agv.AgvPublisher;
import com.wms.service.agv.AgvReservationTable;
import com.wms.service.agv.AgvTaskLifecycle;
import com.wms.service.agv.AgvTransport;
import com.wms.service.agv.PathRegistry;
import com.wms.service.agv.TrafficController;
import com.wms.websocket.AgvWebSocketHandler;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;

/**
 * AGV 调度引擎（v2.0 WCS 模拟核心，阶段 4 升级为多车协同）
 *
 * <p>用"每秒一次的定时器 + 状态机"模拟真实 WCS 的 AGV 硬件调度，无需任何真实设备：
 *  1. 任务分配：待分配任务按【紧急优先 → 创建时间】排序，分配给【空闲、电量充足、距离取货点最近】的 AGV
 *  2. 状态推进：待分配→前往取货→取货中→前往卸货→卸货中→返回待命区→已完成
 *  3. 路径规划：BFS 显式路径队列，逐 tick 续走；遇占用/封锁即时等待并重规划（阶段 4.1）
 *  4. 多车防撞：每 tick 重建"格 → AGV"占用表，进入下一格前校验，当前格保持占用形成双格预留（阶段 4.2）
 *  5. 死锁解除：等待图成环时按【紧急优先 → 距离近优先 → id 小优先】选出让行方，回退一格并重规划（阶段 4.3）
 *  6. 阻塞格：障碍按格子封锁 10 秒，其他车辆绕行，无法绕行则超时后重规划/回收（阶段 4.4）
 *  7. 状态机：8 态转换表集中校验，非法流转拒绝并记日志（阶段 4.5）
 *  8. 充电模拟：空闲低电量自动充电，充电中每秒恢复 10%
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AgvEngineService {

    // ==================== 任务状态机 ====================
    /** 待分配 */
    public static final int TASK_PENDING = 0;
    /** 前往取货 */
    public static final int TASK_TO_PICK = 1;
    /** 取货中 */
    public static final int TASK_PICKING = 2;
    /** 前往卸货 */
    public static final int TASK_TO_DROP = 3;
    /** 卸货中 */
    public static final int TASK_DROPPING = 4;
    /** 返回待命区 */
    public static final int TASK_RETURNING = 5;
    /** 已完成 */
    public static final int TASK_DONE = 6;
    /** 已取消 */
    public static final int TASK_CANCELED = 7;

    /**
     * 8 态转换表（阶段 4.5）：key=当前状态，value=允许流转到的状态。
     * 正常流转沿 0→1→2→3→4→5→6；任意未完成状态可被回收（→0）或取消（→7）；6/7 为终态。
     */
    public static final Map<Integer, Set<Integer>> TASK_TRANSITIONS = Map.of(
            TASK_PENDING, Set.of(TASK_TO_PICK, TASK_CANCELED),
            TASK_TO_PICK, Set.of(TASK_PICKING, TASK_PENDING, TASK_CANCELED),
            TASK_PICKING, Set.of(TASK_TO_DROP, TASK_PENDING, TASK_CANCELED),
            TASK_TO_DROP, Set.of(TASK_DROPPING, TASK_PENDING, TASK_CANCELED),
            TASK_DROPPING, Set.of(TASK_RETURNING, TASK_PENDING, TASK_CANCELED),
            TASK_RETURNING, Set.of(TASK_DONE, TASK_PENDING, TASK_CANCELED),
            TASK_DONE, Set.of(),
            TASK_CANCELED, Set.of()
    );

    // ==================== AGV 状态 ====================
    /** 空闲 */
    public static final int AGV_IDLE = 0;
    /** 运行中 */
    public static final int AGV_RUNNING = 1;
    /** 充电中 */
    public static final int AGV_CHARGING = 2;
    /** 故障 */
    public static final int AGV_FAULT = 3;

    /** 可取任务的最低电量（低于此电量不再派单） */
    private static final int MIN_ASSIGN_BATTERY = 20;
    /** 空闲自动充电的电量阈值 */
    public static final int AUTO_CHARGE_BATTERY = 10;
    /** 每移动 1 格耗电（%） */
    private static final int BATTERY_PER_CELL = 1;
    /** 充电中每秒恢复电量（%） */
    private static final int CHARGE_PER_TICK = 10;
    /** 取货/卸货动作耗时（秒） */
    public static final int LOAD_UNLOAD_TICKS = 2;

    /** 阻塞格封锁时长（毫秒），阶段 4.4：格子级障碍 10 秒 */
    private static final long BLOCK_MS = 10_000L;
    /** 等待/阻塞超过该时长后重规划或回收任务（毫秒） */
    /** 门区排队的最长等待：超过后不再无限等门，转入重规划/回收 */
    private static final long DOCK_WAIT_MAX_MS = 90_000L;

    private static final long WAIT_REPLAN_MS = 10_000L;
    /** 单 tick 最多累计的移动格数上限 */
    private static final double MAX_ACC = 2.0;
    /** BFS 网格范围上限（防御异常坐标把搜索撑爆） */
    private static final int GRID_LIMIT = 30;
    /** 链式推挤的最大搜索深度（格），防止在拥挤网格里做无界搜索 */
    private static final int PUSH_MAX_DEPTH = 12;
    /** 单个 tick 内最多允许几次让行推挤，防止"推一下又挡上"的乒乓死循环 */
    private static final int MAX_YIELD_PER_TICK = 2;
    /** 同一个装载格允许同时在途（已派单未完成）的车辆上限：港口吞吐控制，避免单宽走廊排队顶死 */
    /**
     * 每个装载位同时允许的在途任务数（阶段 9.6d 调参）。
     * 取 4：一台作业、三台在走廊排队；实测降到 2 反而让 48 单对照的 nearest 从 44 掉到 38。
     */
    private static final int MAX_ACTIVE_PER_DOCK = 4;
    /** M4：每个取货格单 tick 最多放行几台（比在途上限更严，削峰用） */
    private static final int DISPATCH_PER_DOCK = 4;
    /** M4：单 tick 全局最多放行几台，避免 24 车同时离场扑门 */
    private static final int DISPATCH_PER_TICK = 24;
    /** 待分配老化阈值（秒）：超过该时长不再受门容量限制，防止老任务被新单饿死 */
    private static final int DISPATCH_AGING_SECONDS = 120;
    /** 拥塞判定阈值（tick）：车辆连续等待超过该值且不属于装载位排队，判为拥塞 */
    private static final int CONGESTION_WAIT_TICKS = 20;
    /** 单 tick 最多处理的拥塞车辆数，避免一次回收一大片任务 */
    private static final int MAX_CONGESTION_PER_TICK = 1;
    /** 四邻接方向（脱困/让行用） */
    private static final int[][] DIRS4 = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};

    private final WmsAgvDeviceService deviceService;
    private final WmsAgvTaskService taskService;
    private final WmsAgvLogService logService;
    private final WmsLocationService locationService;
    private final AgvWebSocketHandler wsHandler;
    /** 阶段 9：异步推送（tick 不再直接写 socket） */
    private final AgvPublisher publisher;
    /** 阶段 9：任务生命周期（状态机/回收/日志） */
    private final AgvTaskLifecycle lifecycle;
    /** 阶段 9：路径队列 */
    private final PathRegistry pathRegistry;
    /** M2：布局 v2 拓扑（wms.agv.layout=v1 时 enabled=false，走旧规则） */
    private final AgvLayout layout;
    private final AgvTransport transport;
    private final TrafficController traffic;

    /** 全局开关：false 时引擎休眠、不生成任务，系统表现与 v1.0 一致 */
    @Value("${agv.enabled:true}")
    private boolean enabled;

    /**
     * 分配策略（阶段 5.3 对比实验）：
     * <ul>
     *   <li>{@code nearest}：就近分配——取到取货点曼哈顿距离最小的空闲车</li>
     *   <li>{@code nearest-load}：就近 + 负载惩罚——在距离分上叠加该车已完成任务数的惩罚项，
     *       让任务在整个车队里摊开，避免总是同一台车就近接单</li>
     * </ul>
     * 论文第 5 章的对比实验正是靠这个开关保证"组间只有策略变量不同"。
     */
    @Value("${agv.strategy:nearest}")
    private String strategyCode = "nearest";

    /** 负载惩罚系数：每多完成一单，评分增加该值（单位：格） */
    private static final int LOAD_PENALTY_WEIGHT = 6;
    /** 策略编码：就近分配 */
    public static final String STRATEGY_NEAREST = "nearest";
    /** 策略编码：就近 + 负载惩罚 */
    public static final String STRATEGY_NEAREST_LOAD = "nearest-load";
    /** 策略编码：BFS 真实距离 + 匈牙利批量匹配 + A*预约寻路（阶段 9.6） */
    public static final String STRATEGY_BATCH = "batch";

    /** 移动累计器：AGV-ID → 已累计的可移动格数（支持 0.8 格/秒这类小速度） */
    private final Map<Long, Double> moveAcc = new ConcurrentHashMap<>();
    /** 库位坐标缓存（库位ID → [x, y]），每秒重建一次，数据量小 */
    private final Map<Long, int[]> locationPosCache = new ConcurrentHashMap<>();

    /** 实时格子占用表：x,y → AGV-ID，每 tick 由设备表重建（阶段 4.2） */
    private final Map<String, Long> cellOwner = new ConcurrentHashMap<>();
    /** 车辆状态缓存：AGV-ID → 运行状态，随占用表一起每 tick 重建，避免让行判定反复查库 */
    private final Map<Long, Integer> agvStatusCache = new ConcurrentHashMap<>();
    /** 阻塞格：x,y → 解封时间戳（毫秒）（阶段 4.4） */
    private final Map<String, Long> blockedCells = new ConcurrentHashMap<>();
    /** 等待起始时刻：AGV-ID → 毫秒时间戳，用于 10 秒超时判定（阶段 4.3/4.4） */
    private final Map<Long, Long> waitingSince = new ConcurrentHashMap<>();
    /** 等待原因：AGV-ID → 文案，随 WS 下发给地图 */
    private final Map<Long, String> waitingReason = new ConcurrentHashMap<>();
    /** 本 tick 处于等待的 AGV，用于清理已恢复的等待标识 */
    private final Set<Long> waitingThisTick = ConcurrentHashMap.newKeySet();
    /** 等待升级阶段：AGV-ID → 已升级次数（1=已强制换路，2=已回收任务），修 D1 等待无超时 */
    private final Map<Long, Integer> waitStage = new ConcurrentHashMap<>();

    /** 本 tick 使用的网格快照（阶段 9：寻路不再回查数据库） */
    private volatile AgvGridView gridView = AgvGridView.of(0, 0, Set.of(), Set.of());
    /** 顶点预约表：A* 规划后按到达 tick 预约格子（阶段 9.6c） */
    private final AgvReservationTable reservations = new AgvReservationTable();
    /** 上一 tick 的移动方向：AGV-ID → 0右/1左/2下/3上，用于“拐弯只走一格” */
    private final Map<Long, Integer> lastDir = new ConcurrentHashMap<>();
    /** 死锁解除次数（指标用） */
    private final java.util.concurrent.atomic.AtomicLong deadlockCount = new java.util.concurrent.atomic.AtomicLong();
    /** 拥塞让行次数（指标用，与死锁分开统计，阶段 9.6d） */
    private final java.util.concurrent.atomic.AtomicLong congestionCount = new java.util.concurrent.atomic.AtomicLong();
    /** 连续等待 tick 数：AGV-ID → 已连续等待的 tick 数，用于拥塞判定（阶段 9.6d） */
    private final Map<Long, Integer> waitTicksByAgv = new ConcurrentHashMap<>();
    /** 本 tick 因装载位门禁排队的 AGV，属于受控排队，不计入拥塞 */
    private final Set<Long> dockQueueWaiters = ConcurrentHashMap.newKeySet();
    /**
     * 本 tick 内“受保护的车道格”：在用装载位的进出车道。
     * 推挤时不允许把任何车辆停到这些格子上，否则取完货的车出不了装载位（阶段 9.6d）。
     */
    private final Set<String> dockLaneCells = ConcurrentHashMap.newKeySet();
    /** 累计等待 tick 数（指标用：每 tick 统计正在等待的车数） */
    private final java.util.concurrent.atomic.AtomicLong waitingTickSum = new java.util.concurrent.atomic.AtomicLong();
    /** tick 序号（预约表按到达 tick 比较，阶段 9.6c） */
    private final java.util.concurrent.atomic.AtomicLong tickSeq = new java.util.concurrent.atomic.AtomicLong();

    /** 阶段 9.6c 预约表 A* 开关：默认关闭（24 车压力下会互相预留造成活锁），-Dwms.agv.reservation=true 可启用 */
    @org.springframework.beans.factory.annotation.Value("${wms.agv.reservation:false}")
    private boolean reservationEnabled;

    /** 停滞看门狗阈值（tick）：任务状态与车辆位置连续不变超过该值即回收（M0：30 tick 即判"静默卡死"） */
    private static final int STALL_TICKS = 30;

    /** taskId -> [status, posX, posY, 连续未变化 tick 数] */
    private final Map<Long, long[]> taskProgress = new java.util.concurrent.ConcurrentHashMap<>();
    /** taskId -> 被停滞看门狗回收的次数；连续两次以上则强制换车，不再回落到"唯一可选"的那台 */
    private final Map<Long, Integer> stallRecycles = new java.util.concurrent.ConcurrentHashMap<>();
    /** M4：上一 tick 被投放节流留下的待分配任务数（观测用） */
    private volatile int dispatchDeferred;
    /** 最近一次派单中被“老化”强制放行的任务数（诊断老化是否生效） */
    private volatile int dispatchAged;
    /** 最近 tick 耗时（毫秒），最多保留 3600 个（1 小时） */
    /** M4.3 诊断：破环热点的格坐标计数（临时，定位完即删）。 */
    private final Map<String, java.util.concurrent.atomic.AtomicInteger> breakHotspots
            = new java.util.concurrent.ConcurrentHashMap<>();
    private final Map<String, java.util.concurrent.atomic.AtomicInteger> breakTargets
            = new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.concurrent.atomic.AtomicLong failedTasks = new java.util.concurrent.atomic.AtomicLong();
    private final ConcurrentLinkedDeque<Long> tickDurations = new ConcurrentLinkedDeque<>();

    public boolean isEnabled() {
        return enabled;
    }

    // ==================== 主循环：每秒推进一次 ====================

    @Scheduled(fixedDelay = 1000, initialDelay = 5000)
    public void tick() {
        if (!enabled) {
            return;
        }
        long begin = System.nanoTime();
        tickSeq.incrementAndGet();
        try {
            refreshLocationCache();
            expireBlocks();
            waitingThisTick.clear();
            dockQueueWaiters.clear();
            dockLaneCells.clear();
            chargingTick();
            autoChargeTick();
            assignPendingTasks();
            refreshRingOccupancy();
            progressRunningTasks();
            waitingTickSum.addAndGet(waitingSince.size());
        } catch (Exception e) {
            // 引擎异常不能影响主系统，记日志即可
            log.error("AGV 调度引擎异常：{}", e.getMessage(), e);
        } finally {
            recordTickDuration((System.nanoTime() - begin) / 1_000_000L);
        }
    }

    /** I3：统计当前在环上的车数，交给交通控制器做准入判定。 */
    private void refreshRingOccupancy() {
        if (!layout.enabled()) {
            traffic.beginTick(0);
            return;
        }
        int onRing = 0;
        for (WmsAgvDevice d : deviceService.list()) {
            if (d.getStatus() != null && d.getStatus() == AGV_RUNNING
                    && layout.isRing(d.getPosX(), d.getPosY())) {
                onRing++;
            }
        }
        traffic.beginTick(onRing);
    }

    private void recordTickDuration(long millis) {        tickDurations.addLast(millis);
        while (tickDurations.size() > 3600) {
            tickDurations.pollFirst();
        }
    }

    /** 引擎运行指标（阶段 9 验收：tick p99 / 推送丢帧 / 队列水位） */
    public Map<String, Object> metrics() {
        long[] values = tickDurations.stream().mapToLong(Long::longValue).sorted().toArray();
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("enabled", enabled);
        map.put("ticks", values.length);
        map.put("tickP50Ms", percentile(values, 50));
        map.put("tickP95Ms", percentile(values, 95));
        map.put("tickP99Ms", percentile(values, 99));
        map.put("tickMaxMs", values.length == 0 ? 0 : values[values.length - 1]);
        map.put("lastTickMs", values.length == 0 ? 0 : values[values.length - 1]);
        map.put("failedTasks", failedTasks.get());
        map.put("assignStrategy", strategyCode);
        map.put("assignStrategyLabel", strategyLabel(strategyCode));
        map.put("deadlockCount", deadlockCount.get());
        map.put("deadlockBreaks", deadlockCount.get());
        map.put("traffic", traffic.metrics());
        map.put("congestionCount", congestionCount.get());
        map.put("reservationCells", reservations.size());
        map.put("waitingAgvs", waitingSince.size());
        map.put("dispatchDeferred", dispatchDeferred);
        map.put("dispatchAged", dispatchAged);
        map.put("dispatchPerDock", DISPATCH_PER_DOCK);
        map.put("dispatchPerTick", DISPATCH_PER_TICK);
        map.put("avgWaitAgvsPerTick", tickSeq.get() == 0 ? 0
                : Math.round(waitingTickSum.get() * 100.0 / tickSeq.get()) / 100.0);
        map.put("breakHotspots", topCells(breakHotspots, 10));
        map.put("breakTargets", topCells(breakTargets, 10));
        map.put("publisher", publisher.stats());
        return map;
    }

    private static List<Map<String, Object>> topCells(
            Map<String, java.util.concurrent.atomic.AtomicInteger> src, int limit) {
        return src.entrySet().stream()
                .sorted((a, b) -> b.getValue().get() - a.getValue().get())
                .limit(limit)
                .map(e -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("cell", e.getKey());
                    m.put("hits", e.getValue().get());
                    return m;
                })
                .collect(java.util.stream.Collectors.toList());
    }

    private static long percentile(long[] sorted, int p) {
        if (sorted.length == 0) {
            return 0;
        }
        int idx = (int) Math.ceil(sorted.length * p / 100.0) - 1;
        return sorted[Math.max(0, Math.min(idx, sorted.length - 1))];
    }

    // ==================== 任务分配 ====================

    /** 待分配任务 → 挑选最优空闲 AGV（紧急任务优先，距离最近优先） */
    /** 任务已等待秒数（无创建时间视为 0） */
    private static long waitedSeconds(WmsAgvTask task, LocalDateTime now) {
        if (task.getCreateTime() == null) {
            return 0;
        }
        return java.time.Duration.between(task.getCreateTime(), now).getSeconds();
    }

    private void assignPendingTasks() {
        List<WmsAgvTask> pending = taskService.lambdaQuery()
                .eq(WmsAgvTask::getStatus, TASK_PENDING)
                .orderByDesc(WmsAgvTask::getPriority)
                .orderByAsc(WmsAgvTask::getId)
                .list();
        if (pending.isEmpty()) {
            return;
        }
        // 装载格吞吐控制：同一个取货格在途车辆过多时，单宽走廊的排队会顶死出口，
        // 先把多出来的任务留在待分配，等在途车辆完成后再放行（任务不丢、不取消）。
        Map<String, Integer> dockLoad = activeDockLoad();
        LocalDateTime now = LocalDateTime.now();
        // 老化：等待超过阈值的任务不再受门容量限制，避免“新单一直派、老单永远等”（实测 19/36 分钟饥饿）
        Set<Long> agedIds = new HashSet<>();
        pending.removeIf(t -> {
            long waited = waitedSeconds(t, now);
            if (waited >= DISPATCH_AGING_SECONDS) {
                agedIds.add(t.getId());
                return false;
            }
            int[] from = resolvePos(t.getFromLocationId());
            return dockLoad.getOrDefault(cellKey(from[0], from[1]), 0) >= MAX_ACTIVE_PER_DOCK;
        });
        dispatchAged = agedIds.size();
        if (pending.isEmpty()) {
            return;
        }
        // M4：投放节流——每门在途更严（2 台）、单 tick 全局放行上限，避免 24 车同时扑门
        List<AgvDispatchPolicy.Candidate> candidates = new ArrayList<>(pending.size());
        for (WmsAgvTask t : pending) {
            int[] from = resolvePos(t.getFromLocationId());
            String key = cellKey(from[0], from[1]);
            candidates.add(new AgvDispatchPolicy.Candidate(t.getId(), key,
                    t.getPriority() == null ? 0 : t.getPriority(), waitedSeconds(t, now)));
        }
        Set<Long> allowed = new HashSet<>(AgvDispatchPolicy.select(candidates, dockLoad,
                DISPATCH_PER_DOCK, DISPATCH_PER_TICK));
        // 老化任务即便门容量已满也强制放行（只受空闲车与单 tick 上限约束）
        allowed.addAll(agedIds);
        dispatchDeferred = pending.size() - allowed.size();
        pending.removeIf(t -> !allowed.contains(t.getId()));
        if (pending.isEmpty()) {
            return;
        }
        List<WmsAgvDevice> idleAgvs = deviceService.lambdaQuery()
                .eq(WmsAgvDevice::getEnabled, 1)
                .eq(WmsAgvDevice::getStatus, AGV_IDLE)
                .ge(WmsAgvDevice::getBattery, MIN_ASSIGN_BATTERY)
                .list();
        // 各车累计完成单数：负载惩罚策略要用（阶段 5.3）
        Map<Long, Long> loadMap = completedLoadMap();
        if (STRATEGY_BATCH.equals(strategyCode)) {
            assignBatch(pending, idleAgvs, loadMap, dockLoad);
            return;
        }
        for (WmsAgvTask task : pending) {
            if (idleAgvs.isEmpty()) {
                return;
            }
            // 修 D4：刚被回收的任务还在冷却期，先不派，避免"回收→原车接单→原地死锁"活锁
            if (lifecycle.isInRecycleCooldown(task.getId())) {
                continue;
            }
            int[] from = resolvePos(task.getFromLocationId());
            String dockKey = cellKey(from[0], from[1]);
            if (!agedIds.contains(task.getId())
                    && dockLoad.getOrDefault(dockKey, 0) >= MAX_ACTIVE_PER_DOCK) {
                continue;
            }
            // 距离取货点曼哈顿距离最近的 AGV 优先；近+负载惩罚策略额外叠加负载分（阶段 5.3）
            // 刚在这单上出过问题的车尽量避开（修 D4）
            Long avoidId = lifecycle.avoidAgv(task.getId());
            int stalls = stallRecycles.getOrDefault(task.getId(), 0);
            WmsAgvDevice best = idleAgvs.stream()
                    .filter(a -> !a.getId().equals(avoidId))
                    .min(Comparator.comparingInt(a -> assignScore(a, from, loadMap)))
                    .orElse(null);
            if (best == null && stalls < 2) {
                // 只有那台"出过问题"的车可选时也允许派它，避免任务饿死；
                // 但同一单已被看门狗回收 ≥2 次，说明这台车就是走不通，强制换车（M0）
                best = idleAgvs.stream()
                        .min(Comparator.comparingInt(a -> assignScore(a, from, loadMap)))
                        .orElse(null);
            }
            if (best == null) {
                continue;
            }
            // P1-2：只在任务仍是"待分配"时抢占成功，避免与手动派单/取消并发时重复派单
            if (claimAndStart(task, best, idleAgvs)) {
                dockLoad.merge(dockKey, 1, Integer::sum);
            }
        }
    }

    /** 每个取货格当前的在途任务数（已派单、尚未完成，status 1..5） */
    private Map<String, Integer> activeDockLoad() {
        Map<String, Integer> load = new HashMap<>();
        List<WmsAgvTask> active = taskService.lambdaQuery()
                .in(WmsAgvTask::getStatus, TASK_TO_PICK, TASK_PICKING, TASK_TO_DROP,
                        TASK_DROPPING)
                .list();
        for (WmsAgvTask t : active) {
            int[] from = resolvePos(t.getFromLocationId());
            load.merge(cellKey(from[0], from[1]), 1, Integer::sum);
        }
        return load;
    }

    /** 抢占任务并让该车进入运行态；返回是否抢占成功（CAS 失败即失败） */
    private boolean claimAndStart(WmsAgvTask task, WmsAgvDevice best, List<WmsAgvDevice> idleAgvs) {
        int claimed = taskService.getBaseMapper().update(null, Wrappers.<WmsAgvTask>lambdaUpdate()
                .eq(WmsAgvTask::getId, task.getId())
                .eq(WmsAgvTask::getStatus, TASK_PENDING)
                .set(WmsAgvTask::getAgvId, best.getId())
                .set(WmsAgvTask::getStatus, TASK_TO_PICK)
                .set(WmsAgvTask::getStartTime, LocalDateTime.now())
                .set(WmsAgvTask::getErrorMsg, null));
        if (claimed == 0) {
            // 任务已被别的请求改掉（取消/手动流转），换下一单，别把车也标记成运行中
            return false;
        }
        task.setAgvId(best.getId());
        task.setStatus(TASK_TO_PICK);
        task.setStartTime(LocalDateTime.now());
        task.setErrorMsg(null);
        // 该任务已重新派发：清掉冷却与避让记录
        lifecycle.clearCooldown(task.getId());
        stallRecycles.remove(task.getId());
        best.setStatus(AGV_RUNNING);
        deviceService.updateById(best);
        transport.onDeviceStatus(best);
        transport.dispatch(task, best);
        idleAgvs.remove(best);
        clearPath(best.getId());
        writeLog(best.getId(), task.getId(), "状态变更",
                "任务「" + task.getTaskNo() + "」分配给 " + best.getAgvCode() + "，前往取货");
        pushTask(task);
        pushAgv(best);
        return true;
    }

    /** 装载格正被一台非空闲车占用（阶段 9.6d）：此类任务先放一放，别让车压到门口排队 */
    private boolean dockCellBusy(WmsAgvTask task) {
        int[] from = resolvePos(task.getFromLocationId());
        if (from == null) {
            return false;
        }
        Long owner = cellOwner.get(cellKey(from[0], from[1]));
        return owner != null && !isIdleAgv(owner);
    }

    /**
     * 批量分配（阶段 9.6b）：本轮所有待分配任务 × 空闲车做 BFS 真实距离矩阵，
     * 用匈牙利算法求总代价最小的整体匹配，再逐对 CAS 抢占。
     */
    private void assignBatch(List<WmsAgvTask> pending, List<WmsAgvDevice> idleAgvs,
                             Map<Long, Long> loadMap, Map<String, Integer> dockLoad) {
        if (idleAgvs.isEmpty() || pending.isEmpty()) {
            return;
        }
        List<WmsAgvTask> candidates = new ArrayList<>();
        List<WmsAgvTask> busyDockCandidates = new ArrayList<>();
        for (WmsAgvTask task : pending) {
            if (lifecycle.isInRecycleCooldown(task.getId())) {
                continue;
            }
            int[] from = resolvePos(task.getFromLocationId());
            if (dockLoad.getOrDefault(cellKey(from[0], from[1]), 0) >= MAX_ACTIVE_PER_DOCK) {
                continue;
            }
            // 阶段 9.6d：装载格正被一台非空闲车占着时，优先把车派去“门是空的”任务，
            // 避免整车趴到已经堵死的门口排队（这是 12 单对照组里 batch 慢于 nearest 的主因）
            if (dockCellBusy(task)) {
                busyDockCandidates.add(task);
                continue;
            }
            candidates.add(task);
            if (candidates.size() >= idleAgvs.size()) {
                break;
            }
        }
        if (candidates.isEmpty()) {
            candidates = busyDockCandidates;
            if (candidates.size() > idleAgvs.size()) {
                candidates = new ArrayList<>(candidates.subList(0, idleAgvs.size()));
            }
        }
        if (candidates.isEmpty()) {
            return;
        }
        List<int[]> starts = new ArrayList<>();
        for (WmsAgvDevice agv : idleAgvs) {
            starts.add(new int[]{agv.getPosX() == null ? 0 : agv.getPosX(),
                    agv.getPosY() == null ? 0 : agv.getPosY()});
        }
        List<int[]> targets = new ArrayList<>();
        for (WmsAgvTask task : candidates) {
            targets.add(resolvePos(task.getFromLocationId()));
        }
        int[] match = AgvAssigner.assign(gridView, starts, targets);
        Set<Long> used = new HashSet<>();
        for (int i = 0; i < match.length; i++) {
            int idx = match[i];
            if (idx < 0 || idx >= idleAgvs.size()) {
                continue;
            }
            WmsAgvDevice agv = idleAgvs.get(idx);
            if (!used.add(agv.getId()) || !idleAgvs.contains(agv)) {
                continue;
            }
            if (claimAndStart(candidates.get(i), agv, idleAgvs)) {
                int[] from = resolvePos(candidates.get(i).getFromLocationId());
                dockLoad.merge(cellKey(from[0], from[1]), 1, Integer::sum);
            }
        }
    }

    // ==================== 状态机推进 ====================

    /**
     * 推进所有执行中的任务。任务按【优先级降序 → 任务 id 升序】处理，
     * 高优先级先占格，天然体现"紧急优先"；处理完统一做死锁检测。
     */
    private void progressRunningTasks() {
        List<WmsAgvDevice> devices = deviceService.list();
        Map<Long, WmsAgvDevice> agvById = new HashMap<>();
        for (WmsAgvDevice d : devices) {
            agvById.put(d.getId(), d);
        }
        rebuildOccupancy(devices);
        // 阶段 9：每 tick 只构建一次网格快照，寻路不再回查 deviceService.list()
        rebuildGridView(devices);

        List<WmsAgvTask> running = taskService.lambdaQuery()
                .between(WmsAgvTask::getStatus, TASK_TO_PICK, TASK_RETURNING)
                .isNotNull(WmsAgvTask::getAgvId)
                .list();
        running.sort(Comparator
                .comparingInt((WmsAgvTask t) -> t.getPriority() == null ? 0 : t.getPriority())
                .reversed()
                .thenComparing(WmsAgvTask::getId));

        Map<Long, Long> waitGraph = new HashMap<>();
        Map<Long, WmsAgvTask> taskByAgv = new HashMap<>();
        for (WmsAgvTask task : running) {
            taskByAgv.put(task.getAgvId(), task);
        }
        // 阶段 9.6d：装载位门禁——同一时刻只允许一台车进入装载格，其余车在外圈排队；
        // 同时保护在用装载位的进出车道，推挤时不允许把车停到这些格子上
        rebuildDockLanes(running);
        for (WmsAgvTask task : running) {
            WmsAgvDevice agv = agvById.get(task.getAgvId());
            // M10：单任务异常不打断本轮其他任务（短事务在 lifecycle 内，失败只影响这一个任务）
            try {
                advanceTask(task, agv, waitGraph);
            } catch (Exception e) {
                failedTasks.incrementAndGet();
                log.warn("任务推进失败 task={} err={}", task.getTaskNo(), e.getMessage());
            }
        }
        // 已经不再等待的 AGV：清掉等待标识并通知前端
        sweepWaiting();
        // 连续等待 tick 统计（拥塞判定的输入，必须在 sweepWaiting 之后）
        updateWaitTicks();
        // 等待图成环 → 打破死锁（阶段 4.3）
        detectAndBreakDeadlock(waitGraph, agvById, taskByAgv);
        // 长链排队（无环）→ 拥塞让行（阶段 9.6d）
        detectAndBreakCongestion(agvById, taskByAgv);
        // 空闲车自动归位：避免完成卸货后把装卸区/走廊口堵死（阶段 9.6d）
        repositionIdleAgvs(agvById);
        // 停滞任务看门狗：状态与车辆位置连续 120 tick 不变 → 回收任务，保证一定收敛
        reapStalledTasks(agvById);
    }

    /**
     * 阶段 9.6d：停滞任务看门狗。
     * 排查发现：个别任务会停在「前往取货」且车辆原地不动（不进入等待表、不触发拥塞/死锁），
     * 属于“派了单但推进不了”的静默卡死。这里用 (任务状态, 车辆坐标) 连续不变判定，
     * 超过 120 tick 就回收任务（回待分配），由下一轮派单重新规划，避免整批验收被一条任务拖死。
     */
    private void reapStalledTasks(Map<Long, WmsAgvDevice> agvById) {
        for (WmsAgvTask task : taskService.lambdaQuery()
                .in(WmsAgvTask::getStatus, TASK_TO_PICK, TASK_PICKING, TASK_TO_DROP, TASK_DROPPING, TASK_RETURNING)
                .isNotNull(WmsAgvTask::getAgvId)
                .list()) {
            WmsAgvDevice agv = agvById.get(task.getAgvId());
            if (agv == null) {
                continue;
            }
            long[] prev = taskProgress.get(task.getId());
            if (prev != null && prev[0] == task.getStatus() && prev[1] == agv.getPosX() && prev[2] == agv.getPosY()) {
                prev[3]++;
            } else {
                taskProgress.put(task.getId(), new long[]{task.getStatus(), agv.getPosX(), agv.getPosY(), 0});
                continue;
            }
            if (prev[3] >= STALL_TICKS) {
                taskProgress.remove(task.getId());
                stallRecycles.merge(task.getId(), 1, Integer::sum);
                lifecycle.recycleTask(task, agv, "任务连续 " + STALL_TICKS + " tick 无进展，自动回收重排");
            }
        }
    }

    /**
     * 阶段 9.6d：空闲车自动归位。
     * 只走空闲格、不抢任务、不跨格；被堵住就下一 tick 再试。
     * 目的：解决“最后一单被若干停在卸货区的空闲车永久堵死”的收敛问题。
     */
    private void repositionIdleAgvs(Map<Long, WmsAgvDevice> agvById) {
        for (WmsAgvDevice agv : agvById.values()) {
            if (agv == null || agv.getStatus() == null || agv.getStatus() != AGV_IDLE) {
                continue;
            }
            if (agv.getPosX() == null || agv.getPosY() == null) {
                continue;
            }
            int[] target = idleTarget(agv);
            if (target == null || (agv.getPosX() == target[0] && agv.getPosY() == target[1])) {
                continue;
            }
            if (cellOwner.getOrDefault(cellKey(agv.getPosX(), agv.getPosY()), agv.getId()) != agv.getId()) {
                continue;
            }
            List<int[]> path = AgvPathPlanner.findPath(gridView, layout,
                    agv.getPosX(), agv.getPosY(), target[0], target[1]);
            if (path == null || path.isEmpty()) {
                continue;
            }
            int[] step = path.get(0);
            if (!layout.allow(agv.getPosX(), agv.getPosY(), step[0], step[1])) {
                continue;
            }
            String key = cellKey(step[0], step[1]);
            Long owner = cellOwner.get(key);
            if (owner != null && !owner.equals(agv.getId())) {
                continue;
            }
            if (traffic.admit(agv.getId(), agv.getPosX(), agv.getPosY(), step[0], step[1])
                    != TrafficController.Verdict.ALLOW) {
                continue;
            }
            cellOwner.remove(cellKey(agv.getPosX(), agv.getPosY()));
            agv.setPosX(step[0]);
            agv.setPosY(step[1]);
            cellOwner.put(key, agv.getId());
            clearPath(agv.getId());
            deviceService.updateById(agv);
            pushAgv(agv);
        }
    }

    /** 空闲车归位目标：首选自己的待命位，被占则找最近的空停车位。 */
    private int[] idleTarget(WmsAgvDevice agv) {
        if (agv.getHomeX() != null && agv.getHomeY() != null
                && !occupiedByOther(agv, agv.getHomeX(), agv.getHomeY())) {
            return new int[]{agv.getHomeX(), agv.getHomeY()};
        }
        int[] best = null;
        int bestDist = Integer.MAX_VALUE;
        for (int[] p : layout.parkingCells()) {
            if (occupiedByOther(agv, p[0], p[1])) {
                continue;
            }
            int d = Math.abs(p[0] - agv.getPosX()) + Math.abs(p[1] - agv.getPosY());
            if (d < bestDist) {
                bestDist = d;
                best = p;
            }
        }
        return best;
    }

    private boolean occupiedByOther(WmsAgvDevice agv, int x, int y) {
        Long owner = cellOwner.get(cellKey(x, y));
        return owner != null && !owner.equals(agv.getId());
    }

    /** 用当前车辆位置、待命位与库位坐标构建网格快照（阶段 9） */
    private void rebuildGridView(List<WmsAgvDevice> devices) {
        int maxX = 0;
        int maxY = 0;
        for (WmsAgvDevice d : devices) {
            maxX = Math.max(maxX, Math.max(d.getPosX(), d.getHomeX()));
            maxY = Math.max(maxY, Math.max(d.getPosY(), d.getHomeY()));
        }
        for (int[] p : locationPosCache.values()) {
            maxX = Math.max(maxX, p[0]);
            maxY = Math.max(maxY, p[1]);
        }
        if (layout.enabled()) {
            maxX = Math.max(maxX, layout.maxX());
            maxY = Math.max(maxY, layout.maxY());
        }
        gridView = AgvGridView.of(maxX, maxY,
                new HashSet<>(cellOwner.keySet()), new HashSet<>(blockedCells.keySet()));
    }

    /** 推进一步单个任务（状态机与回收逻辑在 AgvTaskLifecycle） */
    private void advanceTask(WmsAgvTask task, WmsAgvDevice agv, Map<Long, Long> waitGraph) {
        lifecycle.advanceTask(task, agv, new AgvTaskLifecycle.EngineHooks() {
            @Override
            public int move(WmsAgvDevice a, WmsAgvTask t, int tx, int ty) {
                return moveToward(a, t, tx, ty, waitGraph);
            }

            @Override
            public void clearWaiting(Long agvId) {
                AgvEngineService.this.clearWaiting(agvId);
            }

            @Override
            public int[] pos(Long locationId) {
                return resolvePos(locationId);
            }
        });
    }

    /** 任务状态变更 + 转换校验 + 日志 + 推送 */
    private void changeTaskStatus(WmsAgvTask task, int newStatus, String logContent) {
        lifecycle.changeTaskStatus(task, newStatus, logContent);
    }

    /** 状态码中文名 */
    public static String statusName(int status) {
        return AgvTaskLifecycle.statusName(status);
    }

    /** 状态转换表校验：非法流转抛异常并留日志（阶段 4.5） */
    public static boolean canTransition(int from, int to) {
        return AgvTaskLifecycle.canTransition(from, to);
    }

    /** 断言流转合法，非法则记录"状态变更"日志并抛出明确的 IllegalStateException */
    private void assertTransition(WmsAgvTask task, int target) {
        lifecycle.assertTransition(task, target);
    }

    /** 8 态转换表（供接口/验收脚本读取） */
    public List<Map<String, Object>> transitionTable() {
        return AgvTaskLifecycle.transitionTable();
    }

    /** 管理员手动流转（同时作为 4.5 的校验入口：非法流转返回明确错误） */
    public WmsAgvTask forceTransition(Long taskId, int target) {
        WmsAgvTask task = taskService.getById(taskId);
        if (task == null) {
            throw new IllegalStateException("任务不存在：" + taskId);
        }
        if (target < TASK_PENDING || target > TASK_CANCELED) {
            throw new IllegalStateException("状态码超出范围（0-7）：" + target);
        }
        lifecycle.assertTransition(task, target);
        lifecycle.changeTaskStatus(task, target, "管理员手动流转至「" + statusName(target) + "」");
        return task;
    }

    /** 装卸货倒计时，返回 true 表示倒计时结束 */
    private boolean countDown(Long taskId) {
        return lifecycle.countDown(taskId);
    }

    // ==================== 路径规划与多车防撞（阶段 4.1 / 4.2） ====================

    /**
     * 沿显式路径队列向目标点移动，返回是否已到达。
     * <ul>
     *   <li>进入下一格前检查阻塞格与占用表；占用则等待，本 tick 不再前进；</li>
     *   <li>当前格在移动完成前保持占用（双格预留），避免两车同 tick 抢同一格；</li>
     *   <li>速度单位为格/秒，每走 1 格耗电 1%；单 tick 最多走 2 格。</li>
     * </ul>
     */
    private int moveToward(WmsAgvDevice agv, WmsAgvTask task, int tx, int ty,
                           Map<Long, Long> waitGraph) {
        if (agv.getPosX() == tx && agv.getPosY() == ty) {
            clearWaiting(agv.getId());
            // 已在目标格停稳：释放货架块，块内不再移动，锁不应长期占用
            traffic.releaseBlock(agv.getId());
            return 0;
        }
        // 电量归零禁行：不再移动，等待回收/充电（阶段 3.2）
        if (agv.getBattery() == null || agv.getBattery() <= 0) {
            return 0;
        }
        double speed = agv.getSpeed() == null ? 1.0 : agv.getSpeed().doubleValue();
        double acc = Math.min(MAX_ACC, moveAcc.getOrDefault(agv.getId(), 0.0) + speed);
        boolean moved = false;
        int movedCells = 0;
        int yields = 0;
        while (acc >= 1.0 && !(agv.getPosX() == tx && agv.getPosY() == ty)) {
            int[] next = nextStep(agv, task, tx, ty);
            if (next == null) {
                // 目标被封锁、暂时不可达：先把堵在门口的车推走再重算，仍不可达则等待通道恢复
                if (tryClearDoor(agv, task, tx, ty)) {
                    moved = true;
                    movedCells++;
                    acc -= 1.0;
                    continue;
                }
                long waited = markWaiting(agv, task, null, "目标暂时不可达，等待通道恢复");
                // P0-1：月台门区被别的车占着 → 视为排队；门区空着还不可达 → 真不可达，照常回收
                if (dockAreaBusy(agv, task)) {
                    clearPath(agv.getId());
                } else {
                    escalateWait(agv, task, waited, "目标暂时不可达且无法绕行", null);
                }
                break;
            }
            String key = cellKey(next[0], next[1]);
            if (layout.enabled() && !layout.allow(agv.getPosX(), agv.getPosY(), next[0], next[1])) {
                // 布局 v2：路径与拓扑不一致（缓存路径跨版本/旧规则），丢弃后下一 tick 重算
                clearPath(agv.getId());
                break;
            }
            TrafficController.Verdict verdict = traffic.admit(agv.getId(),
                    agv.getPosX(), agv.getPosY(), next[0], next[1]);
            if (verdict != TrafficController.Verdict.ALLOW) {
                String why = verdict == TrafficController.Verdict.WAIT_AISLE
                        ? "巷道被占用，在入口外等待"
                        : verdict == TrafficController.Verdict.WAIT_BLOCK
                        ? "货架块内有车作业，在块外等待"
                        : "环上车辆已达准入上限，等待上环";
                markWaiting(agv, task, null, why);
                break;
            }
            if (isBlocked(key)) {
                long waited = markWaiting(agv, task, null, "路径前方格子(" + key + ")封锁，等待绕行");
                escalateWait(agv, task, waited, "前方格子(" + key + ")封锁且无法绕行", null);
                break;
            }
            // 阶段 9.6d：装载位独占——装载格被别的车占用、或要占用装载位出口车道时，在门外等待；
            // 受控排队不做等待升级（否则会把“正常排队”误回收成“死锁”）
            if (dockHold(agv, task, next)) {
                // 被门禁拦住时也尝试把挡在门口的车推走（单宽走廊没有第二条路）
                if (tryClearDoor(agv, task, tx, ty)) {
                    moved = true;
                    movedCells++;
                    acc -= 1.0;
                    continue;
                }
                dockQueueWaiters.add(agv.getId());
                markWaiting(agv, task, null, "装载位独占：等待前车完成取货/卸货");
                break;
            }
            Long owner = cellOwner.get(key);
            if (owner != null && !owner.equals(agv.getId())) {
                // 挡路的是空闲车，或已经卡住等待的车：先请它让位（链式推挤，可跨多跳），
                // 避免被闲置车辆/排队车辆堵死（修 D2/D3，阶段 9.6d 扩展为“等待中的车也可推”）
                if (yields < MAX_YIELD_PER_TICK && (isIdleAgv(owner) || waitingSince.containsKey(owner))
                        && tryYieldIdle(owner, agv.getId(), key)) {
                    yields++;
                    continue;
                }
                // 双格预留：对方仍占用目标格，本车等待；记录等待图供死锁检测
                long waited = markWaiting(agv, task, owner, "等待 " + agvCode(owner) + " 让出格子(" + key + ")");
                waitGraph.put(agv.getId(), owner);
                // 等待超时升级：10 秒强制换路，20 秒回收任务（修 D1：原先此分支无超时，可无限等待）
                escalateWait(agv, task, waited,
                        "格子(" + key + ")一直被 " + agvCode(owner) + " 占用", owner);
                break;
            }
            // 通过校验：先释放当前格，再占用目标格（同一 tick 内完成，等价双格预留）
            int oldX = agv.getPosX();
            int oldY = agv.getPosY();
            cellOwner.remove(cellKey(oldX, oldY));
            agv.setPosX(next[0]);
            agv.setPosY(next[1]);
            cellOwner.put(key, agv.getId());
            agv.setBattery(Math.max(0, agv.getBattery() - BATTERY_PER_CELL));
            acc -= 1.0;
            moved = true;
            movedCells++;
            removePathHead(agv.getId(), next);
            clearWaiting(agv.getId());
            // 阶段 9.6a：拐弯只走一格——同一 tick 内若方向变了就停，避免位置一跳拐角
            int dir = next[0] != oldX ? (next[0] > oldX ? 0 : 1) : (next[1] > oldY ? 2 : 3);
            Integer prevDir = lastDir.put(agv.getId(), dir);
            if (prevDir != null && prevDir != dir) {
                break;
            }
            if (agv.getBattery() != null && agv.getBattery() <= 0) {
                break;
            }
        }
        // 被阻塞时余量封顶 1 格，避免解除阻塞瞬间连跳
        moveAcc.put(agv.getId(), Math.min(acc, MAX_ACC));
        if (moved) {
            deviceService.updateById(agv);
            pushAgv(agv);
        }
        return movedCells;
    }

    /**
     * 取下一步：路径队列为空/阶段变化/目标变化/偏航时重算路径（阶段 9 交给 AgvPathPlanner）。
     */
    private int[] nextStep(WmsAgvDevice agv, WmsAgvTask task, int tx, int ty) {
        Long agvId = agv.getId();
        String targetKey = tx + "," + ty;
        List<int[]> path = pathRegistry.get(agvId);
        boolean stale = path == null || path.isEmpty()
                || !Integer.valueOf(task.getStatus()).equals(pathRegistry.phase(agvId))
                || !targetKey.equals(pathRegistry.target(agvId))
                || !AgvPathPlanner.isAdjacent(agv.getPosX(), agv.getPosY(), path.get(0));
        if (stale) {
            if (layout.enabled()) {
                path = AgvPathPlanner.findPath(gridView, layout,
                        agv.getPosX(), agv.getPosY(), tx, ty);
            } else if (STRATEGY_BATCH.equals(strategyCode)) {
                // 阶段 9.6c 的“预约表 A*”在 24 车压力下会互相预留造成活锁（12 单实测 10/12 不收敛），
                // 默认关闭，保留代码与单测；需要时置 -Dwms.agv.reservation=true 再启用。
                path = reservationEnabled
                        ? AgvPathPlanner.findPathWithReservation(gridView, agv.getPosX(), agv.getPosY(),
                                tx, ty, reservations, tickSeq.get(), agvId, true)
                        : AgvPathPlanner.findPathOneWay(gridView, agv.getPosX(), agv.getPosY(), tx, ty);
            } else {
                path = AgvPathPlanner.findPathOneWay(gridView, agv.getPosX(), agv.getPosY(), tx, ty);
            }
            if (path == null) {
                pathRegistry.clear(agvId);
                return null;
            }
            pathRegistry.put(agvId, path, task.getStatus(), targetKey);
        }
        return path.isEmpty() ? null : path.get(0);
    }

    /** 路径走完一格：移除队头（防御性判断，避免并发/重算后错位） */
    private void removePathHead(Long agvId, int[] cell) {
        List<int[]> path = pathRegistry.get(agvId);
        if (path != null && !path.isEmpty()
                && path.get(0)[0] == cell[0] && path.get(0)[1] == cell[1]) {
            path.remove(0);
        }
    }

    /** 每 tick 由设备表重建占用表：同格只保留一台（异常数据也不至于让地图崩） */
    private void rebuildOccupancy(List<WmsAgvDevice> devices) {
        cellOwner.clear();
        agvStatusCache.clear();
        for (WmsAgvDevice d : devices) {
            agvStatusCache.put(d.getId(), d.getStatus());
            if (d.getPosX() != null && d.getPosY() != null) {
                cellOwner.put(cellKey(d.getPosX(), d.getPosY()), d.getId());
            }
        }
    }

    private int gridMaxX() {
        return gridView.maxX();
    }

    private int gridMaxY() {
        return gridView.maxY();
    }

    // ==================== 等待标识（阶段 4.6） ====================

    /**
     * 记录等待并推送一次 WS waiting 事件；返回已等待毫秒数（首次调用返回 0）。
     */
    private long markWaiting(WmsAgvDevice agv, WmsAgvTask task, Long blockerId, String reason) {
        long now = System.currentTimeMillis();
        Long since = waitingSince.putIfAbsent(agv.getId(), now);
        waitingThisTick.add(agv.getId());
        waitingReason.put(agv.getId(), reason);
        if (since == null) {
            since = now;
            writeLog(agv.getId(), task == null ? null : task.getId(), "冲突", agv.getAgvCode() + " " + reason);
            publisher.pushWaiting(agv.getId(), true, now, reason);
        }
        return now - since;
    }

    /** 解除等待并通知前端（等待标识消失） */
    private void clearWaiting(Long agvId) {
        if (waitingSince.remove(agvId) != null) {
            waitingReason.remove(agvId);
            waitStage.remove(agvId);
            publisher.pushWaiting(agvId, false, null, null);
        }
    }

    /**
     * 等待超时升级（修 D1）。
     *
     * <p>原先只有"目标不可达""前方封锁"两条分支有超时，而"格子被别人占用"这条最常见的分支
     * 没有任何超时，导致任务可以无限期停在"前往取货/返回待命区"。这里统一成三级升级：
     * <ol>
     *   <li>等待 &lt; 10 秒：继续等（对方可能马上挪开）</li>
     *   <li>等待 ≥ 10 秒：清空路径，下一 tick 重新 BFS 绕行（记一次升级）</li>
     *   <li>再等 ≥ 10 秒（共 20 秒）：回收任务退回待分配，避免任务卡死</li>
     * </ol>
     *
     * @param blockerId 挡住路的车辆（回收后派单时会优先避开它，避免同一处反复堵住）
     */
    /**
     * 月台门区（门格或它的等待位）是否被其它车占着。
     * 用来区分“排队等门”和“真的没路”——只对前者免回收。
     */
    private boolean dockAreaBusy(WmsAgvDevice agv, WmsAgvTask task) {
        if (task == null || !layout.enabled()) {
            return false;
        }
        int[] dock = loadCellOf(task);
        if (dock == null || !layout.isDock(dock[0], dock[1])) {
            return false;
        }
        Long selfId = agv == null ? null : agv.getId();
        Long onDock = cellOwner.get(cellKey(dock[0], dock[1]));
        if (onDock != null && !onDock.equals(selfId)) {
            return true;
        }
        int[] wait = layout.waitOfDock(dock[0], dock[1]);
        if (wait != null) {
            Long onWait = cellOwner.get(cellKey(wait[0], wait[1]));
            return onWait != null && !onWait.equals(selfId);
        }
        return false;
    }

    private void escalateWait(WmsAgvDevice agv, WmsAgvTask task, long waited, String reason,
                               Long blockerId) {
        if (waited < WAIT_REPLAN_MS) {
            return;
        }
        // P0-1：只有“门区被别的车占着”才算排队；门区空着仍不可达则继续走回收流程。
        // 但排队必须有上限：门区被别人长期占死时，超过 DOCK_WAIT_MAX_MS 仍要走升级流程，
        // 否则"排队"会变成无限等待（实测出现过 180s 不动的任务）。
        if (dockAreaBusy(agv, task) && waited < DOCK_WAIT_MAX_MS) {
            clearPath(agv.getId());
            return;
        }
        int stage = waitStage.merge(agv.getId(), 1, Integer::sum);
        if (stage <= 1) {
            // 第一级：强制换路。清空路径后下一 tick 重新 BFS，绕开占用格
            clearPath(agv.getId());
            writeLog(agv.getId(), task == null ? null : task.getId(), "冲突",
                    agv.getAgvCode() + " " + reason + " 超过 " + (WAIT_REPLAN_MS / 1000)
                            + " 秒，重新规划路径绕行");
            pushAlert("warn", agv.getAgvCode() + " 等待超时，重新规划路径");
        } else {
            // 车辆正处在装载位或前一格（关键区）时不要回收：否则任务退回后空闲车留在装载位上，
            // 会把唯一通道堵死。只清路径让下一 tick 重规划。
            if (task != null) {
                int[] dock = loadCellOf(task);
                int px = agv.getPosX() == null ? 0 : agv.getPosX();
                int py = agv.getPosY() == null ? 0 : agv.getPosY();
                if (dock != null && manhattan(px, py, dock[0], dock[1]) <= 1) {
                    clearPath(agv.getId());
                    return;
                }
            }
            // 第二级：回收任务，任务回到待分配队列，优先级保留
            writeLog(agv.getId(), task == null ? null : task.getId(), "冲突",
                    agv.getAgvCode() + " " + reason + " 持续超过 " + (2 * WAIT_REPLAN_MS / 1000)
                            + " 秒，回收任务退回待分配");
            if (task != null) {
                recycleTask(task, agv, reason + " 等待超时，任务退回待分配", blockerId);
            } else {
                clearWaiting(agv.getId());
            }
        }
    }

    /** 该 AGV 当前是否处于空闲（可被临时推挤让位） */
    private boolean isIdleAgv(Long agvId) {
        Integer st = agvStatusCache.get(agvId);
        if (st != null) {
            return st == AGV_IDLE;
        }
        WmsAgvDevice agv = deviceService.getById(agvId);
        return agv != null && agv.getStatus() == AGV_IDLE;
    }

    /** 清理已经不再等待的 AGV（如故障/任务结束），避免地图上残留"等待中" */
    private void sweepWaiting() {
        for (Long id : new ArrayList<>(waitingSince.keySet())) {
            if (!waitingThisTick.contains(id)) {
                clearWaiting(id);
            }
        }
    }

    // ==================== 死锁检测与打破（阶段 4.3） ====================

    /**
     * 等待图（AGV → 阻挡它的 AGV）成环即判定死锁：
     * 按【紧急优先 → 距离目标近优先 → id 小优先】选出赢家，环上其余一方强制让行：
     * 侧移一格空闲格并清空路径重规划；无空闲格则回收任务退回待分配。
     */
    /**
     * 朝目标走一格（阶段 9.6a）：优先走差值大的轴，该轴被占/封锁时再试另一轴。
     * 返回 null 表示两轴都不通，调用方应改为回收任务而不是瞬移。
     */
    private int[] oneFreeStep(WmsAgvDevice v, int tx, int ty) {
        int sx = v.getPosX() == null ? 0 : v.getPosX();
        int sy = v.getPosY() == null ? 0 : v.getPosY();
        int dx = Integer.compare(tx, sx);
        int dy = Integer.compare(ty, sy);
        List<int[]> candidates = new ArrayList<>(2);
        if (dx != 0) {
            candidates.add(new int[]{sx + dx, sy});
        }
        if (dy != 0) {
            candidates.add(new int[]{sx, sy + dy});
        }
        for (int[] c : candidates) {
            String k = cellKey(c[0], c[1]);
            if (isBlocked(k)) {
                continue;
            }
            Long owner = cellOwner.get(k);
            if (owner != null && !owner.equals(v.getId())) {
                continue;
            }
            return c;
        }
        return null;
    }

    private void detectAndBreakDeadlock(Map<Long, Long> waitGraph,
                                        Map<Long, WmsAgvDevice> agvById,
                                        Map<Long, WmsAgvTask> taskByAgv) {
        if (waitGraph.size() < 2) {
            return;
        }
        List<Long> cycle = findCycle(waitGraph);
        if (cycle.isEmpty()) {
            return;
        }
        for (Long id : cycle) {
            WmsAgvDevice member = agvById.get(id);
            if (member != null) {
                breakHotspots.computeIfAbsent(member.getPosX() + "," + member.getPosY(),
                        k -> new java.util.concurrent.atomic.AtomicInteger()).incrementAndGet();
                int[] tgt = loadCellOf(taskByAgv.get(id));
                if (tgt != null) {
                    breakTargets.computeIfAbsent(tgt[0] + "," + tgt[1],
                            k -> new java.util.concurrent.atomic.AtomicInteger()).incrementAndGet();
                }
            }
        }
        if (log.isWarnEnabled()) {
            StringBuilder sb = new StringBuilder("破环 cycle=").append(cycle).append(" cells=");
            for (Long id : cycle) {
                WmsAgvDevice m = agvById.get(id);
                sb.append(m == null ? "?" : m.getAgvCode() + "@" + m.getPosX() + "," + m.getPosY()).append(' ');
            }
            log.warn(sb.toString().trim());
        }
        Long victim = chooseVictim(cycle, agvById, taskByAgv);
        WmsAgvDevice v = agvById.get(victim);
        if (v == null) {
            return;
        }
        WmsAgvTask task = taskByAgv.get(victim);
        // 阶段 9.6a：让行不再瞬移，只朝目标方向走一格；下一 tick 继续，位置变化始终是单轴
        int[] target = findFreeHomeCell(v);
        if (target == null) {
            target = findFreeSideCell(v, null);
        }
        int[] step = target == null ? null : oneFreeStep(v, target[0], target[1]);
        if (step != null) {
            int oldX = v.getPosX();
            int oldY = v.getPosY();
            cellOwner.remove(cellKey(oldX, oldY));
            v.setPosX(step[0]);
            v.setPosY(step[1]);
            cellOwner.put(cellKey(step[0], step[1]), v.getId());
            v.setBattery(Math.max(0, (v.getBattery() == null ? 100 : v.getBattery()) - BATTERY_PER_CELL));
            deviceService.updateById(v);
            pushAgv(v);
            clearPath(victim);
            lastDir.remove(victim);
            deadlockCount.incrementAndGet();
            writeLog(victim, task == null ? null : task.getId(), "冲突",
                    "检测到死锁等待环 " + cycle + "，" + v.getAgvCode() + " 按规则让行，向 ("
                            + step[0] + "," + step[1] + ") 移动一格并重新规划路径");
            pushAlert("warn", "死锁解除：" + v.getAgvCode() + " 让行");
        } else if (task != null) {
            writeLog(victim, task.getId(), "冲突",
                    "检测到死锁等待环 " + cycle + "，" + v.getAgvCode() + " 无空闲格可让行，回收任务");
            recycleTask(task, v, "死锁且无空闲格让行，任务退回待分配");
        }
        clearWaiting(victim);
        waitingThisTick.remove(victim);
    }

    /** 任务当前阶段的装载格：取货阶段=取货位，卸货阶段=卸货位，其余返回 null */
    private int[] loadCellOf(WmsAgvTask task) {
        if (task == null || task.getStatus() == null) {
            return null;
        }
        return switch (task.getStatus()) {
            case TASK_TO_PICK, TASK_PICKING -> resolvePos(task.getFromLocationId());
            case TASK_TO_DROP, TASK_DROPPING -> resolvePos(task.getToLocationId());
            default -> null;
        };
    }

    /**
     * 装载位独占判定（阶段 9.6d）：同一时刻只允许一台车进入取货格/卸货格。
     * 本步的目标格就是装载格、且已被别的车占用时，不前进——在前一格等待，任务不取消。
     * 装载格空着就允许进入（多台车同时想进时由格子占用权自然串行化）。
     */
    /**
     * 门口被堵死时，把挡道的邻居（空闲车或正在等待的车）沿链推走一格。
     * 单宽走廊里没有第二条路，只能靠“让前面的车挪开”恢复通行。
     */
    private boolean tryClearDoor(WmsAgvDevice self, WmsAgvTask task, int tx, int ty) {
        int sx = self.getPosX();
        int sy = self.getPosY();
        int[][] dirs = DIRS4.clone();
        java.util.Arrays.sort(dirs, java.util.Comparator.comparingInt(
                d -> Math.abs(sx + d[0] - tx) + Math.abs(sy + d[1] - ty)));
        for (int[] d : dirs) {
            int nx = sx + d[0];
            int ny = sy + d[1];
            if (nx < 0 || ny < 0 || nx > gridView.maxX() || ny > gridView.maxY()) {
                continue;
            }
            String key = cellKey(nx, ny);
            if (isBlocked(key)) {
                continue;
            }
            Long owner = cellOwner.get(key);
            if (owner == null || owner.equals(self.getId())) {
                continue;
            }
            if (!isIdleAgv(owner) && !waitingSince.containsKey(owner)) {
                continue;
            }
            if (tryYieldIdle(owner, self.getId(), key)) {
                writeLog(self.getId(), task == null ? null : task.getId(), "冲突",
                        "装载位出口被 " + agvCode(owner) + " 堵住，推挤让行一格");
                pushAlert("推挤让行", "装载位出口被 " + agvCode(owner) + " 堵住，推挤让行");
                return true;
            }
        }
        return false;
    }

    private boolean dockHold(WmsAgvDevice agv, WmsAgvTask task, int[] next) {
        if (layout.enabled()) {
            // 布局 v2：进出站由单向环与固定出入口保证，旧的“装载位出口车道”启发式基于 v1 奇偶规则，
            // 在 18x13 拓扑上会把整条巷道误判成禁区，这里交给 layout.allow + 占用表处理。
            return false;
        }
        int[] dock = loadCellOf(task);
        if (dock == null || next == null) {
            return false;
        }
        if (agv.getPosX() != null && agv.getPosY() != null
                && agv.getPosX() == dock[0] && agv.getPosY() == dock[1]) {
            // 已经在装载位上的车必须能沿出口车道离开，否则会把唯一的门当成禁区而永久卡死
            return false;
        }
        int status = task.getStatus() == null ? -1 : task.getStatus();
        boolean incoming = status == TASK_TO_PICK || status == TASK_PICKING;
        if (incoming && isDockExitLane(dock, next)) {
            // 进站车辆不得占用出站车道，否则取完货的车被堵在装载位里出不来
            return true;
        }
        if (next[0] != dock[0] || next[1] != dock[1]) {
            // 只有进站车需要让开出口格；出站车（已取货/正在卸货）本身就在出站车道上，
            // 再拿它的目标装载格出口去拦它，会把整条出站走廊判成禁区。
            return incoming && isDockExitCell(dock, next);
        }
        Long owner = cellOwner.get(cellKey(dock[0], dock[1]));
        if (owner == null || owner.equals(agv.getId())) {
            return false;
        }
        // 停在装载位上的空闲车交给占用分支去推挤，不能当成“装载位被占用”永久等待
        return !isIdleAgv(owner);
    }

    /**
     * 装载格的“出口相邻格”：从装载格出发、顺着单行方向能走的相邻格（例如 (0,0) 的 (1,0)）。
     * 这类格子是车内车辆出场唯一的门，禁止被进站车辆当作等待位占用，否则车内车出不来、外面车进不去。
     */
    /** 采集在用装载位的进出车道格（装载格 + 顺向最多 8 格），供推挤避让。 */
    private void rebuildDockLanes(List<WmsAgvTask> running) {
        if (layout.enabled()) {
            // v2 拓扑下装载位出口由单向环唯一确定，旧的顺向 8 格采样没有意义
            dockLaneCells.clear();
            return;
        }
        for (WmsAgvTask task : running) {
            int[] dock = loadCellOf(task);
            if (dock == null) {
                continue;
            }
            dockLaneCells.add(cellKey(dock[0], dock[1]));
            int x = dock[0];
            int y = dock[1];
            for (int i = 0; i < 8; i++) {
                int[] step = null;
                for (int[] d : DIRS4) {
                    int nx = x + d[0];
                    int ny = y + d[1];
                    if (nx < 0 || ny < 0 || nx > gridView.maxX() || ny > gridView.maxY()) {
                        continue;
                    }
                    if (AgvPathPlanner.isDirectionAllowed(x, y, d[0], d[1])) {
                        step = d;
                        break;
                    }
                }
                if (step == null) {
                    break;
                }
                x += step[0];
                y += step[1];
                dockLaneCells.add(cellKey(x, y));
            }
        }
    }

    /**
     * next 是否落在装载格的出站车道上（从装载格顺向走 3 格的范围）。
     * 单宽走廊里这段路是取完货的车唯一的出口，进站车辆不得占用。
     */
    private boolean isDockExitLane(int[] dock, int[] next) {
        int x = dock[0];
        int y = dock[1];
        for (int i = 0; i < 3; i++) {
            int[] step = null;
            for (int[] d : DIRS4) {
                int nx = x + d[0];
                int ny = y + d[1];
                if (nx < 0 || ny < 0 || nx > gridView.maxX() || ny > gridView.maxY()) {
                    continue;
                }
                if (AgvPathPlanner.isDirectionAllowed(x, y, d[0], d[1])) {
                    step = d;
                    break;
                }
            }
            if (step == null) {
                return false;
            }
            x += step[0];
            y += step[1];
            if (x == next[0] && y == next[1]) {
                return true;
            }
        }
        return false;
    }

    private boolean isDockExitCell(int[] dock, int[] next) {
        int dx = next[0] - dock[0];
        int dy = next[1] - dock[1];
        return Math.abs(dx) + Math.abs(dy) == 1
                && AgvPathPlanner.isDirectionAllowed(dock[0], dock[1], dx, dy);
    }

    /** 每 tick 累计连续等待 tick 数；已恢复行驶的车辆清零 */
    private void updateWaitTicks() {
        for (Long id : waitingSince.keySet()) {
            waitTicksByAgv.merge(id, 1, Integer::sum);
        }
        waitTicksByAgv.keySet().retainAll(waitingSince.keySet());
    }

    /**
     * 拥塞判定（阶段 9.6d）：等待图没有环，但某台车连续等待超过
     * {@link #CONGESTION_WAIT_TICKS} 个 tick，说明它排在一条不会自行疏通的长链上。
     * 按【优先级低 → 离目标远 → id 大】挑一台让位车：任务退回待分配，并朝待命位走一格让路。
     * 装载位受控排队的车辆（{@link #dockQueueWaiters}）不参与判定，避免把“正常排队”当死锁回收。
     */
    private void detectAndBreakCongestion(Map<Long, WmsAgvDevice> agvById,
                                          Map<Long, WmsAgvTask> taskByAgv) {
        List<Long> congested = new ArrayList<>();
        for (Map.Entry<Long, Integer> e : waitTicksByAgv.entrySet()) {
            if (e.getValue() <= CONGESTION_WAIT_TICKS) {
                continue;
            }
            Long id = e.getKey();
            boolean gated = dockQueueWaiters.contains(id);
            // 装载位排队是受控等待，但只给有限豁免：超过 2 倍阈值仍在门外，
            // 说明门口已被堵死（不是正常吞吐），必须按拥塞处理，否则整队永久冻结。
            if ((gated && e.getValue() <= 2 * CONGESTION_WAIT_TICKS)
                    || !waitingSince.containsKey(id) || !taskByAgv.containsKey(id)) {
                continue;
            }
            congested.add(id);
        }
        if (congested.isEmpty()) {
            return;
        }
        congested.sort(Comparator
                .comparingInt((Long id) -> {
                    WmsAgvTask t = taskByAgv.get(id);
                    return t == null || t.getPriority() == null ? 0 : t.getPriority();
                }).reversed()
                .thenComparingInt(id -> distanceToTarget(id, agvById, taskByAgv))
                .thenComparingLong(id -> id));
        int handled = 0;
        for (int i = congested.size() - 1; i >= 0 && handled < MAX_CONGESTION_PER_TICK; i--) {
            Long victimId = congested.get(i);
            WmsAgvDevice v = agvById.get(victimId);
            WmsAgvTask task = taskByAgv.get(victimId);
            if (v == null || task == null) {
                continue;
            }
            int ticks = waitTicksByAgv.getOrDefault(victimId, 0);
            writeLog(victimId, task.getId(), "冲突",
                    v.getAgvCode() + " 连续等待 " + ticks + " tick 且等待图无环，判定为拥塞");
            recycleTask(task, v, "拥塞等待超过 " + CONGESTION_WAIT_TICKS + " tick，任务退回待分配", null);
            waitTicksByAgv.remove(victimId);
            // 让位：朝待命位（不行则朝侧向空格）走一格，把通道口让开
            int[] target = findFreeHomeCell(v);
            if (target == null) {
                target = findFreeSideCell(v, null);
            }
            int[] step = target == null ? null : oneFreeStep(v, target[0], target[1]);
            if (step != null && applySingleStep(v, step)) {
                congestionCount.incrementAndGet();
                writeLog(victimId, task.getId(), "冲突",
                        v.getAgvCode() + " 拥塞让行，向 (" + step[0] + "," + step[1] + ") 移动一格");
                pushAlert("warn", "拥塞解除：" + v.getAgvCode() + " 让行");
            }
            handled++;
        }
    }

    /** 单步落位：校验边界/封锁/占用后挪一格并落库、推送；成功后清路径与预约 */
    private boolean applySingleStep(WmsAgvDevice v, int[] step) {
        if (step == null || step[0] < 0 || step[1] < 0
                || step[0] > gridView.maxX() || step[1] > gridView.maxY()) {
            return false;
        }
        String key = cellKey(step[0], step[1]);
        if (isBlocked(key)) {
            return false;
        }
        Long owner = cellOwner.get(key);
        if (owner != null && !owner.equals(v.getId())) {
            return false;
        }
        int oldX = v.getPosX() == null ? 0 : v.getPosX();
        int oldY = v.getPosY() == null ? 0 : v.getPosY();
        cellOwner.remove(cellKey(oldX, oldY));
        v.setPosX(step[0]);
        v.setPosY(step[1]);
        cellOwner.put(key, v.getId());
        v.setBattery(Math.max(0, (v.getBattery() == null ? 100 : v.getBattery()) - BATTERY_PER_CELL));
        deviceService.updateById(v);
        pushAgv(v);
        clearPath(v.getId());
        return true;
    }

    /**
     * 沿等待图找环，返回环上节点（有序），无环返回空列表。
     *
     * <p><b>修 D3</b>：空闲车没有出边，等待图里走不到它自己，不构成有向环，
     * 于是"被闲置车挡住"这种最常见的堵车就检测不出来。这里额外判定：
     * 若某辆<b>执行中</b>的车在等一辆<b>空闲</b>车，而那辆空闲车本身没有等待对象，
     * 就把它当作"被闲置车阻塞"直接加入环，让死锁解除逻辑去处理。
     */
    private List<Long> findCycle(Map<Long, Long> waitGraph) {
        Set<Long> globalSeen = new HashSet<>();
        for (Long start : waitGraph.keySet()) {
            if (globalSeen.contains(start)) {
                continue;
            }
            Map<Long, Integer> idx = new LinkedHashMap<>();
            Long cur = start;
            while (cur != null && !idx.containsKey(cur) && !globalSeen.contains(cur)) {
                idx.put(cur, idx.size());
                cur = waitGraph.get(cur);
            }
            if (cur != null && idx.containsKey(cur)) {
                List<Long> nodes = new ArrayList<>(idx.keySet());
                return new ArrayList<>(nodes.subList(idx.get(cur), nodes.size()));
            }
            globalSeen.addAll(idx.keySet());
        }
        // 无有向环：查"被闲置车阻塞"（修 D3）
        for (Map.Entry<Long, Long> e : waitGraph.entrySet()) {
            Long waiter = e.getKey();
            Long blocker = e.getValue();
            if (blocker == null || blocker.equals(waiter)) {
                continue;
            }
            // 挡路车本身没有等待对象，且是空闲车 → 典型的"被闲置车堵死"
            if (!waitGraph.containsKey(blocker) && isIdleAgv(blocker)) {
                return List.of(waiter, blocker);
            }
        }
        return List.of();
    }

    /** 选出让行方：priority 低、离目标远、id 大的排在后面 */
    private Long chooseVictim(List<Long> cycle, Map<Long, WmsAgvDevice> agvById,
                              Map<Long, WmsAgvTask> taskByAgv) {
        List<Long> ranked = new ArrayList<>(cycle);
        ranked.sort(Comparator
                .comparingInt((Long id) -> {
                    WmsAgvTask t = taskByAgv.get(id);
                    return t == null || t.getPriority() == null ? 0 : t.getPriority();
                }).reversed()
                .thenComparingInt(id -> distanceToTarget(id, agvById, taskByAgv))
                .thenComparingLong(id -> id));
        return ranked.get(ranked.size() - 1);
    }

    /** 距离其当前阶段目标点的曼哈顿距离（越小越"更该先走"） */
    private int distanceToTarget(Long agvId, Map<Long, WmsAgvDevice> agvById,
                                 Map<Long, WmsAgvTask> taskByAgv) {
        WmsAgvDevice agv = agvById.get(agvId);
        WmsAgvTask task = taskByAgv.get(agvId);
        if (agv == null || task == null) {
            return Integer.MAX_VALUE / 2;
        }
        int[] target = switch (task.getStatus()) {
            case TASK_TO_PICK, TASK_PICKING -> resolvePos(task.getFromLocationId());
            case TASK_TO_DROP, TASK_DROPPING -> resolvePos(task.getToLocationId());
            default -> new int[]{agv.getHomeX() == null ? 0 : agv.getHomeX(),
                    agv.getHomeY() == null ? 0 : agv.getHomeY()};
        };
        return manhattan(agv.getPosX(), agv.getPosY(), target[0], target[1]);
    }

    /**
     * 找让行方回退的落点：优先自己的待命位（计划里的"强制一方回退待命"），
     * 待命位被别人占着或不可通行时返回 null。
     */
    private int[] findFreeHomeCell(WmsAgvDevice agv) {
        if (agv.getHomeX() == null || agv.getHomeY() == null) {
            return null;
        }
        String key = cellKey(agv.getHomeX(), agv.getHomeY());
        if (isBlocked(key)) {
            return null;
        }
        Long holder = cellOwner.get(key);
        if (holder != null && !holder.equals(agv.getId())) {
            return null;
        }
        return new int[]{agv.getHomeX(), agv.getHomeY()};
    }

    /** 找一个可侧移的空闲格：不越界、非阻塞、无人占用 */
    private int[] findFreeSideCell(WmsAgvDevice agv, String excludeKey) {
        int maxX = Math.min(GRID_LIMIT, Math.max(gridMaxX(), agv.getPosX()));
        int maxY = Math.min(GRID_LIMIT, Math.max(gridMaxY(), agv.getPosY()));
        int[][] dirs = {{0, 1}, {1, 0}, {-1, 0}, {0, -1}};
        for (int[] d : dirs) {
            int nx = agv.getPosX() + d[0];
            int ny = agv.getPosY() + d[1];
            if (nx < 0 || ny < 0 || nx > maxX || ny > maxY) {
                continue;
            }
            String key = cellKey(nx, ny);
            if ((excludeKey != null && excludeKey.equals(key)) || isBlocked(key) || cellOwner.containsKey(key)) {
                continue;
            }
            return new int[]{nx, ny};
        }
        return null;
    }

    /**
     * 请挡路的空闲 AGV 临时让位（阶段 4.2 补充：闲置车辆不应把通道/工位锁死）。
     *
     * <p><b>链式推挤（修 D2）</b>：原先只在 4 邻格内找一个空格，四邻全被占就直接放弃，
     * 于是几台空闲车会互相围死、任务无限等待。现在从挡路车出发做 BFS：
     * 允许"穿过"其他空闲车（把它们记进推挤链），找到最近的真正空位后，
     * 从链尾往前依次挪车——先挪最深的一台，再挪它前面那台，腾出通路。
     *
     * <p>只有 IDLE 状态的车可以被推挤；充电中、故障或有在途任务的车不动。
     *
     * @return 是否成功让位（让位后请求方即可继续前进）
     */
    private boolean tryYieldIdle(Long ownerId, Long requesterId, String blockedKey) {
        WmsAgvDevice owner = deviceService.getById(ownerId);
        if (owner == null) {
            return false;
        }
        // 空闲车可以直接推；正在等待（尚未恢复行驶）的车也可以推——它这一 tick 本来就不动，
        // 推开它等于替它让出通道，下一 tick 会按新位置重新规划，任务不受影响。
        boolean pushable = owner.getStatus() == AGV_IDLE || waitingSince.containsKey(ownerId);
        if (!pushable) {
            return false;
        }
        // 目标空位不能是请求方正在等的那一格，也不能落在请求方后面的路径上
        // （否则"推过去正好又挡上"，会变成乒乓死循环）
        // 只避开请求方“下一步就要进”的那一格（blockedKey 已单独排除），不再把整条路径都禁掉：
        // 单宽走廊里请求方的整条路径就是唯一一条路，全禁会让推挤永远找不到空位。
        Set<String> avoid = new HashSet<>();
        List<int[]> reqPath = pathRegistry.get(requesterId);
        if (reqPath != null && reqPath.size() > 1) {
            int[] step2 = reqPath.get(1);
            avoid.add(cellKey(step2[0], step2[1]));
        }
        // 目标空位不能是请求方正在等的那一格，也不能落在请求方后面的路径上
        // （否则"推过去正好又挡上"，会变成乒乓死循环）
        List<int[]> chain = findPushChain(owner, blockedKey, avoid);
        if (chain == null || chain.isEmpty()) {
            return false;
        }
        return applyPushChain(chain, owner, requesterId, blockedKey, false);
    }

    /**
     * 从 {@code owner} 出发找一条"推挤链"：chain[0] 是 owner 所在格，
     * chain[last] 是一个真正空闲的格子，中间经过的格子可以由其他空闲车占据。
     * 找不到返回 null。
     *
     * @param excludeKey 不能作为落点的格子（通常是请求方正在等的那一格）
     * @param avoid      不能作为落点的格子集合（通常是请求方剩余路径上的格子）
     */
    private List<int[]> findPushChain(WmsAgvDevice owner, String excludeKey, Set<String> avoid) {
        int maxX = Math.min(GRID_LIMIT, Math.max(gridMaxX(), owner.getPosX()));
        int maxY = Math.min(GRID_LIMIT, Math.max(gridMaxY(), owner.getPosY()));
        String startKey = cellKey(owner.getPosX(), owner.getPosY());
        Map<String, int[]> parent = new HashMap<>();
        Set<String> seen = new HashSet<>();
        ArrayDeque<int[]> queue = new ArrayDeque<>();
        queue.add(new int[]{owner.getPosX(), owner.getPosY()});
        seen.add(startKey);
        int[][] dirs = {{0, 1}, {1, 0}, {-1, 0}, {0, -1}};
        int depth = 0;
        while (!queue.isEmpty() && depth < PUSH_MAX_DEPTH) {
            depth++;
            int levelSize = queue.size();
            for (int i = 0; i < levelSize; i++) {
                int[] cur = queue.poll();
                for (int[] d : dirs) {
                    int nx = cur[0] + d[0];
                    int ny = cur[1] + d[1];
                    if (nx < 0 || ny < 0 || nx > maxX || ny > maxY) {
                        continue;
                    }
                    String key = cellKey(nx, ny);
                    if (seen.contains(key) || isBlocked(key)
                            || dockLaneCells.contains(key)
                            || (excludeKey != null && excludeKey.equals(key))
                            || (avoid != null && avoid.contains(key))) {
                        continue;
                    }
                    // 这一格是否被车占着？空闲车、以及正在等待（本 tick 不动）的车都可以被推
                    Long holder = cellOwner.get(key);
                    if (holder != null && !isIdleAgv(holder) && !waitingSince.containsKey(holder)) {
                        continue;
                    }
                    parent.put(key, cur);
                    if (holder == null) {
                        // 找到真正空位：回溯成链
                        return buildPushChain(parent, startKey, key);
                    }
                    seen.add(key);
                    queue.add(new int[]{nx, ny});
                }
            }
        }
        return null;
    }

    /** 由 parent 链回溯出推挤链（<b>含起始格</b>）：chain[0] 是 owner 所在格，chain[末] 是真正空位 */
    private List<int[]> buildPushChain(Map<String, int[]> parent, String startKey, String endKey) {
        List<int[]> chain = new ArrayList<>();
        String cur = endKey;
        int guard = 0;
        while (cur != null && guard++ < PUSH_MAX_DEPTH + 2) {
            String[] xy = cur.split(",");
            chain.add(new int[]{Integer.parseInt(xy[0]), Integer.parseInt(xy[1])});
            if (cur.equals(startKey)) {
                java.util.Collections.reverse(chain);
                return chain;
            }
            int[] p = parent.get(cur);
            if (p == null) {
                return null;
            }
            cur = cellKey(p[0], p[1]);
        }
        return null;
    }

    /**
     * 执行链式推挤：chain = [owner 所在格, 中间格…, 真正空位]，
     * 第 i 台的 AGV 从 chain[i] 挪到 chain[i+1]。
     *
     * <p>从链尾往前执行：先把链上最后一台挪进空位，再依次跟进，
     * 整条链像传送带一样把 owner 腾出来。
     *
     * @param allowOwnerNonIdle owner 本身是否允许不是空闲态（死锁让行方是执行中的车，需要能挪）
     */
    private boolean applyPushChain(List<int[]> chain, WmsAgvDevice owner,
                                   Long requesterId, String blockedKey,
                                   boolean allowOwnerNonIdle) {
        // 链至少要有两格（起点 + 目标空格）
        if (chain == null || chain.size() < 2) {
            return false;
        }
        // 先把每一跳的目标算好，并校验链上的车都还能挪（否则会留下半推状态）
        List<long[]> moves = new ArrayList<>();
        for (int i = 0; i < chain.size() - 1; i++) {
            Long holder = cellOwner.get(cellKey(chain.get(i)[0], chain.get(i)[1]));
            if (holder == null) {
                return false;
            }
            WmsAgvDevice mover = deviceService.getById(holder);
            if (mover == null) {
                return false;
            }
            boolean isOwner = i == 0;
            if (mover.getStatus() != AGV_IDLE && !(isOwner && allowOwnerNonIdle)) {
                return false;
            }
            moves.add(new long[]{holder, chain.get(i + 1)[0], chain.get(i + 1)[1]});
        }
        // 从链尾往前执行
        for (int i = moves.size() - 1; i >= 0; i--) {
            long[] mv = moves.get(i);
            WmsAgvDevice mover = deviceService.getById(mv[0]);
            if (mover == null) {
                continue;
            }
            int fromX = mover.getPosX();
            int fromY = mover.getPosY();
            cellOwner.remove(cellKey(fromX, fromY));
            mover.setPosX((int) mv[1]);
            mover.setPosY((int) mv[2]);
            cellOwner.put(cellKey(mover.getPosX(), mover.getPosY()), mover.getId());
            mover.setBattery(Math.max(0, (mover.getBattery() == null ? 100 : mover.getBattery())
                    - BATTERY_PER_CELL));
            deviceService.updateById(mover);
            pushAgv(mover);
            writeLog(mover.getId(), null, "冲突", mover.getAgvCode() + " 被临时推挤让位：("
                    + fromX + "," + fromY + ") → (" + mover.getPosX() + "," + mover.getPosY()
                    + ")，为 " + agvCode(requesterId) + " 放行格子 (" + blockedKey + ")");
        }
        // owner 的路径作废：它挪过位置了
        clearPath(owner.getId());
        return true;
    }

    // ==================== 阻塞格模型（阶段 4.4） ====================

    /** 清扫过期阻塞格，恢复通行并广播 */
    private void expireBlocks() {
        long now = System.currentTimeMillis();
        Iterator<Map.Entry<String, Long>> it = blockedCells.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, Long> e = it.next();
            if (e.getValue() <= now) {
                it.remove();
                writeLog(null, null, "状态变更", "格子 (" + e.getKey() + ") 封锁到期，通道恢复通行");
                pushAlert("info", "格子 (" + e.getKey() + ") 通道恢复通行");
            }
        }
    }

    private boolean isBlocked(String key) {
        Long until = blockedCells.get(key);
        return until != null && until > System.currentTimeMillis();
    }

    /**
     * 注入：格子级通道堵塞（10 秒）。
     * 默认封锁该 AGV 当前格；可选坐标封锁指定格子。已在途、路径经过该格的车辆立即重规划绕行。
     */
    public void injectBlock(Long agvId, Integer x, Integer y) {
        WmsAgvDevice agv = mustExist(agvId);
        int bx = x == null ? agv.getPosX() : x;
        int by = y == null ? agv.getPosY() : y;
        if (bx < 0 || by < 0) {
            throw new IllegalStateException("封锁坐标非法：(" + bx + "," + by + ")");
        }
        String key = cellKey(bx, by);
        blockedCells.put(key, System.currentTimeMillis() + BLOCK_MS);
        writeLog(agvId, null, "告警", agv.getAgvCode() + " 触发通道堵塞：格子 (" + key
                + ") 封锁 10 秒，其他车辆将绕行或等待");
        pushAlert("warn", "格子 (" + key + ") 通道堵塞，封锁 10 秒");
        // 受影响车辆立即重规划（阶段 4.4：绕行优先，不等 10 秒）
        for (Map.Entry<Long, List<int[]>> e : pathRegistry.all().entrySet()) {
            boolean hit = e.getValue().stream().anyMatch(p -> p[0] == bx && p[1] == by);
            if (hit) {
                writeLog(e.getKey(), null, "冲突",
                        agvCode(e.getKey()) + " 路径经过封锁格 (" + key + ")，立即重新规划绕行");
                e.setValue(new ArrayList<>());
            }
        }
    }

    // ==================== 充电模拟 ====================

    /** 充电中的 AGV：每秒恢复电量，充满后回到空闲 */
    private void chargingTick() {
        List<WmsAgvDevice> charging = deviceService.lambdaQuery()
                .eq(WmsAgvDevice::getStatus, AGV_CHARGING).list();
        for (WmsAgvDevice agv : charging) {
            int battery = Math.min(100, agv.getBattery() + CHARGE_PER_TICK);
            agv.setBattery(battery);
            if (battery >= 100) {
                agv.setStatus(AGV_IDLE);
                writeLog(agv.getId(), null, "充电", agv.getAgvCode() + " 充电完成，电量恢复 100%");
            }
            deviceService.updateById(agv);
            pushAgv(agv);
        }
    }

    /** 空闲且低电量的 AGV：自动进入充电 */
    private void autoChargeTick() {
        List<WmsAgvDevice> lowBattery = deviceService.lambdaQuery()
                .eq(WmsAgvDevice::getEnabled, 1)
                .eq(WmsAgvDevice::getStatus, AGV_IDLE)
                .le(WmsAgvDevice::getBattery, MIN_ASSIGN_BATTERY)
                .list();
        for (WmsAgvDevice agv : lowBattery) {
            agv.setStatus(AGV_CHARGING);
            deviceService.updateById(agv);
            writeLog(agv.getId(), null, "充电", agv.getAgvCode() + " 电量不足（" + agv.getBattery() + "%），自动充电");
            pushAgv(agv);
        }
    }

    /**
     * 分配评分：越小越优先。
     *
     * <p>{@code nearest}：就是曼哈顿距离。
     * <p>{@code nearest-load}：曼哈顿距离 + 负载惩罚系数 × 该车累计完成单数，
     * 让任务在整个车队里摊开（而不是永远由最近的那台车接单）。
     */
    private int assignScore(WmsAgvDevice agv, int[] from, Map<Long, Long> loadMap) {
        int dist = manhattan(agv.getPosX(), agv.getPosY(), from[0], from[1]);
        if (!STRATEGY_NEAREST_LOAD.equals(strategyCode)) {
            return dist;
        }
        long done = loadMap.getOrDefault(agv.getId(), 0L);
        return dist + LOAD_PENALTY_WEIGHT * (int) done;
    }

    /** 各车累计完成任务数（SQL 聚合，一次查完） */
    private Map<Long, Long> completedLoadMap() {
        Map<Long, Long> map = new HashMap<>();
        QueryWrapper<WmsAgvTask> qw = new QueryWrapper<>();
        qw.select("agv_id", "COUNT(*) AS cnt")
                .eq("status", TASK_DONE)
                .isNotNull("agv_id")
                .groupBy("agv_id");
        for (Map<String, Object> row : taskService.getBaseMapper().selectMaps(qw)) {
            Object id = row.get("agv_id");
            Object cnt = row.get("cnt");
            if (id != null && cnt != null) {
                map.put(((Number) id).longValue(), ((Number) cnt).longValue());
            }
        }
        return map;
    }

    /** 当前分配策略编码 */
    public String getStrategy() {
        return strategyCode;
    }

    /** 策略中文名 */
    public static String strategyLabel(String code) {
        if (STRATEGY_BATCH.equals(code)) {
            return "BFS距离+匈牙利批量匹配";
        }
        return STRATEGY_NEAREST_LOAD.equals(code) ? "就近+负载惩罚" : "就近分配";
    }

    /**
     * 切换分配策略（阶段 5.3 对比实验用）。
     * 对比实验要求"组间只有策略变量不同"，所以策略必须能在运行时切换，
     * 而不是改配置文件重启。
     */
    public void setStrategy(String code) {
        if (!STRATEGY_NEAREST.equals(code) && !STRATEGY_NEAREST_LOAD.equals(code)
                && !STRATEGY_BATCH.equals(code)) {
            throw new IllegalStateException("不支持的分配策略：" + code
                    + "（可选 " + STRATEGY_NEAREST + " / " + STRATEGY_NEAREST_LOAD
                    + " / " + STRATEGY_BATCH + "）");
        }
        strategyCode = code;
        writeLog(null, null, "状态变更", "调度策略切换为「" + strategyLabel(code) + "」");
        pushAlert("info", "调度策略已切换为「" + strategyLabel(code) + "」");
    }

    // ==================== 任务生成与取消（供业务钩子调用） ====================

    /** 生成搬运任务（入库上架/出库拣货/移库确认时由业务钩子调用） */
    public WmsAgvTask createTask(String taskType, String orderNo, Long materialId,
                                 Long fromLocationId, Long toLocationId, Integer priority) {
        WmsAgvTask task = new WmsAgvTask();
        task.setTaskType(taskType);
        task.setOrderNo(orderNo);
        task.setMaterialId(materialId);
        task.setFromLocationId(fromLocationId);
        task.setToLocationId(toLocationId);
        task.setPriority(priority == null ? 0 : priority);
        task.setStatus(TASK_PENDING);
        // 任务编号唯一性：并发建单可能算出同一个号，撞 uk_task_no 时重取序号重试（修 5.1）
        for (int attempt = 0; attempt < 50; attempt++) {
            task.setTaskNo(genTaskNo());
            try {
                taskService.save(task);
                break;
            } catch (DuplicateKeyException e) {
                if (attempt == 49) {
                    throw new IllegalStateException("任务编号生成失败：并发冲突重试 50 次仍未成功", e);
                }
                log.debug("任务编号 {} 撞号，重试第 {} 次", task.getTaskNo(), attempt + 1);
            }
        }
        writeLog(null, task.getId(), "状态变更",
                "任务生成：「" + task.getTaskNo() + "」" + taskType + "，"
                        + (orderNo == null ? "手动创建" : "单据 " + orderNo));
        pushTask(task);
        return task;
    }

    /**
     * 任务编号：AGVT + 日期 + 3位当日序号。
     *
     * <p><b>修 5.1</b>：原来用 {@code count+1} 取序号——并发建单时两个线程会算出同一个号，
     * 撞唯一键 {@code uk_task_no}。现在改为「取当日最大号 +1」，用 SQL 聚合一次算出，
     * 并在 {@link #createTask} 里对唯一键冲突做递增重试。
     * 不新增序列表，守住"25 张表不变"的红线。
     */
    private String genTaskNo() {
        String prefix = "AGVT" + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd"));
        return prefix + String.format("%03d", nextSeq(prefix));
    }

    /** 当日已用的最大序号（SQL 聚合，跨过 999 也不会算错） */
    private int nextSeq(String prefix) {
        QueryWrapper<WmsAgvTask> qw = new QueryWrapper<>();
        qw.select("IFNULL(MAX(CAST(SUBSTRING(task_no, " + (prefix.length() + 1)
                        + ") AS UNSIGNED)), 0) AS max_seq")
                .likeRight("task_no", prefix);
        List<Map<String, Object>> rows = taskService.getBaseMapper().selectMaps(qw);
        if (rows.isEmpty()) {
            return 1;
        }
        Object max = rows.get(0).get("max_seq");
        int seq = max == null ? 0 : ((Number) max).intValue();
        return seq + 1;
    }

    // ==================== 实验台：批量建单与一键重置（阶段 5.1） ====================

    /**
     * 批量建单：一次创建 count 个同类型、同起终点的搬运任务。
     *
     * <p>用于论文第 5 章的对比实验——需要在"只改变策略变量"的条件下重复跑同一组负载，
     * 手工建单既慢又容易漏，所以提供批量入口。
     *
     * @return 新建的任务号列表
     */
    public List<String> batchCreateTasks(int count, String taskType, Long fromLocationId,
                                         Long toLocationId, Integer priority) {
        if (count <= 0 || count > 500) {
            throw new IllegalStateException("批量建单数量需在 1~500 之间，当前：" + count);
        }
        String type = (taskType == null || taskType.isBlank()) ? "移库搬运" : taskType;
        List<String> nos = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            WmsAgvTask task = createTask(type, null, null, fromLocationId, toLocationId,
                    priority == null ? 0 : priority);
            nos.add(task.getTaskNo());
        }
        return nos;
    }

    /**
     * 一键重置：清空全部任务与 AGV 日志，把所有车辆放回待命位并恢复满电，
     * 同时清空内存里的路径队列、占用表、等待标识与回收冷却，让统计从零开始。
     *
     * <p>这是论文第 5 章对比实验"可复现"的基础：每组实验都从完全相同的初态出发，
     * 组与组之间只有策略变量不同。
     *
     * @param agvCount  参与实验的车辆数（按 id 升序取前 N 台，其余停用）；null 表示全部启用
     * @param strategy  分配策略；null 表示保持当前策略
     */
    public Map<String, Object> resetSimulator(Integer agvCount, String strategy) {
        Long taskCount = taskService.lambdaQuery().count();
        int tasks = taskCount == null ? 0 : taskCount.intValue();
        taskService.remove(Wrappers.<WmsAgvTask>lambdaQuery().gt(WmsAgvTask::getId, 0L));
        logService.remove(Wrappers.<WmsAgvLog>lambdaQuery().gt(WmsAgvLog::getId, 0L));
        if (strategy != null && !strategy.isBlank()) {
            setStrategy(strategy);
        }
        List<WmsAgvDevice> fleet = deviceService.list(
                Wrappers.<WmsAgvDevice>lambdaQuery().orderByAsc(WmsAgvDevice::getId));
        int limit = (agvCount == null || agvCount <= 0) ? fleet.size() : Math.min(agvCount, fleet.size());
        for (int i = 0; i < fleet.size(); i++) {
            WmsAgvDevice d = fleet.get(i);
            d.setStatus(AGV_IDLE);
            d.setBattery(100);
            // 只有前 N 台参与实验，其余停用（对比实验要控制车辆数这个变量）
            d.setEnabled(i < limit ? 1 : 0);
            d.setPosX(d.getHomeX() == null ? 0 : d.getHomeX());
            d.setPosY(d.getHomeY() == null ? 0 : d.getHomeY());
            deviceService.updateById(d);
            pushAgv(d);
        }
        pathRegistry.clearAll();
        reservations.clear();
        traffic.releaseAll();
        breakHotspots.clear();
        breakTargets.clear();
        lastDir.clear();
        deadlockCount.set(0);
        congestionCount.set(0);
        waitingTickSum.set(0);
        tickSeq.set(0);
        moveAcc.clear();
        lifecycle.resetRuntimeState();
        cellOwner.clear();
        blockedCells.clear();
        waitingSince.clear();
        waitingReason.clear();
        waitingThisTick.clear();
        waitStage.clear();
        waitTicksByAgv.clear();
        taskProgress.clear();
        stallRecycles.clear();
        dockQueueWaiters.clear();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("clearedTasks", tasks);
        result.put("agvCount", limit);
        result.put("totalAgv", fleet.size());
        result.put("strategy", strategyCode);
        result.put("strategyLabel", strategyLabel(strategyCode));
        result.put("message", "已重置：任务与日志清空，车辆回待命位、满电、内存状态清零");
        writeLog(null, null, "状态变更", "实验台一键重置：清空任务与日志，车辆回待命位，策略「"
                + strategyLabel(strategyCode) + "」，参与车辆 " + limit + " 台");
        return result;
    }

    /** 取消单个任务：释放占用的 AGV */
    public void cancelTask(Long taskId, String reason) {
        WmsAgvTask task = taskService.getById(taskId);
        if (task == null || task.getStatus() >= TASK_DONE) {
            return;
        }
        assertTransition(task, TASK_CANCELED);
        freeAgv(task.getAgvId());
        if (task.getAgvId() != null) {
            clearPath(task.getAgvId());
            clearWaiting(task.getAgvId());
        }
        task.setStatus(TASK_CANCELED);
        if (task.getFinishTime() == null) {
            // 取消也是任务终点，补结束时间，供利用率/时长统计使用
            task.setFinishTime(LocalDateTime.now());
        }
        task.setErrorMsg(reason);
        taskService.updateById(task);
        writeLog(task.getAgvId(), task.getId(), "状态变更",
                "任务「" + task.getTaskNo() + "」已取消：" + reason);
        pushTask(task);
    }

    /** 按单据号取消全部未完成任务（单据作废时联动调用） */
    public void cancelByOrderNo(String orderNo, String reason) {
        List<WmsAgvTask> tasks = taskService.lambdaQuery()
                .eq(WmsAgvTask::getOrderNo, orderNo)
                .lt(WmsAgvTask::getStatus, TASK_DONE)
                .list();
        for (WmsAgvTask task : tasks) {
            cancelTask(task.getId(), reason);
        }
    }

    /** 按类型+单据+物料取消（取消上架时联动调用） */
    public void cancelByTypeAndMaterial(String taskType, String orderNo, Long materialId, String reason) {
        List<WmsAgvTask> tasks = taskService.lambdaQuery()
                .eq(WmsAgvTask::getTaskType, taskType)
                .eq(WmsAgvTask::getOrderNo, orderNo)
                .eq(WmsAgvTask::getMaterialId, materialId)
                .lt(WmsAgvTask::getStatus, TASK_DONE)
                .list();
        for (WmsAgvTask task : tasks) {
            cancelTask(task.getId(), reason);
        }
    }

    /** 释放 AGV 回空闲 */
    private void freeAgv(Long agvId) {
        lifecycle.freeAgv(agvId);
    }

    /**
     * 回收任务：在途任务退回待分配队列（保留 priority，紧急任务自然插队），
     * AGV 释放为空闲（低电时下一周期由 autoChargeTick 转入充电）。
     *
     * <p><b>修 D4</b>：回收后给任务设一段冷却，并记下"刚出过问题的那台车"，
     * 避免同一任务在几秒内被立刻派回同一台车、再原地死锁、再回收——形成活锁。
     *
     * <p><b>修 D5</b>：回收时清空各阶段时间戳。任务回到队列后会重新走一遍完整流程，
     * 沿用上一轮的 pick/drop 时间戳会让任务时间线出现"倒序"（修 D5）。
     */
    private void recycleTask(WmsAgvTask task, WmsAgvDevice agv, String reason) {
        lifecycle.recycleTask(task, agv, reason);
        moveAcc.remove(agv.getId());
        traffic.release(agv.getId());
        // 生命周期只清路径队列；这里补释放顶点预约与上一方向，避免回收后残留预约
        clearPath(agv.getId());
        clearWaiting(agv.getId());
    }

    /**
     * 回收任务：在途任务退回待分配队列（保留 priority，紧急任务自然插队），
     * AGV 释放为空闲（低电时下一周期由 autoChargeTick 转入充电）。
     *
     * @param avoidAgvId 挡路的那台车（若有）。派单时优先避开它，
     *                    避免任务被重新派给同一台、又堵在同一处
     */
    private void recycleTask(WmsAgvTask task, WmsAgvDevice agv, String reason, Long avoidAgvId) {
        lifecycle.recycleTask(task, agv, reason, avoidAgvId);
        moveAcc.remove(agv.getId());
        traffic.release(agv.getId());
        clearPath(agv.getId());
        clearWaiting(agv.getId());
    }

    // ==================== 异常模拟与自动重分配 ====================

    /** 注入：故障停机。其执行中的任务自动回收为待分配，由其他空闲 AGV 接手 */
    public void injectFault(Long agvId) {
        WmsAgvDevice agv = mustExist(agvId);
        agv.setStatus(AGV_FAULT);
        deviceService.updateById(agv);
        moveAcc.remove(agvId);
        clearPath(agvId);
        clearWaiting(agvId);
        // 回收该 AGV 未完成的任务 → 重新进入待分配队列（紧急任务保持高优先级，自然插队）
        List<WmsAgvTask> tasks = taskService.lambdaQuery()
                .eq(WmsAgvTask::getAgvId, agvId)
                .between(WmsAgvTask::getStatus, TASK_TO_PICK, TASK_RETURNING)
                .list();
        for (WmsAgvTask task : tasks) {
            assertTransition(task, TASK_PENDING);
            persistRecycle(task, TASK_PENDING, "AGV 故障停机，任务已回收等待重新分配");
            lifecycle.clearWaitTicks(task.getId());
            markRecycleCooldown(task.getId(), agvId);
            writeLog(agvId, task.getId(), "故障",
                    agv.getAgvCode() + " 故障停机，任务「" + task.getTaskNo() + "」已回收，等待改派");
            pushTask(task);
        }
        writeLog(agvId, null, "故障", agv.getAgvCode() + " 故障停机！");
        pushAlert("error", agv.getAgvCode() + " 故障停机！" + (tasks.isEmpty() ? "" : "已自动改派 " + tasks.size() + " 个任务"));
        pushAgv(agv);
    }

    /** 注入：电量不足（降到 8%）：告警 + 任务回收 + 车辆转入回充，由其他空闲 AGV 接手 */
    public void injectLowBattery(Long agvId) {
        WmsAgvDevice agv = mustExist(agvId);
        agv.setBattery(8);
        // 回收该 AGV 未完成的任务 → 退回待分配队列，priority 保持不变
        List<WmsAgvTask> tasks = taskService.lambdaQuery()
                .eq(WmsAgvTask::getAgvId, agvId)
                .between(WmsAgvTask::getStatus, TASK_TO_PICK, TASK_RETURNING)
                .list();
        for (WmsAgvTask task : tasks) {
            assertTransition(task, TASK_PENDING);
            persistRecycle(task, TASK_PENDING, "AGV 电量不足（8%），任务已回收等待重新分配");
            lifecycle.clearWaitTicks(task.getId());
            markRecycleCooldown(task.getId(), agvId);
            writeLog(agvId, task.getId(), "告警",
                    agv.getAgvCode() + " 电量不足（8%），任务「" + task.getTaskNo() + "」已回收，等待改派");
            pushTask(task);
        }
        moveAcc.remove(agvId);
        clearPath(agvId);
        clearWaiting(agvId);
        if (agv.getStatus() == AGV_RUNNING) {
            agv.setStatus(AGV_IDLE);
        }
        deviceService.updateById(agv);
        writeLog(agvId, null, "告警", agv.getAgvCode() + " 电量不足告警（8%），停止接单并回充");
        pushAlert("warn", agv.getAgvCode() + " 电量不足，任务已回队列，车辆回充");
        pushAgv(agv);
    }

    /** 模拟行驶耗电：只改电量，不回收任务；在途车辆由 tick 的电量兜底逻辑决定回收/充电 */
    public void drainBattery(Long agvId, int battery) {
        WmsAgvDevice agv = mustExist(agvId);
        int target = Math.max(0, Math.min(100, battery));
        agv.setBattery(target);
        if (agv.getStatus() == AGV_IDLE && target <= MIN_ASSIGN_BATTERY) {
            // 空闲且低电：直接进入充电，避免下一 tick 才生效
            agv.setStatus(AGV_CHARGING);
            writeLog(agvId, null, "充电", agv.getAgvCode() + " 低电自动开始充电（模拟耗电至 " + target + "%）");
        } else {
            writeLog(agvId, null, "状态变更",
                    agv.getAgvCode() + " 电量模拟耗至 " + target + "%（用于验证在途兜底）");
        }
        deviceService.updateById(agv);
        pushAgv(agv);
    }

    /** 注入：取货失败（任务退回待分配，AGV 回空闲） */
    public void injectPickFail(Long agvId) {
        WmsAgvDevice agv = mustExist(agvId);
        List<WmsAgvTask> tasks = taskService.lambdaQuery()
                .eq(WmsAgvTask::getAgvId, agvId)
                .in(WmsAgvTask::getStatus, TASK_TO_PICK, TASK_PICKING)
                .list();
        if (tasks.isEmpty()) {
            throw new IllegalStateException("该 AGV 当前没有取货中的任务");
        }
        for (WmsAgvTask task : tasks) {
            assertTransition(task, TASK_PENDING);
            persistRecycle(task, TASK_PENDING, "取货失败，任务退回待分配");
            lifecycle.clearWaitTicks(task.getId());
            markRecycleCooldown(task.getId(), agvId);
            writeLog(agvId, task.getId(), "告警",
                    agv.getAgvCode() + " 取货失败，任务「" + task.getTaskNo() + "」退回待分配");
            pushTask(task);
        }
        agv.setStatus(AGV_IDLE);
        clearPath(agvId);
        clearWaiting(agvId);
        deviceService.updateById(agv);
        pushAlert("warn", agv.getAgvCode() + " 取货失败，任务已退回重派");
        pushAgv(agv);
    }

    /** 故障修复：故障 → 空闲 */
    public void repair(Long agvId) {
        WmsAgvDevice agv = mustExist(agvId);
        if (agv.getStatus() != AGV_FAULT) {
            throw new IllegalStateException("设备当前不在故障状态");
        }
        agv.setStatus(AGV_IDLE);
        deviceService.updateById(agv);
        writeLog(agvId, null, "状态变更", agv.getAgvCode() + " 故障已修复，恢复待命");
        pushAlert("info", agv.getAgvCode() + " 已修复，恢复运行");
        pushAgv(agv);
    }

    private WmsAgvDevice mustExist(Long agvId) {
        WmsAgvDevice agv = deviceService.getById(agvId);
        if (agv == null) {
            throw new IllegalStateException("AGV 设备不存在：" + agvId);
        }
        return agv;
    }

    // ==================== 协同状态快照（阶段 4 验收） ====================

    /** 当前多车协同快照：占用表 / 路径队列 / 阻塞格 / 等待列表 */
    public Map<String, Object> gridSnapshot() {
        Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put("blocked", new ArrayList<>(blockedCells.keySet()));
        snapshot.put("occupancy", new HashMap<>(cellOwner));
        Map<String, Object> paths = new LinkedHashMap<>();
        for (Map.Entry<Long, List<int[]>> e : pathRegistry.all().entrySet()) {
            WmsAgvDevice agv = deviceService.getById(e.getKey());
            if (agv == null) {
                continue;
            }
            paths.put(agv.getAgvCode(), e.getValue().stream()
                    .map(p -> p[0] + "," + p[1])
                    .toList());
        }
        snapshot.put("paths", paths);
        List<Map<String, Object>> waiting = new ArrayList<>();
        for (Map.Entry<Long, Long> e : waitingSince.entrySet()) {
            WmsAgvDevice agv = deviceService.getById(e.getKey());
            if (agv == null) {
                continue;
            }
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("agvId", agv.getId());
            item.put("agvCode", agv.getAgvCode());
            item.put("since", e.getValue());
            item.put("reason", waitingReason.getOrDefault(agv.getId(), "等待"));
            waiting.add(item);
        }
        snapshot.put("waiting", waiting);
        snapshot.put("blockMs", BLOCK_MS);
        snapshot.put("transitionTable", transitionTable());
        return snapshot;
    }

    // ==================== 坐标解析 ====================

    private void refreshLocationCache() {
        locationPosCache.clear();
        for (WmsLocation l : locationService.list()) {
            if (l.getPosX() != null && l.getPosY() != null) {
                locationPosCache.put(l.getId(), new int[]{l.getPosX(), l.getPosY()});
            }
        }
    }

    /** 解析库位坐标；库位为空或缺坐标时落到虚拟月台 (0,0) */
    private int[] resolvePos(Long locationId) {
        if (locationId != null) {
            int[] pos = locationPosCache.get(locationId);
            if (pos != null) {
                return pos;
            }
            WmsLocation l = locationService.getById(locationId);
            if (l != null && l.getPosX() != null && l.getPosY() != null) {
                return new int[]{l.getPosX(), l.getPosY()};
            }
        }
        return new int[]{0, 0};
    }

    // ==================== 日志与推送 ====================

    /** 写一条 AGV 日志（供 Controller 复用，如优先级调整） */
    public void writeTaskLog(WmsAgvTask task, String logType, String content) {
        lifecycle.writeTaskLog(task, logType, content);
    }

    private void writeLog(Long agvId, Long taskId, String logType, String content) {
        lifecycle.writeLog(agvId, taskId, logType, content);
    }

    private void pushAgv(WmsAgvDevice agv) {
        publisher.pushAgv(agv);
    }

    private void pushTask(WmsAgvTask task) {
        publisher.pushTask(task);
    }

    private void pushAlert(String level, String msg) {
        publisher.pushAlert(level, msg);
    }

    // ==================== 小工具 ====================

    private String agvCode(Long agvId) {
        WmsAgvDevice agv = deviceService.getById(agvId);
        return agv == null ? "AGV#" + agvId : agv.getAgvCode();
    }

    private void clearPath(Long agvId) {
        pathRegistry.clear(agvId);
        reservations.release(agvId);
        lastDir.remove(agvId);
    }

    /** 该任务是否仍处于回收冷却期（修 D4：冷却期内不派单，杜绝活锁） */
    private boolean isInRecycleCooldown(Long taskId) {
        return lifecycle.isInRecycleCooldown(taskId);
    }

    /** 标记任务回收后的冷却与避让（修 D4） */
    private void markRecycleCooldown(Long taskId, Long agvId) {
        lifecycle.markRecycleCooldown(taskId, agvId);
    }

    /** 回收任务时的落库（MyBatis-Plus 会跳过 null，必须显式 set null） */
    private void persistRecycle(WmsAgvTask task, int status, String errorMsg) {
        lifecycle.persistRecycle(task, status, errorMsg);
    }

    private static String cellKey(int x, int y) {
        return AgvPathPlanner.cellKey(x, y);
    }

    private static boolean isAdjacent(int x1, int y1, int[] cell) {
        return AgvPathPlanner.isAdjacent(x1, y1, cell);
    }

    private int manhattan(int x1, int y1, int x2, int y2) {
        return Math.abs(x1 - x2) + Math.abs(y1 - y2);
    }
}
