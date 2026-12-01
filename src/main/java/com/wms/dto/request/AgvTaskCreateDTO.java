package com.wms.dto.request;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.Data;
import java.time.LocalDateTime;

/**
 * WmsAgvTask 的请求体：只承载客户端可写字段；status/createTime/updateTime 由服务端决定，
 * 请求体里带这些字段会被 Jackson 忽略（T6 防篡改）。
 */
@Data
@JsonIgnoreProperties(ignoreUnknown = true)
public class AgvTaskCreateDTO {
    private Long id;
    private String taskNo;
    private String taskType;
    private String orderNo;
    private Long materialId;
    private Long fromLocationId;
    private Long toLocationId;
    private Integer priority;
    private Long agvId;
    private String errorMsg;
    private LocalDateTime startTime;
    private LocalDateTime pickTime;
    private LocalDateTime pickDoneTime;
    private LocalDateTime dropTime;
    private LocalDateTime dropDoneTime;
    private Integer emptyDistance;
    private Integer loadedDistance;
    private LocalDateTime finishTime;
}
