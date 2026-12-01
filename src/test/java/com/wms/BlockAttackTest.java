package com.wms;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.wms.entity.WmsAgvTask;
import com.wms.service.WmsAgvTaskService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * M10：BlockAttackInnerInterceptor 拦截无 where 条件的全表 update。
 */
@SpringBootTest
@ActiveProfiles("it")
@org.junit.jupiter.api.condition.EnabledIfSystemProperty(named = "wms.it", matches = "true")
class BlockAttackTest {

    @Autowired
    private WmsAgvTaskService taskService;

    @Test
    @DisplayName("B1 无 where 的全表 update 被拦截")
    void fullTableUpdateIsBlocked() {
        assertThrows(Exception.class, () ->
                taskService.getBaseMapper().update(null,
                        Wrappers.<WmsAgvTask>lambdaUpdate().set(WmsAgvTask::getErrorMsg, "blocked")));
    }
}
