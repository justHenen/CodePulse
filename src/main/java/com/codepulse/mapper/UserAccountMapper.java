package com.codepulse.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.codepulse.entity.UserAccount;
import org.apache.ibatis.annotations.Mapper;

/**
 * 平台用户账号表 {@code cp_user_account} 持久层映射接口。
 */
@Mapper
public interface UserAccountMapper extends BaseMapper<UserAccount> {
}
