package com.codepulse.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/**
 * 仓库详情与最近异步索引任务历史视图对象。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class RepoDetailVO {

    /**
     * 仓库元数据与当前生效版本摘要。
     */
    private RepoProjectVO repo;

    /**
     * 最近 10 次索引任务记录（按创建时间倒序）。
     */
    private List<IndexJobVO> recentJobs;
}
