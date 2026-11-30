package com.wms.service.agv;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 纯函数寻路器（阶段 9）。
 *
 * <p>不依赖 Spring、数据库或任何全局状态：输入一份 {@link AgvGridView} 快照，
 * 输出"从起点到终点的格子序列（不含起点、含终点）"。
 * 行为与阶段 4 引擎内置 BFS 逐行等价，便于用随机网格做等价性回归。
 *
 * <p>语义：
 * <ol>
 *   <li>四邻接，不走斜线；</li>
 *   <li>先避开「封锁格 + 动态占用格」；无解时忽略动态占用再试一次（终点格永远允许进入）；</li>
 *   <li>搜索范围 = min(30, max(网格 x, 起点 x, 终点 x))，与旧实现一致。</li>
 * </ol>
 */
public final class AgvPathPlanner {

    /** 网格范围上限（防御异常坐标把搜索撑爆），与旧实现保持一致 */
    public static final int GRID_LIMIT = 30;

    private AgvPathPlanner() {
    }

    public static String cellKey(int x, int y) {
        return x + "," + y;
    }

    /** 判断格子是否与 (x1,y1) 四邻接 */
    public static boolean isAdjacent(int x1, int y1, int[] cell) {
        return cell != null && Math.abs(x1 - cell[0]) + Math.abs(y1 - cell[1]) == 1;
    }

    /**
     * 走廊单行方向（阶段 9.6d）：偶数行向东、奇数行向西；偶数列向北、奇数列向南。
     *
     * <p>2×2 的小环 (0,0)→(1,0)→(1,1)→(0,1)→(0,0) 构成顺时针环流。本仓库的两个月台
     * (0,0) 取货、 (7,0) 卸货 恰好都是“穿过型”格子：从南侧北行进入 (0,0)，再沿 0 行东行到 (7,0)，
     * 卸完沿 7 列南行离开——进出车道天然分离，不会在单宽走廊里对向互锁。
     * <b>首步与末步豁免方向</b>：离开库位/进入库位时可以逆向，保证待命位与库位不会因单行不可达。
     */
    public static boolean isDirectionAllowed(int x, int y, int dx, int dy) {
        if (dy == 0 && dx != 0) {
            return (y & 1) == 0 ? dx > 0 : dx < 0;
        }
        if (dx == 0 && dy != 0) {
            return (x & 1) == 0 ? dy < 0 : dy > 0;
        }
        return false;
    }

    /** 先绕开动态占用，走不通再忽略占用试一次（保持阶段 9 的旧语义，供等价性回归） */
    public static List<int[]> findPath(AgvGridView grid, int sx, int sy, int tx, int ty) {
        List<int[]> path = bfs(grid, sx, sy, tx, ty, true);
        if (path == null) {
            path = bfs(grid, sx, sy, tx, ty, false);
        }
        return path;
    }

    /**
     * 单向走廊寻路（阶段 9.6d）：优先按单行方向扩展；被占用/预约堵住导致无解时，
     * 依次退化为"忽略方向（仍避占用）"与"忽略方向且忽略占用"，保证不会因为单行规则无解。
     */
    public static List<int[]> findPathOneWay(AgvGridView grid, int sx, int sy, int tx, int ty) {
        // 只按单行方向规划：全网格已验证“任意起点→终点”在空网格下都可达，
        // 有车挡路时应由引擎推挤/等待解决，而不是绕一条 20 格的逆行大圈
        // （曾经退化为“忽略方向”的 BFS，结果车流被规划到对向车道，越绕越堵）
        return bfs(grid, sx, sy, tx, ty, true, true);
    }

    public static List<int[]> bfs(AgvGridView grid, int sx, int sy, int tx, int ty, boolean avoidOccupied) {
        return bfs(grid, sx, sy, tx, ty, avoidOccupied, false);
    }

    /**
     * 按布局 v2 拓扑寻路（M2）：环上只允许顺时针、环与非环只在固定出入口换道，
     * 其余格双向四邻接。约束来自 {@link AgvLayout#allow(int, int, int, int)}。
     */
    public static List<int[]> findPath(AgvGridView grid, AgvLayout layout,
                                       int sx, int sy, int tx, int ty) {
        List<int[]> path = bfsLayout(grid, layout, sx, sy, tx, ty, true);
        if (path == null) {
            path = bfsLayout(grid, layout, sx, sy, tx, ty, false);
        }
        return path;
    }

