package com.wms.service.agv;

import com.wms.entity.WmsAgvDevice;
import com.wms.entity.WmsAgvTask;

/**
 * 设备通信接口层（开题报告 §三(五)）。
 *
 * <p>以“下发任务 / 接收状态”两个方法为界，把调度引擎与“车怎么收到指令、状态怎么回来”解耦：
 * 当前实现是 {@link SimulatorTransport}（纯软件模拟，1 Hz tick 自行推进），
 * 将来接真实车辆时替换为 {@code TcpTransport} / {@code MqttTransport}，引擎代码不用动。</p>
 *
 * <p>接入约定见 {@code docs/设备通信接口.md}。</p>
 */
public interface AgvTransport {

    /** 把一条已派发的任务指令下发给指定车辆（模拟层为广播 + 本地状态机推进）。 */
    void dispatch(WmsAgvTask task, WmsAgvDevice device);

    /** 车辆状态已更新（位置/电量/运行态落库后回调），供真实传输层回传或做一致性校验。 */
    void onDeviceStatus(WmsAgvDevice device);

    /** 该车辆当前是否在线（模拟层恒 true；真实传输层按心跳判断）。 */
    boolean online(Long deviceId);
}
