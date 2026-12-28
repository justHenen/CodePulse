package com.codepulse.dto;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 代码库混合检索与架构问答请求体。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ArchitectureQaRequest {

    @NotNull(message = "repoId 不能为空")
    private Long repoId;

    @NotBlank(message = "提问内容不能为空")
    @Size(max = 2000, message = "提问内容不能超过 2000 字符")
    private String question;

    @Size(max = 64, message = "commitSha 长度非法")
    private String commitSha;

    @Size(max = 32, message = "language 长度非法")
    private String language;

    @Min(value = 1, message = "topK 最小为 1")
    @Max(value = 20, message = "topK 最大为 20")
    private Integer topK;
}
