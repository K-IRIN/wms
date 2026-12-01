package com.wms.dto.request;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.Data;
import java.math.BigDecimal;

/**
 * WmsAgvDevice 的请求体：只承载客户端可写字段；status/createTime/updateTime 由服务端决定，
 * 请求体里带这些字段会被 Jackson 忽略（T6 防篡改）。
 */
@Data
@JsonIgnoreProperties(ignoreUnknown = true)
public class AgvDeviceDTO {
    private Long id;
    private String agvCode;
    private String agvName;
    private BigDecimal maxLoad;
    private BigDecimal speed;
    private Integer battery;
    private Integer enabled;
    private Integer posX;
    private Integer posY;
    private Integer homeX;
    private Integer homeY;
    private String remark;
}
