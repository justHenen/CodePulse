package com.codepulse.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.codepulse.entity.RepoProject;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/**
 * GitHub 仓库主表数据访问接口（{@code cp_repo_project}）。
 */
@Mapper
public interface RepoProjectMapper extends BaseMapper<RepoProject> {

    /**
     * 按主键加行级排他锁读取仓库记录（用于任务抢占冲突校验与蓝绿生效版本切换防并发覆盖）。
     *
     * @param id 仓库主键 ID
     * @return 仓库实体
     */
    @Select("""
            SELECT id, repo_key, repo_url, default_branch, active_commit_sha, active_index_job_id,
                   snapshot_object, indexed_file_count, indexed_chunk_count, status, last_error,
                   created_at, updated_at
            FROM cp_repo_project
            WHERE id = #{id}
            FOR UPDATE
            """)
    RepoProject selectByIdForUpdate(@Param("id") Long id);
}
