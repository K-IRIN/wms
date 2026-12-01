package com.wms.dto.request;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.Data;

/**
 * WmsMaterialCategory 的请求体：只承载客户端可写字段；status/createTime/updateTime 由服务端决定，
 * 请求体里带这些字段会被 Jackson 忽略（T6 防篡改）。
 */
@Data
@JsonIgnoreProperties(ignoreUnknown = true)
public class MaterialCategoryDTO {
    private Long id;
    private Long parentId;
    private String categoryName;
    private Integer sort;
}
