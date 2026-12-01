package com.wms.service.agv;

import com.wms.entity.WmsAgvDevice;
import com.wms.entity.WmsAgvTask;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * TCP 传输层骨架：真实车辆通过 TCP 长连接收发报文时启用。
 *
 * <p>本轮不引入网络依赖（单机可运行红线），只保留接入点；报文格式与握手见
 * {@code docs/设备通信接口.md}。启用方式：{@code wms.agv.transport=tcp}。</p>
 */
@Component
@ConditionalOnProperty(name = "wms.agv.transport", havingValue = "tcp")
public class TcpTransport implements AgvTransport {

    @Override
    public void dispatch(WmsAgvTask task, WmsAgvDevice device) {
        throw new UnsupportedOperationException("TCP 传输层尚未接入，接入步骤见 docs/设备通信接口.md");
    }

    @Override
    public void onDeviceStatus(WmsAgvDevice device) {
        throw new UnsupportedOperationException("TCP 传输层尚未接入，接入步骤见 docs/设备通信接口.md");
    }

    @Override
    public boolean online(Long deviceId) {
        return false;
    }
}
