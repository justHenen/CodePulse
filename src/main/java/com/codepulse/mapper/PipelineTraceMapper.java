package com.codepulse.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.codepulse.entity.PipelineTrace;
import org.apache.ibatis.annotations.Mapper;

/**
 * 全链路异步观测 Trace 表数据访问接口（{@code cp_pipeline_trace}）。
 */
@Mapper
public interface PipelineTraceMapper extends BaseMapper<PipelineTrace> {
}
