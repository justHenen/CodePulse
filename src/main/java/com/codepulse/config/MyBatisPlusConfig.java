package com.codepulse.config;

import org.mybatis.spring.annotation.MapperScan;
import org.springframework.context.annotation.Configuration;

/**
 * MyBatis-Plus 持久层配置类。
 * <p>
 * 将 {@code @MapperScan} 独立声明在配置类而非主启动类上，确保 {@code @WebMvcTest} 等切片测试
 * 无需加载 MyBatis {@code SqlSessionFactory} 即可快速运行。
 */
@Configuration
@MapperScan("com.codepulse.mapper")
public class MyBatisPlusConfig {
}
