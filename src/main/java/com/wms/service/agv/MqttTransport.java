package com.wms.service.agv;

import com.wms.entity.WmsAgvDevice;
import com.wms.entity.WmsAgvTask;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * MQTT 传输层骨架：真实车辆通过 MQTT Broker 收发报文时启用。
 *
 * <p>本轮不引入 Broker 客户端依赖（单机可运行红线），只保留接入点；主题与载荷约定见
 * {@code docs/设备通信接口.md}。启用方式：{@code wms.agv.transport=mqtt}。</p>
 */
@Component
@ConditionalOnProperty(name = "wms.agv.transport", havingValue = "mqtt")
public class MqttTransport implements AgvTransport {

    @Override
    public void dispatch(WmsAgvTask task, WmsAgvDevice device) {
        throw new UnsupportedOperationException("MQTT 传输层尚未接入，接入步骤见 docs/设备通信接口.md");
    }

    @Override
    public void onDeviceStatus(WmsAgvDevice device) {
        throw new UnsupportedOperationException("MQTT 传输层尚未接入，接入步骤见 docs/设备通信接口.md");
    }

    @Override
    public boolean online(Long deviceId) {
        return false;
    }
}
