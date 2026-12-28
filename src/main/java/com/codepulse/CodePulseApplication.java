package com.codepulse;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * CodePulse 应用主启动类。
 * <p>
 * 负责启动 Spring Boot 3 内嵌容器并自动扫描 {@code com.codepulse} 根包及其子包下的全部业务组件，
 * 同时开启僵死异步任务定时巡检调度支持。
 */
@EnableScheduling
@SpringBootApplication
public class CodePulseApplication {

    /**
     * 应用入口方法。
     *
     * @param args 命令行启动参数
     */
    public static void main(String[] args) {
        SpringApplication.run(CodePulseApplication.class, args);
    }
}
