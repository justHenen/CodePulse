package com.codepulse.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * CodePulse 应用核心配置属性载体（绑定 {@code codepulse.*} 前缀）。
 */
@Data
@Component
@ConfigurationProperties(prefix = "codepulse")
public class CodePulseProperties {

    /**
     * 应用展示名称。
     */
    private String name = "CodePulse";

    /**
     * 应用当前版本号。
     */
    private String version = "0.1.0-M4";

    /**
     * JGit 浅克隆仓库的本地工作根目录。
     */
    private String workspaceDir = "./work/repos";

    /**
     * GitHub 远程访问配置节（向后兼容已有配置键）。
     */
    private GitHub github = new GitHub();

    /**
     * 代码托管平台扩展与防 SSRF 主机白名单配置节。
     */
    private Hosting hosting = new Hosting();

    /**
     * 注册登录与 Redis Session Cookie 鉴权配置节。
     */
    private Auth auth = new Auth();

    /**
     * 分布式令牌桶限流与每日 AI 额度保险丝配置节。
     */
    private RateLimit rateLimit = new RateLimit();

    /**
     * MySQL SKIP LOCKED 持久化租约队列与 Worker 调度配置节。
     */
    private Queue queue = new Queue();

    /**
     * 僵死异步任务定时巡检补偿配置节。
     */
    private Recovery recovery = new Recovery();

    /**
     * 上游大模型与向量化并发信号量配置节。
     */
    private Concurrency concurrency = new Concurrency();

    /**
     * GitHub API 与克隆凭证配置。
     */
    @Data
    public static class GitHub {

        /**
         * GitHub REST API 基础地址（默认 {@code https://api.github.com}）。
         */
        private String apiBaseUrl = "https://api.github.com";

        /**
         * 可选 GitHub Personal Access Token（用于提升 API 限额与读取授权私有仓库）。
         */
        private String token = "";

        /**
         * JGit 浅克隆与远程探测网络超时时间（秒）。
         */
        private int cloneTimeoutSeconds = 120;

        /**
         * 单次索引允许扫描的最大源码文件数量（防止超大仓库耗尽内存）。
         */
        private int maxFiles = 2000;

        /**
         * 允许解析的单源码文件最大字节数（默认 512KB）。
         */
        private long maxFileSizeBytes = 512L * 1024L;

        /**
         * 可选服务端出口 HTTP 代理地址（如 {@code http://127.0.0.1:7890}，仅由服务端配置，不接受客户端入参）。
         */
        private String proxyUrl = "";
    }

    /**
     * 可配置代码托管平台主机白名单配置节（解决内网自建托管与防 SSRF 的安全矛盾）。
     */
    @Data
    public static class Hosting {

        /**
         * 管理员配置白名单主机清单（默认仅放行公网 {@code github.com}）。
         */
        private List<AllowedHostRule> allowedHosts = defaultAllowedHosts();

        private static List<AllowedHostRule> defaultAllowedHosts() {
            List<AllowedHostRule> defaults = new ArrayList<>();
            AllowedHostRule github = new AllowedHostRule();
            github.setHost("github.com");
            github.setPlatform("github");
            github.setApiBaseUrl("https://api.github.com");
            github.setAllowPrivateNetwork(false);
            github.setAllowHttp(false);
            defaults.add(github);
            return defaults;
        }
    }

    /**
     * 单条代码托管平台主机白名单规则。
     */
    @Data
    public static class AllowedHostRule {

        /**
         * 精确允许的主机名（如 {@code github.com} 或内网 {@code git.corp.internal}，不可为通配符或裸云元数据 IP）。
         */
        private String host = "";

        /**
         * 归属托管平台标识（如 {@code github}，与 {@code CodeHostingProvider#platformId()} 对应）。
         */
        private String platform = "github";

        /**
         * 可选对应的 REST API 基础地址（留空时回退平台默认 API 地址）。
         */
        private String apiBaseUrl = "";

        /**
         * 是否显式允许该白名单域名解析到内网私有网段（默认 {@code false}；云元数据地址 {@code 169.254.169.254} 永远硬禁止）。
         */
        private boolean allowPrivateNetwork = false;

        /**
         * 是否允许非 HTTPS 的 HTTP 协议（默认 {@code false}，仅限受控内网场景由管理员显式开启）。
         */
        private boolean allowHttp = false;
    }

    /**
     * 基于 Redis Session + HttpOnly Cookie 的登录鉴权配置节。
     */
    @Data
    public static class Auth {

        /**
         * 是否启用登录鉴权拦截（默认 {@code true}，遵循 Fail-Closed 原则）。
         */
        private boolean enabled = true;

        /**
         * 是否允许开放自助注册新账号（默认 {@code true}，生产可随时关闭开放注册）。
         */
        private boolean allowRegister = true;

        /**
         * Session Cookie 名称。
         */
        private String cookieName = "CP_SESSION";

        /**
         * 是否标记 Cookie 为 {@code Secure}（HTTPS 生产部署建议开启，本机 HTTP 调试默认 {@code false}）。
         */
        private boolean cookieSecure = false;

