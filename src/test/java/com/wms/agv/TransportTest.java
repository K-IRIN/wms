package com.wms.agv;

import com.wms.entity.WmsAgvDevice;
import com.wms.entity.WmsAgvTask;
import com.wms.service.agv.AgvTransport;
import com.wms.service.agv.MqttTransport;
import com.wms.service.agv.SimulatorTransport;
import com.wms.service.agv.TcpTransport;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M6.2 设备通信接口层：模拟层行为不变、真实层只留接入点（不引依赖）。
 */
class TransportTest {

    private static WmsAgvTask task() {
        WmsAgvTask t = new WmsAgvTask();
        t.setId(1L);
        t.setTaskNo("AGVT-TEST");
        t.setFromLocationId(4L);
        t.setToLocationId(30L);
        return t;
    }

    private static WmsAgvDevice device() {
        WmsAgvDevice d = new WmsAgvDevice();
        d.setId(1L);
        d.setAgvCode("AGV-01");
        d.setStatus(0);
        d.setBattery(100);
        d.setPosX(2);
        d.setPosY(11);
        return d;
    }

    @Test
    void simulatorDispatchAndStatusAreNoOps() {
        AgvTransport transport = new SimulatorTransport();
        assertDoesNotThrow(() -> transport.dispatch(task(), device()));
        assertDoesNotThrow(() -> transport.onDeviceStatus(device()));
        assertTrue(transport.online(1L), "模拟层车辆恒在线");
    }

    @Test
    void tcpTransportIsReservedButNotImplemented() {
        AgvTransport transport = new TcpTransport();
        UnsupportedOperationException e =
                assertThrows(UnsupportedOperationException.class, () -> transport.dispatch(task(), device()));
        assertTrue(e.getMessage().contains("docs/设备通信接口.md"));
        assertFalse(transport.online(1L));
    }

    @Test
    void mqttTransportIsReservedButNotImplemented() {
        AgvTransport transport = new MqttTransport();
        UnsupportedOperationException e =
                assertThrows(UnsupportedOperationException.class, () -> transport.onDeviceStatus(device()));
        assertTrue(e.getMessage().contains("docs/设备通信接口.md"));
        assertFalse(transport.online(1L));
    }
}
