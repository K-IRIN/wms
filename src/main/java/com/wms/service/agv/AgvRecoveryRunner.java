package com.wms.service.agv;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.wms.entity.WmsAgvDevice;
import com.wms.entity.WmsAgvTask;
import com.wms.service.WmsAgvDeviceService;
import com.wms.service.WmsAgvTaskService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * M10 启动恢复（最小版）：
 *
 * <p>进程被 kill -9 / 断电后，库里的任务会停在“前往取货..返回待命”等中间态、AGV 停在“运行中”，
 * 而内存中的路径与预约已丢失。启动时把在途任务重置为待分配并释放车辆，避免出现
 * “永久 RUNNING 但无车”的幽灵任务。</p>
 *
 * <p>本版不重建路径（重建列为后续增强）：任务回到待分配后会由引擎重新派车、重新规划。</p>
 */
@Slf4j
@Component
@Order(1)
@RequiredArgsConstructor
public class AgvRecoveryRunner implements ApplicationRunner {

    private static final int TASK_PENDING = 0;
    private static final int AGV_IDLE = 0;
    private static final int AGV_RUNNING = 1;

    private final WmsAgvTaskService taskService;
    private final WmsAgvDeviceService deviceService;
    private final PathRegistry pathRegistry;
    private final AgvReservationTable reservations;
    private final AgvTaskLifecycle lifecycle;

    @Override
    @Transactional
    public void run(ApplicationArguments args) {
        // 1) 在途任务（1..5）重置为待分配，并清空时间戳，保证重派后计时口径正确
        int tasks = taskService.getBaseMapper().update(null,
                Wrappers.<WmsAgvTask>lambdaUpdate()
                        .between(WmsAgvTask::getStatus, 1, 5)
                        .set(WmsAgvTask::getStatus, TASK_PENDING)
                        .set(WmsAgvTask::getAgvId, null)
                        .set(WmsAgvTask::getErrorMsg, "服务重启，任务已回收重排")
                        .set(WmsAgvTask::getStartTime, null)
                        .set(WmsAgvTask::getPickTime, null)
                        .set(WmsAgvTask::getPickDoneTime, null)
                        .set(WmsAgvTask::getDropTime, null)
                        .set(WmsAgvTask::getDropDoneTime, null));

        // 2) 运行中的 AGV 复位为空闲（充电中的保持充电）
        int agvs = deviceService.getBaseMapper().update(null,
                Wrappers.<WmsAgvDevice>lambdaUpdate()
                        .eq(WmsAgvDevice::getStatus, AGV_RUNNING)
                        .set(WmsAgvDevice::getStatus, AGV_IDLE));

        // 3) 清空内存中的路径/预约/计时，避免带着旧快照继续跑
        pathRegistry.clearAll();
        reservations.clear();
        lifecycle.resetRuntimeState();

        if (tasks > 0 || agvs > 0) {
            log.warn("启动恢复：重置在途任务 {} 条，复位运行中 AGV {} 台", tasks, agvs);
        } else {
            log.info("启动恢复：无残留任务与运行中 AGV");
        }
    }
}