    public static List<int[]> bfsLayout(AgvGridView grid, AgvLayout layout,
                                        int sx, int sy, int tx, int ty, boolean avoidOccupied) {
        if (sx == tx && sy == ty) {
            return new ArrayList<>();
        }
        String startKey = cellKey(sx, sy);
        String goalKey = cellKey(tx, ty);
        boolean v3 = AgvLayout.V3.equals(layout.mode());
        Map<String, int[]> parent = new HashMap<>();
        Set<String> seen = new HashSet<>();
        ArrayDeque<int[]> queue = new ArrayDeque<>();
        queue.add(new int[]{sx, sy});
        seen.add(startKey);
        int[][] dirs = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};
        while (!queue.isEmpty()) {
            int[] cur = queue.poll();
            for (int[] d : dirs) {
                int nx = cur[0] + d[0];
                int ny = cur[1] + d[1];
                if (!layout.allow(cur[0], cur[1], nx, ny)) {
                    continue;
                }
                // 视觉填充格（road）不作通道；货架格只允许进入“目标所在货架块”；
                // 停车/充电位只在作为起点或终点时使用（1 宽双向排，穿行会车必堵）
                boolean isGoal = nx == tx && ny == ty;
                boolean isStart = nx == sx && ny == sy;
                boolean sameGoalBlock = layout.isRack(nx, ny)
                        && layout.rackBlockId(nx, ny) == layout.rackBlockId(tx, ty);
                boolean transitOnly = (layout.isParking(nx, ny) || layout.isCharger(nx, ny))
                        && !isGoal && !isStart;
                if (transitOnly || (!isGoal && (!layout.traversable(nx, ny)
                        || (layout.isRack(nx, ny) && !sameGoalBlock && !v3)))) {
                    continue;
                }
                String key = cellKey(nx, ny);
                if (seen.contains(key) || grid.isBlocked(nx, ny)) {
                    continue;
                }
                if (avoidOccupied && !key.equals(goalKey) && grid.isOccupied(nx, ny)) {
                    continue;
                }
                parent.put(key, cur);
                if (key.equals(goalKey)) {
                    return buildPath(parent, sx, sy, tx, ty);
                }
                seen.add(key);
                queue.add(new int[]{nx, ny});
            }
        }
        return null;
    }

    public static List<int[]> bfs(AgvGridView grid, int sx, int sy, int tx, int ty,
                                  boolean avoidOccupied, boolean oneWay) {
        if (sx == tx && sy == ty) {
            return new ArrayList<>();
        }
        int maxX = Math.min(GRID_LIMIT, Math.max(Math.max(grid.maxX(), tx), sx));
        int maxY = Math.min(GRID_LIMIT, Math.max(Math.max(grid.maxY(), ty), sy));
        String startKey = cellKey(sx, sy);
        String goalKey = cellKey(tx, ty);
        Map<String, int[]> parent = new HashMap<>();
        Set<String> seen = new HashSet<>();
        ArrayDeque<int[]> queue = new ArrayDeque<>();
        queue.add(new int[]{sx, sy});
        seen.add(startKey);
        int[][] dirs = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};
        while (!queue.isEmpty()) {
            int[] cur = queue.poll();
            for (int[] d : dirs) {
                int nx = cur[0] + d[0];
                int ny = cur[1] + d[1];
                if (nx < 0 || ny < 0 || nx > maxX || ny > maxY) {
                    continue;
                }
                String key = cellKey(nx, ny);
                // 单行方向：起点首步与进入终点的一步豁免（否则待命位/库位可能不可达）
                if (oneWay && !(cur[0] == sx && cur[1] == sy)
                        && !key.equals(goalKey) && !isDirectionAllowed(cur[0], cur[1], d[0], d[1])) {
                    continue;
                }
                if (seen.contains(key)) {
                    continue;
                }
                // 封锁格永远不可通行
                if (grid.isBlocked(nx, ny)) {
                    continue;
                }
                // 动态占用：终点格允许进入，其余直接绕开
                if (avoidOccupied && !key.equals(goalKey) && grid.isOccupied(nx, ny)) {
                    continue;
                }
                parent.put(key, cur);
                if (key.equals(goalKey)) {
                    return buildPath(parent, sx, sy, tx, ty);
                }
                seen.add(key);
                queue.add(new int[]{nx, ny});
            }
        }
        return null;
    }

    /**
     * 带顶点预约的 A*（阶段 9.6c）：在 BFS 的“最短步数”之上叠加
     * <ul>
     *   <li>拥堵惩罚：进入被其它车占用的格 +3；</li>
     *   <li>预约惩罚：进入被其它车预约、且到达时尚未释放的格 +6，尽量错峰；</li>
     *   <li>启发函数：曼哈顿距离（四邻接下可采纳且一致，保证结果仍最短）。</li>
     * </ul>
     * 无解时与 BFS 一样忽略“动态占用”再试一次。
     */
    public static List<int[]> findPathWithReservation(AgvGridView grid, int sx, int sy, int tx, int ty,
                                                      AgvReservationTable reservations, long tick, Long selfId) {
        return findPathWithReservation(grid, sx, sy, tx, ty, reservations, tick, selfId, false);
    }

    /**
     * 带预约 + 单向走廊的 A*（阶段 9.6d）。
     * 无解时先忽略单向约束（仍避开占用与预约），仍无解再忽略动态占用。
     */
    public static List<int[]> findPathWithReservation(AgvGridView grid, int sx, int sy, int tx, int ty,
                                                      AgvReservationTable reservations, long tick, Long selfId,
                                                      boolean oneWay) {
        List<int[]> path = aStar(grid, sx, sy, tx, ty, reservations, tick, selfId, true, oneWay);
        if (path == null && !oneWay) {
            // 旧入口（不启用单行）保留“忽略占用”兜底；启用单行时不再逆行绕圈
            path = aStar(grid, sx, sy, tx, ty, reservations, tick, selfId, false, false);
        }
        return path;
    }

    private static List<int[]> aStar(AgvGridView grid, int sx, int sy, int tx, int ty,
                                     AgvReservationTable reservations, long tick, Long selfId,
                                     boolean avoidOccupied, boolean oneWay) {
        if (sx == tx && sy == ty) {
            return new ArrayList<>();
        }
        int maxX = Math.min(GRID_LIMIT, Math.max(Math.max(grid.maxX(), tx), sx));
        int maxY = Math.min(GRID_LIMIT, Math.max(Math.max(grid.maxY(), ty), sy));
        String goalKey = cellKey(tx, ty);
        int[][] dirs = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};

        Map<String, Integer> gScore = new HashMap<>();
        Map<String, int[]> parent = new HashMap<>();
        java.util.PriorityQueue<long[]> open = new java.util.PriorityQueue<>(
                (a, b) -> a[0] != b[0] ? Long.compare(a[0], b[0])
                        : a[1] != b[1] ? Long.compare(a[1], b[1])
                        : Long.compare(a[3], b[3]));
        String startKey = cellKey(sx, sy);
        gScore.put(startKey, 0);
        open.add(new long[]{manhattan(sx, sy, tx, ty), 0, ((long) sx << 32) | (sy & 0xffffffffL), 0});
        int expanded = 0;
        while (!open.isEmpty() && expanded < 4000) {
            long[] cur = open.poll();
            int cx = (int) (cur[2] >> 32);
            int cy = (int) (cur[2] & 0xffffffffL);
            int g = (int) cur[1];
            String ck = cellKey(cx, cy);
            if (g > gScore.getOrDefault(ck, Integer.MAX_VALUE)) {
                continue;
            }
            expanded++;
            if (ck.equals(goalKey)) {
                List<int[]> path = buildPath(parent, sx, sy, tx, ty);
                if (path != null && reservations != null) {
                    reservations.reserve(selfId, path, tick, 1);
                }
                return path;
            }
            for (int[] d : dirs) {
                int nx = cx + d[0];
                int ny = cy + d[1];
                if (nx < 0 || ny < 0 || nx > maxX || ny > maxY) {
                    continue;
                }
                if (grid.isBlocked(nx, ny)) {
                    continue;
                }
                String key = cellKey(nx, ny);
                boolean goal = key.equals(goalKey);
                if (oneWay && !(cx == sx && cy == sy) && !goal
                        && !isDirectionAllowed(cx, cy, d[0], d[1])) {
                    continue;
                }
                if (avoidOccupied && !goal && grid.isOccupied(nx, ny)) {
                    continue;
                }
                int step = 1;
                if (!goal) {
                    if (grid.isOccupied(nx, ny)) {
                        step += 3;
                    }
                    if (reservations != null && !reservations.isFree(nx, ny, tick + g + 1, selfId)) {
                        step += 6;
                    }
                }
                int ng = g + step;
                if (ng >= gScore.getOrDefault(key, Integer.MAX_VALUE)) {
                    continue;
                }
                gScore.put(key, ng);
                parent.put(key, new int[]{cx, cy});
                long f = ng + manhattan(nx, ny, tx, ty);
                open.add(new long[]{f, ng, ((long) nx << 32) | (ny & 0xffffffffL), ng});
            }
        }
        return null;
    }

    private static int manhattan(int x1, int y1, int x2, int y2) {
        return Math.abs(x1 - x2) + Math.abs(y1 - y2);
    }

    /** 由 parent 链回溯出路径（不含起点，含终点） */
    public static List<int[]> buildPath(Map<String, int[]> parent, int sx, int sy, int tx, int ty) {
        List<int[]> cells = new ArrayList<>();
        int cx = tx;
        int cy = ty;
        while (!(cx == sx && cy == sy)) {
            cells.add(new int[]{cx, cy});
            int[] p = parent.get(cellKey(cx, cy));
            if (p == null) {
                return null;
            }
            cx = p[0];
            cy = p[1];
        }
        Collections.reverse(cells);
        return cells;
    }
}