        /**
         * 会话过期时间（小时，访问受保护接口时自动滑动续期）。
         */
        private long sessionTtlHours = 24L;

        /**
         * 是否对写操作开启 {@code Origin/Referer} 同源防 CSRF 校验（默认 {@code true}）。
         */
        private boolean sameOriginCheck = true;
    }

    /**
     * 分布式令牌桶限流与每日 AI 预算保险丝配置节。
     */
    @Data
    public static class RateLimit {

        /**
         * 是否启用限流与每日 AI 预算配额防护（默认 {@code true}）。
         */
        private boolean enabled = true;

        /**
         * 单 IP 每小时允许注册的最大次数（防止脚本批量刷号）。
         */
        private long registerPerIpPerHour = 5L;

        /**
         * 单 IP 每分钟允许登录的最大次数（防止密码爆破）。
         */
        private long loginPerIpPerMinute = 15L;

        /**
         * 单用户每分钟普通读接口请求上限。
         */
        private long readPerUserPerMinute = 120L;

        /**
         * 单用户每分钟提交仓库索引请求上限。
         */
        private long indexSubmitPerUserPerMinute = 6L;

        /**
         * 单用户每分钟提交 PR 审查请求上限。
         */
        private long prSubmitPerUserPerMinute = 6L;

        /**
         * 单用户每分钟流式架构问答请求上限。
         */
        private long qaStreamPerUserPerMinute = 12L;

        /**
         * 单用户每日允许触发 AI 调用（问答 / PR 审查 / 仓库索引）的最大次数。
         */
        private long dailyAiQuotaPerUser = 80L;

        /**
         * 系统级每日总 AI 调用上限“总保险丝”（防止异常流量或脚本刷爆上游模型余额）。
         */
        private long dailyAiQuotaGlobal = 1000L;
    }

    /**
     * MySQL SKIP LOCKED 持久化租约队列、心跳与优雅停机配置节。
     */
    @Data
    public static class Queue {

        /**
         * 是否启用后台租约任务调度器（默认 {@code true}，Web 切片测试可关闭）。
         */
        private boolean enabled = true;

        /**
         * 后台兜底轮询扫描间隔（毫秒，默认 2 秒；正常场景由 Redis Pub/Sub 毫秒级唤醒）。
         */
        private long pollIntervalMs = 2_000L;

        /**
         * 单次租约有效期（秒，默认 60 秒，心跳定期续期）。
         */
        private int leaseSeconds = 60;

        /**
         * 活跃任务租约心跳续期间隔（毫秒，默认 15 秒）。
         */
        private long heartbeatIntervalMs = 15_000L;

        /**
         * 单任务最大抢占执行次数（防毒丸任务无限重入，默认 2 次）。
         */
        private int maxAttempts = 2;

        /**
         * 同仓库同 Commit 发生并发执行冲突时的退避延后秒数（避免队头活锁，默认 10 秒）。
         */
        private int conflictBackoffSeconds = 10;

        /**
         * 仓库索引异步 Worker 并发槽位数（默认 2）。
         */
        private int indexConcurrency = 2;

        /**
         * PR 智能审查异步 Worker 并发槽位数（默认 3）。
         */
        private int prReviewConcurrency = 3;

        /**
         * 单次仓库索引任务最大允许执行时长（秒，默认 600 秒；超期直接 CAS 标记超时失败并中断）。
         */
        private long indexMaxExecutionSeconds = 600L;

        /**
         * 单次 PR 审查任务最大允许执行时长（秒，默认 960 秒，须大于索引上限加审查余量）。
         */
        private long prReviewMaxExecutionSeconds = 960L;

        /**
         * 优雅停机等待在途 Worker 收尾的最大时长（秒，默认 30 秒；超时未完结任务无损放回队列且不扣重试次数）。
         */
        private long shutdownAwaitSeconds = 30L;
    }

    /**
     * 僵死中间态异步任务定时巡检回收配置节。
     */
    @Data
    public static class Recovery {

        /**
         * 是否启用僵死任务定时巡检补偿（默认 {@code true}）。
         */
        private boolean enabled = true;

        /**
         * 巡检间隔（毫秒，默认 30 秒）。
         */
        private long fixedDelayMs = 30_000L;

        /**
         * 判定长期滞留 QUEUED 任务为僵死状态的最小等待时长（分钟）。
         */
        private int staleMinutes = 15;
    }

    /**
     * 上游大模型与批量向量化并发信号量配置节。
     */
    @Data
    public static class Concurrency {

        /**
         * 在线主推理模型（架构问答流式生成 + PR Agent 审查）最大并发许可数。
         */
        private int llmMaxConcurrent = 4;

        /**
         * 等待获取 LLM 并发许可的最大时长（秒），超时返回 429 提示排队繁忙。
         */
        private long llmAcquireTimeoutSeconds = 15L;

        /**
         * 离线/索引 Embedding 批量向量化最大并发许可数（与在线 LLM 通道物理隔离）。
         */
        private int embeddingMaxConcurrent = 2;

        /**
         * 等待获取 Embedding 并发许可的最大时长（秒）。
         */
        private long embeddingAcquireTimeoutSeconds = 60L;
    }
}
