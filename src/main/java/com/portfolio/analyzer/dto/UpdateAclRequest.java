package com.portfolio.analyzer.dto;

import jakarta.validation.constraints.NotNull;

import java.util.Set;

/**
 * 更新文档授权组请求 DTO
 */
public record UpdateAclRequest(
        @NotNull(message = "aclGroups不能为空")
        Set<String> aclGroups
) {
}
