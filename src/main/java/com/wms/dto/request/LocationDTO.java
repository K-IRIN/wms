package com.wms.dto.request;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.Data;
import java.math.BigDecimal;

/**
 * WmsLocation 的请求体：只承载客户端可写字段；status/createTime/updateTime 由服务端决定，
 * 请求体里带这些字段会被 Jackson 忽略（T6 防篡改）。
 */
@Data
@JsonIgnoreProperties(ignoreUnknown = true)
public class LocationDTO {
    private Long id;
    private Long areaId;
    private String locationCode;
    private BigDecimal capacity;
    private String goodsType;
    private String remark;
    private Integer posX;
    private Integer posY;
}
