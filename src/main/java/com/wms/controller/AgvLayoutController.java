package com.wms.controller;

import com.wms.common.Result;
import com.wms.service.agv.AgvLayout;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 布局 v2 拓扑查询（M2）：前端地图按格子类型着色，不硬编码坐标。
 */
@RestController
@RequestMapping("/agv/layout")
@RequiredArgsConstructor
public class AgvLayoutController {

    private final AgvLayout layout;

    @GetMapping
    public Result<java.util.Map<String, Object>> info() {
        return Result.ok(layout.info());
    }
}
