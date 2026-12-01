package com.wms.service.agv;

import com.wms.entity.WmsAgvDevice;
import com.wms.entity.WmsAgvTask;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * 模拟传输层：不连接任何外部设备，指令只记日志，车辆运动仍由
 * {@code AgvEngineService} 的 1 Hz tick 推进（即原有行为，不额外推送，避免与引擎重复广播）。
 */
@Slf4j
@Component
@ConditionalOnProperty(name = "wms.agv.transport", havingValue = "simulator", matchIfMissing = true)
public class SimulatorTransport implements AgvTransport {

    @Override
    public void dispatch(WmsAgvTask task, WmsAgvDevice device) {
        log.debug("模拟下发：task={} agv={} from={} to={}",
                task.getTaskNo(), device.getAgvCode(), task.getFromLocationId(), task.getToLocationId());
    }

    @Override
    public void onDeviceStatus(WmsAgvDevice device) {
        // 模拟层状态已在库与前端，无需额外回传；保留钩子便于替换真实传输层
        log.trace("设备状态：agv={} status={} battery={} pos=({},{})",
                device.getAgvCode(), device.getStatus(), device.getBattery(),
                device.getPosX(), device.getPosY());
    }

    @Override
    public boolean online(Long deviceId) {
        return true;
    }
}
