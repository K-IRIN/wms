package com.wms;

import com.wms.entity.WmsAgvTask;
import com.wms.service.WmsAgvTaskService;
import com.wms.service.agv.AgvRecoveryRunner;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.*;

/**
 * M10：启动恢复的最小验证——把在途任务重置为待分配并释放 AGV。
 */
@SpringBootTest
@ActiveProfiles("it")
@org.junit.jupiter.api.condition.EnabledIfSystemProperty(named = "wms.it", matches = "true")
class RecoveryTest {

    @Autowired
    private WmsAgvTaskService taskService;

    @Autowired
    private AgvRecoveryRunner recoveryRunner;

    @Test
    @DisplayName("R1 在途任务在启动恢复时回到待分配并清空车辆")
    void inFlightTaskIsRecycled() throws Exception {
        WmsAgvTask task = new WmsAgvTask();
        task.setTaskNo("REC-" + System.currentTimeMillis());
        task.setTaskType("恢复测试");
        task.setStatus(3);
        task.setAgvId(1L);
        task.setPriority(0);
        task.setFromLocationId(4L);
        task.setToLocationId(30L);
        task.setStartTime(LocalDateTime.now());
        taskService.save(task);

        recoveryRunner.run(null);

        WmsAgvTask after = taskService.getById(task.getId());
        assertEquals(0, after.getStatus(), "在途任务应回到待分配");
        assertNull(after.getAgvId(), "恢复后应释放 AGV");
        assertNotNull(after.getErrorMsg(), "应记录恢复原因");
        assertTrue(after.getErrorMsg().contains("服务重启"), "恢复原因应可读：" + after.getErrorMsg());
        assertNull(after.getStartTime(), "计时字段应清空，便于重派后重新计时");

        taskService.removeById(task.getId());
    }
}
