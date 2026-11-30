package com.wms.service.agv;

import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.List;

/**
 * 批量任务分配器（阶段 9.6b）。
 *
 * <p>旧策略按“优先级逐条 + 曼哈顿距离最近空闲车”贪心；本类改为：
 * <ol>
 *   <li>用 BFS 算“车到取货点”的真实可走距离（绕过封锁、尊重网格边界），曼哈顿距离会低估绕障代价；</li>
 *   <li>对本轮所有（任务 × 车）代价矩阵做匈牙利匹配，得到总代价最小的整体分配，避免“先到的单抢走最近车、后到的单无车可用”。</li>
 * </ol>
 * 纯函数，不依赖 Spring / DB，便于单测。
 */
public final class AgvAssigner {

    /** 距离上限：超过即视为不可达（与寻路网格上限一致） */
    private static final int UNREACHABLE = 1_000_000;

    private AgvAssigner() {
    }

    /** BFS 真实步数（四邻接、不区分方向）；不可达返回 {@link #UNREACHABLE}。忽略动态占用（任务分配阶段还没有路径） */
    public static int distance(AgvGridView grid, int sx, int sy, int tx, int ty) {
        return distance(grid, sx, sy, tx, ty, false);
    }

    /**
     * BFS 真实步数；{@code oneWay=true} 时与寻路器使用同一套单向规则，
     * 否则代价矩阵会低估“绕环流”的真实距离，批量匹配反而选到更差的组合。
     */
    public static int distance(AgvGridView grid, int sx, int sy, int tx, int ty, boolean oneWay) {
        if (sx == tx && sy == ty) {
            return 0;
        }
        int maxX = Math.min(AgvPathPlanner.GRID_LIMIT, Math.max(Math.max(grid.maxX(), tx), sx));
        int maxY = Math.min(AgvPathPlanner.GRID_LIMIT, Math.max(Math.max(grid.maxY(), ty), sy));
        boolean[][] seen = new boolean[maxX + 1][maxY + 1];
        ArrayDeque<int[]> queue = new ArrayDeque<>();
        queue.add(new int[]{sx, sy, 0});
        seen[sx][sy] = true;
        int[][] dirs = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};
        while (!queue.isEmpty()) {
            int[] cur = queue.poll();
            for (int[] d : dirs) {
                int nx = cur[0] + d[0];
                int ny = cur[1] + d[1];
                if (nx < 0 || ny < 0 || nx > maxX || ny > maxY || seen[nx][ny]) {
                    continue;
                }
                if (grid.isBlocked(nx, ny)) {
                    continue;
                }
                // 与寻路器一致：起点与终点格豁免方向限制，中间每一步都必须顺行
                boolean goal = nx == tx && ny == ty;
                if (oneWay && !(cur[0] == sx && cur[1] == sy) && !goal
                        && !AgvPathPlanner.isDirectionAllowed(cur[0], cur[1], d[0], d[1])) {
                    continue;
                }
                if (nx == tx && ny == ty) {
                    return cur[2] + 1;
                }
                seen[nx][ny] = true;
                queue.add(new int[]{nx, ny, cur[2] + 1});
            }
        }
        return UNREACHABLE;
    }

    /**
     * 批量分配。
     *
     * @param starts 每台空闲车的位置 [x, y]
     * @param targets 每个待分配任务的取货点 [x, y]
     * @return 长度 = targets.size() 的数组，第 i 项是分给它的车下标；无车可分配给 -1
     */
    public static int[] assign(AgvGridView grid, List<int[]> starts, List<int[]> targets) {
        return assign(grid, starts, targets, true);
    }

    /** @param oneWay 距离是否按单向环流计算；batch 策略应传 true，与 findPathOneWay 保持一致 */
    public static int[] assign(AgvGridView grid, List<int[]> starts, List<int[]> targets, boolean oneWay) {
        int n = targets.size();
        int m = starts.size();
        int[] result = new int[n];
        Arrays.fill(result, -1);
        if (n == 0 || m == 0) {
            return result;
        }
        // 任务数 > 车数时补“虚拟车”列（代价为不可达），匹配到虚拟列即视作本轮不派
        int cols = Math.max(n, m);
        int[][] cost = new int[n][cols];
        for (int i = 0; i < n; i++) {
            for (int j = 0; j < cols; j++) {
                cost[i][j] = j < m
                        ? distance(grid, starts.get(j)[0], starts.get(j)[1],
                                targets.get(i)[0], targets.get(i)[1], oneWay)
                        : UNREACHABLE;
            }
        }
        int[] match = solve(cost);
        for (int i = 0; i < n; i++) {
            int j = match[i];
            result[i] = (j >= 0 && j < m && cost[i][j] < UNREACHABLE / 2) ? j : -1;
        }
        return result;
    }

    /**
     * 匈牙利算法（n 行 ≤ m 列，最小代价完美匹配）。
     * 经典 O(n²m) 势能实现；不可达用大常数，保证不会被选中（除非别无选择）。
     */
    public static int[] solve(int[][] cost) {
        int n = cost.length;
        if (n == 0) {
            return new int[0];
        }
        int m = cost[0].length;
        if (m < n) {
            throw new IllegalArgumentException("匈牙利算法要求列数不少于行数");
        }
        final int INF = Integer.MAX_VALUE / 4;
        int[] u = new int[n + 1];
        int[] v = new int[m + 1];
        int[] p = new int[m + 1];
        int[] way = new int[m + 1];
        for (int i = 1; i <= n; i++) {
            p[0] = i;
            int j0 = 0;
            int[] minv = new int[m + 1];
            Arrays.fill(minv, INF);
            boolean[] used = new boolean[m + 1];
            do {
                used[j0] = true;
                int i0 = p[j0];
                int delta = INF;
                int j1 = 0;
                for (int j = 1; j <= m; j++) {
                    if (used[j]) {
                        continue;
                    }
                    int cur = cost[i0 - 1][j - 1] - u[i0] - v[j];
                    if (cur < minv[j]) {
                        minv[j] = cur;
                        way[j] = j0;
                    }
                    if (minv[j] < delta) {
                        delta = minv[j];
                        j1 = j;
                    }
                }
                for (int j = 0; j <= m; j++) {
                    if (used[j]) {
                        u[p[j]] += delta;
                        v[j] -= delta;
                    } else {
                        minv[j] -= delta;
                    }
                }
                j0 = j1;
            } while (p[j0] != 0);
            do {
                int j1 = way[j0];
                p[j0] = p[j1];
                j0 = j1;
            } while (j0 != 0);
        }
        int[] match = new int[n];
        Arrays.fill(match, -1);
        for (int j = 1; j <= m; j++) {
            if (p[j] != 0 && p[j] <= n) {
                match[p[j] - 1] = j - 1;
            }
        }
        return match;
    }
}
