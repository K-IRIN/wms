package com.wms.agv;

import com.wms.service.agv.AgvDispatchPolicy;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

class DispatchPolicyTest {

    private static AgvDispatchPolicy.Candidate c(long id, String dock, int priority) {
        return new AgvDispatchPolicy.Candidate(id, dock, priority, 0);
    }

    @Test
    @DisplayName("同一门超过每门上限的任务被留下")
    void capsPerDock() {
        Map<String, Integer> load = new HashMap<>();
        List<AgvDispatchPolicy.Candidate> list = List.of(c(1, "0,1", 9), c(2, "0,1", 8), c(3, "0,1", 7));
        List<Long> released = AgvDispatchPolicy.select(list, load, 2, 10);
        assertEquals(List.of(1L, 2L), released);
    }

    @Test
    @DisplayName("在途数计入门容量")
    void countsInflight() {
        Map<String, Integer> load = new HashMap<>();
        load.put("0,1", 2);
        List<AgvDispatchPolicy.Candidate> list = List.of(c(1, "0,1", 9), c(2, "7,1", 8));
        assertEquals(List.of(2L), AgvDispatchPolicy.select(list, load, 2, 10));
    }

    @Test
    @DisplayName("全局单 tick 放行上限生效")
    void capsGlobal() {
        Map<String, Integer> load = new HashMap<>();
        List<AgvDispatchPolicy.Candidate> list = List.of(
                c(1, "0,1", 9), c(2, "4,1", 8), c(3, "8,1", 7), c(4, "12,1", 6));
        assertEquals(List.of(1L, 2L), AgvDispatchPolicy.select(list, load, 2, 2));
    }
}
