package com.wms.service.agv;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 布局 v2（18x13 单向环 + 巷道 + 8 月台 + 停车带）的运行时拓扑。
 *
 * <p>通过 {@code wms.agv.layout=v1|v2} 切换；默认 v1 时 {@link #enabled()} 为 false，
 * 引擎完全走旧的坐标规则，保证可一键回滚。</p>
 */
@Slf4j
@Component
public class AgvLayout {

    public static final String V1 = "v1";
    public static final String V2 = "v2";
    public static final String V3 = "v3";
    public static final String V4 = "v4";

    private final String mode;
    private final ObjectMapper objectMapper;

    private boolean enabled;
    private int width;
    private int height;
    private final Map<String, String> kinds = new HashMap<>();
    private final Map<String, String> ringDirs = new HashMap<>();
    private final List<int[]> parking = new ArrayList<>();
    private final List<int[]> chargers = new ArrayList<>();
    private final Map<String, int[]> dockWait = new HashMap<>();
    private final Set<String> gates = new HashSet<>();
    private final Set<String> ringCells = new HashSet<>();
    private final Set<String> edgeKeys = new HashSet<>();
    private final Map<Integer, Set<String>> aisleCells = new HashMap<>();
    private final Map<String, Integer> rackBlock = new HashMap<>();
    private final Map<Integer, Set<String>> rackBlockCells = new HashMap<>();
    private int ringMaxOccupancy;

    public AgvLayout(@Value("${wms.agv.layout:v1}") String mode, ObjectMapper objectMapper) {
        this.mode = mode == null ? V1 : mode.trim().toLowerCase();
        this.objectMapper = objectMapper;
    }

    @PostConstruct
    public void load() {
        if (!V2.equals(mode) && !V3.equals(mode) && !V4.equals(mode)) {
            enabled = false;
            log.info("AGV 布局：v1（旧坐标规则，wms.agv.layout={}）", mode);
            return;
        }
        boolean v3 = V3.equals(mode);
        boolean v4 = V4.equals(mode);
        ClassPathResource res = new ClassPathResource(v3 ? "agv/layout-v3.json"
                : v4 ? "agv/layout-v4.json" : "agv/layout-v2.json");
        try (InputStream in = res.getInputStream()) {
            JsonNode root = objectMapper.readTree(in);
            width = root.path("width").asInt(18);
            height = root.path("height").asInt(13);
            for (JsonNode c : root.path("cells")) {
                int x = c.path("x").asInt();
                int y = c.path("y").asInt();
                String kind = c.path("kind").asText("road");
                String key = key(x, y);
                kinds.put(key, kind);
                if ("ring".equals(kind)) {
                    ringDirs.put(key, c.path("dir").asText("E"));
                }
                if ("parking".equals(kind)) {
                    parking.add(new int[]{x, y});
                }
                if ("charger".equals(kind)) {
                    chargers.add(new int[]{x, y});
                }
            }
            for (JsonNode d : root.path("docks")) {
                int dx = d.path("x").asInt();
                int dy = d.path("y").asInt();
                int wx = d.path("waitX").asInt(dx == 0 ? 1 : 16);
                int wy = d.path("waitY").asInt(dy);
                if (!d.has("waitX")) {
                    wx = dx == 0 ? 1 : 16;
                }
                dockWait.put(key(dx, dy), new int[]{wx, wy});
            }
            if (!v3) {
                for (int x : new int[]{2, 5, 8, 11, 14}) {
                    gates.add(key(x, 1));
                    gates.add(key(x, 9));
                }
                for (int x : new int[]{2, 8, 14}) {
                    gates.add(key(x, 11));
                }
                gates.add(key(15, 1));
                gates.add(key(15, 9));
            }
            for (Map.Entry<String, String> e : kinds.entrySet()) {
                if ("ring".equals(e.getValue())) {
                    ringCells.add(e.getKey());
                } else if ("aisle".equals(e.getValue())) {
                    String[] xy = e.getKey().split(",");
                    aisleCells.computeIfAbsent(Integer.parseInt(xy[0]), k -> new HashSet<>())
                            .add(e.getKey());
                }
            }
            for (JsonNode e : root.path("edges")) {
                if (e.size() >= 4) {
                    edgeKeys.add(e.get(0).asInt() + "," + e.get(1).asInt()
                            + ">" + e.get(2).asInt() + "," + e.get(3).asInt());
                }
            }
            ringMaxOccupancy = Math.max(1, (int) Math.floor(ringCells.size() * 0.6));
            buildRackBlocks();
            enabled = true;
            log.info("AGV 布局：{} 加载完成（{}x{}，{} 格，{} 停车位，{} 充电位）",
                    mode, width, height, kinds.size(), parking.size(), chargers.size());
        } catch (Exception e) {
            throw new IllegalStateException("布局 v2 配置加载失败：" + e.getMessage(), e);
        }
    }

    public boolean enabled() {
        return enabled;
    }

    public String mode() {
        return mode;
    }

    public int maxX() {
        return width - 1;
    }

    public int maxY() {
        return height - 1;
    }

    public String kind(int x, int y) {
        return kinds.getOrDefault(key(x, y), "road");
    }

    public boolean inBounds(int x, int y) {
        return x >= 0 && x < width && y >= 0 && y < height;
    }

    /** 停车带（空闲车归位目标）。 */
    public List<int[]> parkingCells() {
        return Collections.unmodifiableList(parking);
    }

    /** 充电位。 */
    public List<int[]> chargerCells() {
        return Collections.unmodifiableList(chargers);
    }

    /** 月台装卸位对应的等待位；非月台返回 null。 */
    public int[] waitOfDock(int x, int y) {
        return dockWait.get(key(x, y));
    }

    public boolean isDock(int x, int y) {
        return "dock".equals(kind(x, y));
    }

    public boolean isParking(int x, int y) {
        return "parking".equals(kind(x, y));
    }

    public boolean isCharger(int x, int y) {
        return "charger".equals(kind(x, y));
    }

    /**
     * 有向移动是否允许：环上只允许顺时针；环与非环之间只允许在固定出入口；
     * 其余格双向四邻接。
     */
    public boolean allow(int fx, int fy, int tx, int ty) {
        if (!inBounds(tx, ty)) {
            return false;
        }
        if (Math.abs(fx - tx) + Math.abs(fy - ty) != 1) {
            return false;
        }
        String from = kind(fx, fy);
        String to = kind(tx, ty);
        if (V4.equals(mode)) {
            return edgeKeys.contains(fx + "," + fy + ">" + tx + "," + ty);
        }
        if (V3.equals(mode)) {
            return allowV3(fx, fy, tx, ty, from, to);
        }
        if ("ring".equals(from) && "ring".equals(to)) {
            String dir = ringDirs.getOrDefault(key(fx, fy), "E");
            switch (dir) {
                case "E":
                    return ty == fy && tx == fx + 1;
                case "W":
                    return ty == fy && tx == fx - 1;
                case "S":
                    return tx == fx && ty == fy + 1;
                case "N":
                    return tx == fx && ty == fy - 1;
                default:
                    return false;
            }
        }
        if ("ring".equals(from) != "ring".equals(to)) {
            String gate = "ring".equals(from) ? key(tx, ty) : key(fx, fy);
            return gates.contains(gate);
        }
        return true;
    }

    /** v3.2：贯通式货架 + 双宽巷道 + 月台独立匝道（规则与 tools/gen_layout_v3.py 一致）。 */
    private boolean allowV3(int fx, int fy, int tx, int ty, String from, String to) {
        boolean ringF = "ring".equals(from);
        boolean ringT = "ring".equals(to);
        if (ringF && ringT) {
            if (fy == 0 && fx < width - 1) {
                return ty == fy && tx == fx + 1;
            }
            if (fx == width - 1 && fy < 10) {
                return tx == fx && ty == fy + 1;
            }
            if (fy == 10 && fx > 0) {
                return ty == fy && tx == fx - 1;
            }
            if (fx == 0 && fy > 0) {
                return tx == fx && ty == fy - 1;
            }
            return false;
        }
        boolean laneLikeF = "lane".equals(from) || "dock".equals(from) || "dock_wait".equals(from);
        boolean laneLikeT = "lane".equals(to) || "dock".equals(to) || "dock_wait".equals(to);
        if (ringF && laneLikeT) {
            return tx == fx && ((fy == 0 && ty == 1) || (fy == 10 && ty == 9) || (fy == 10 && ty == 11));
        }
        if (laneLikeF && ringT) {
            return fx == tx && ((fy == 1 && ty == 0) || (fy == 9 && ty == 10) || (fy == 11 && ty == 10));
        }
        if (laneLikeF && laneLikeT) {
            return true;
        }
        if (laneLikeF && "aisle".equals(to)) {
            return (fx == 1 && tx == 2) || (fx == 16 && tx == 11);
        }
        if ("aisle".equals(from) && laneLikeT) {
            return (fx == 2 && tx == 1) || (fx == 11 && tx == 16);
        }
        if ("aisle".equals(from) && "aisle".equals(to)) {
            return true;
        }
        if ("aisle".equals(from) && "rack".equals(to)) {
            return true;
        }
        if ("rack".equals(from) && "aisle".equals(to)) {
            return true;
        }
        if ("rack".equals(from) && "rack".equals(to)) {
            return ty == fy && tx == fx + 1;
        }
        if ("rack".equals(from) && "corridor".equals(to)) {
            return true;
        }
        if ("corridor".equals(from) && "rack".equals(to)) {
            return true;
        }
        if ("corridor".equals(from) && "corridor".equals(to)) {
            return ty == fy && tx == fx + 1;
        }
        if ("corridor".equals(from) && "lane".equals(to)) {
            return true;
        }
        if ("lane".equals(from) && "corridor".equals(to)) {
            return true;
        }
        if (("parking".equals(from) || "charger".equals(from))
                && ("parking".equals(to) || "charger".equals(to))) {
            return tx == fx;
        }
        if (ringF && ("parking".equals(to) || "charger".equals(to))) {
            return tx == fx && fy == 10 && ty == 11;
        }
        if (("parking".equals(from) || "charger".equals(from)) && ringT) {
            return fx == tx && fy == 11 && ty == 10;
        }
        return false;
    }

    /** 环上车辆数上限（I3 准入控制）。 */    public int ringMaxOccupancy() {
        return ringMaxOccupancy;
    }

    /** 环格总数（54）。 */
    public int ringSize() {
        return ringCells.size();
    }

    public boolean isRing(int x, int y) {
        return ringCells.contains(key(x, y));
    }

    public boolean isAisle(int x, int y) {
        return "aisle".equals(kind(x, y));
    }

    /** 巷道编号即所在列；非巷道返回 -1。 */
    public int aisleId(int x, int y) {
        return isAisle(x, y) ? x : -1;
    }

    /** 某条巷道的全部格子（用于 I2 整链预留/断言）。 */
    public Set<String> aisleCells(int id) {
        return Collections.unmodifiableSet(aisleCells.getOrDefault(id, Collections.emptySet()));
    }

    /**
     * 货架块 = 同类货架格的连通块（当前布局是 4 块 2×3）。块内是死端房间，
     * 只允许一台车进入，避免两台车在房间里互堵。
     */
    private void buildRackBlocks() {
        Set<String> seen = new HashSet<>();
        int block = 0;
        for (Map.Entry<String, String> e : kinds.entrySet()) {
            if (!"rack".equals(e.getValue()) || seen.contains(e.getKey())) {
                continue;
            }
            Set<String> comp = new HashSet<>();
            java.util.ArrayDeque<String> queue = new java.util.ArrayDeque<>();
            queue.add(e.getKey());
            seen.add(e.getKey());
            while (!queue.isEmpty()) {
                String cur = queue.poll();
                comp.add(cur);
                String[] p = cur.split(",");
                int x = Integer.parseInt(p[0]);
                int y = Integer.parseInt(p[1]);
                for (int[] d : new int[][]{{1, 0}, {-1, 0}, {0, 1}, {0, -1}}) {
                    String nk = key(x + d[0], y + d[1]);
                    if ("rack".equals(kinds.get(nk)) && seen.add(nk)) {
                        queue.add(nk);
                    }
                }
            }
            for (String c : comp) {
                rackBlock.put(c, block);
            }
            rackBlockCells.put(block, comp);
            block++;
        }
    }

    /** 可通行格：环/巷道/月台/等待位/货架/停车/充电；"road" 只是视觉填充，不参与路径。 */
    public boolean traversable(int x, int y) {
        if (!inBounds(x, y)) {
            return false;
        }
        return !"road".equals(kind(x, y));
    }

    /** 货架块编号；非货架返回 -1。 */
    public int rackBlockId(int x, int y) {
        Integer id = rackBlock.get(key(x, y));
        return id == null ? -1 : id;
    }

    public int rackBlockCount() {
        return rackBlockCells.size();
    }

    public boolean isRack(int x, int y) {
        return "rack".equals(kind(x, y));
    }

    public Set<String> ringCells() {
        return Collections.unmodifiableSet(ringCells);
    }

    /** 只读快照：key="x,y" -> kind（测试/断言用）。 */
    public Map<String, String> kinds() {
        return Collections.unmodifiableMap(kinds);
    }

    /** 前端地图渲染用：全部格子（含类型与环方向）。 */
    public List<Map<String, Object>> cells() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map.Entry<String, String> e : kinds.entrySet()) {
            String[] p = e.getKey().split(",");
            Map<String, Object> m = new java.util.LinkedHashMap<>();
            m.put("x", Integer.parseInt(p[0]));
            m.put("y", Integer.parseInt(p[1]));
            m.put("kind", e.getValue());
            String dir = ringDirs.get(e.getKey());
            if (dir != null) {
                m.put("dir", dir);
            }
            out.add(m);
        }
        out.sort((a, b) -> {
            int ya = (Integer) a.get("y");
            int yb = (Integer) b.get("y");
            if (ya != yb) {
                return Integer.compare(ya, yb);
            }
            return Integer.compare((Integer) a.get("x"), (Integer) b.get("x"));
        });
        return out;
    }

    public Map<String, Object> info() {
        Map<String, Object> m = new java.util.LinkedHashMap<>();
        m.put("mode", mode);
        m.put("enabled", enabled);
        m.put("width", enabled ? width : 0);
        m.put("height", enabled ? height : 0);
        m.put("cells", enabled ? cells() : Collections.emptyList());
        m.put("parking", enabled ? parking.stream().map(p -> new int[]{p[0], p[1]}).toList() : Collections.emptyList());
        m.put("chargers", enabled ? chargers.stream().map(p -> new int[]{p[0], p[1]}).toList() : Collections.emptyList());
        return m;
    }

    public static String key(int x, int y) {
        return x + "," + y;
    }
}
