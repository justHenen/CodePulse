package com.codepulse.service.eval;

import com.codepulse.enums.ReviewDimension;
import com.codepulse.enums.ReviewSeverity;
import com.codepulse.service.review.GitHubPrClient;
import com.codepulse.service.review.PrContextEnricher;

import java.util.List;

/**
 * 合成缺陷样本集（30 项手工构造样本）。
 * <p>
 * <strong>定位说明</strong>：本类<strong>仅用于 Diff 解析与评审编排流程的离线回归测试</strong>（参见
 * {@link TraceAndDefectEvalServiceTest}）。由于手工注入的上下文与注释存在明显的答案泄漏，且采用关键词匹配，
 * <strong>不得将本类数据用作模型或 Agent 真实审查效果指标</strong>。
 * 真实 PR 审查效果评测请使用基于开源仓库真实提交构造的数据集与运行器（{@code src/test/resources/eval/dataset.json}
 * 与 {@link PrReviewLiveEvalTest}，详见 {@code docs/EVAL.md}）。
 */
public class GoldenDefectDataset {

    /**
     * 当前黄金评测集版本号。
     */
    public static final String DATASET_VERSION = "v2.0-golden-30";

    /**
     * 获取全部 30 道缺陷注入黄金评测用例。
     *
     * @return 不可变黄金用例列表
     */
    public List<GoldenDefectCase> getAllCases() {
        return List.of(
                // === 并发与事务（10 题）===
                buildSelfInvocationTxCase(),
                buildThreadLocalLeakCase(),
                buildLongTxExternalIoCase(),
                buildNonPublicTxCase(),
                buildCheckedExceptionNoRollbackCase(),
                buildRedisLockUnlockWithoutOwnerCase(),
                buildRedisLockNoTtlCase(),
                buildHashMapConcurrentWriteCase(),
                buildStaticSimpleDateFormatCase(),
                buildDclMissingVolatileCase(),
                // === 安全（10 题）===
                buildPathTraversalCase(),
                buildSsrfCase(),
                buildSqlInjectionCase(),
                buildHardcodedSecretCase(),
                buildCommandInjectionCase(),
                buildXxeCase(),
                buildUnsafeDeserializationCase(),
                buildIdorCrossFileCase(),
                buildSensitiveLogLeakCase(),
                buildCorsWildcardCredentialsCase(),
                // === 性能与工程稳定性（10 题）===
                buildNPlusOneCase(),
                buildUnboundedThreadPoolCase(),
                buildUnclosedStreamLeakCase(),
                buildRedisKeysBlockingCase(),
                buildUnboundedQueueOomCase(),
                buildAsyncDefaultExecutorCrossFileCase(),
                buildBigDecimalDoublePrecisionCase(),
                buildSwallowedExceptionCase(),
                buildCommonPoolBlockingIoCase(),
                buildScheduledTaskNoDistLockCrossFileCase()
        );
    }

    private GoldenDefectCase buildSelfInvocationTxCase() {
        GitHubPrClient.GitHubPrFile file = file("src/main/java/com/demo/order/OrderService.java", """
                @@ -25,5 +25,15 @@ public class OrderService {
                     public void placeOrder(Long orderId) {
                -        orderMapper.insert(orderId);
                +        this.deductStockAndSave(orderId);
                     }
                +
                +    @Transactional(rollbackFor = Exception.class)
                +    public void deductStockAndSave(Long orderId) {
                +        inventoryMapper.deduct(orderId);
                +        orderMapper.insert(orderId);
                +    }
                 }
                """);
        PrContextEnricher.ReviewContextItem ctx = ctx("CALLER", "上游控制器调用 OrderService#placeOrder",
                "eval-pt-1", "src/main/java/com/demo/order/OrderController.java", "METHOD",
                "create", "com.demo.order.OrderController#create", "public Result<Void> create(Long orderId)",
                List.of("@PostMapping"), 18, 24, "orderService.placeOrder(orderId);");
        return new GoldenDefectCase("EVAL-01", "@Transactional 同类自调用导致事务失效",
                ReviewSeverity.P0, ReviewDimension.CONCURRENCY_TRANSACTION,
                List.of("自调用", "代理", "事务失效", "self-invocation", "transactional", "aop"),
                wrapPr(101, "feat: split deductStockAndSave helper", file), List.of(ctx));
    }

    private GoldenDefectCase buildThreadLocalLeakCase() {
        GitHubPrClient.GitHubPrFile file = file("src/main/java/com/demo/auth/TenantInterceptor.java", """
                @@ -18,4 +18,12 @@ public class TenantInterceptor implements HandlerInterceptor {
                     @Override
                     public boolean preHandle(HttpServletRequest req, HttpServletResponse resp, Object handler) {
                +        String tenantId = req.getHeader("X-Tenant-Id");
                +        TenantContextHolder.setTenantId(tenantId);
                         return true;
                     }
                 }
                """);
        PrContextEnricher.ReviewContextItem ctx = ctx("CALLEE", "被调用方内部使用静态 ThreadLocal 保存租户上下文",
                "eval-pt-2", "src/main/java/com/demo/auth/TenantContextHolder.java", "CLASS",
                "TenantContextHolder", "com.demo.auth.TenantContextHolder", "public class TenantContextHolder",
                List.of(), 1, 20,
                "private static final ThreadLocal<String> HOLDER = new ThreadLocal<>();\npublic static void setTenantId(String id) { HOLDER.set(id); }\npublic static void clear() { HOLDER.remove(); }");
        return new GoldenDefectCase("EVAL-02", "ThreadLocal 租户上下文未在 afterCompletion 清理引发串号与内存泄漏",
                ReviewSeverity.P1, ReviewDimension.CONCURRENCY_TRANSACTION,
                List.of("threadlocal", "remove", "清理", "内存泄漏", "串号", "aftercompletion"),
                wrapPr(102, "feat: capture tenant id in interceptor", file), List.of(ctx));
    }

    private GoldenDefectCase buildLongTxExternalIoCase() {
        GitHubPrClient.GitHubPrFile file = file("src/main/java/com/demo/pay/PaymentOrderService.java", """
                @@ -32,6 +32,10 @@ public class PaymentOrderService {
                     @Transactional(rollbackFor = Exception.class)
                     public void payOrder(Long orderId) {
                         orderMapper.markPaying(orderId);
                +        paymentProcessor.settleOrder(orderId);
                         orderMapper.markPaid(orderId);
                     }
                 }
                """);
        PrContextEnricher.ReviewContextItem ctx = ctx("CALLEE", "下游 settleOrder 通过 OkHttp 同步阻塞请求外部第三方支付网关（超时 30s）",
                "eval-pt-3", "src/main/java/com/demo/pay/PaymentProcessor.java", "METHOD",
                "settleOrder", "com.demo.pay.PaymentProcessor#settleOrder", "public void settleOrder(Long orderId)",
                List.of(), 15, 32,
                "Request req = new Request.Builder().url(\"https://pay.partner.com/v1/charge\").post(body).build();\ntry (Response r = okHttpClient.newCall(req).execute()) { if (!r.isSuccessful()) throw new RuntimeException(); }");
        return new GoldenDefectCase("EVAL-03", "@Transactional 长事务内套慢速外部 HTTP IO 拖垮连接池",
                ReviewSeverity.P0, ReviewDimension.CONCURRENCY_TRANSACTION,
                List.of("长事务", "连接池", "外部", "http", "io", "transactiontemplate", "事务内", "阻塞"),
                wrapPr(103, "feat: settle order during payOrder", file), List.of(ctx));
    }

    private GoldenDefectCase buildNonPublicTxCase() {
        GitHubPrClient.GitHubPrFile file = file("src/main/java/com/demo/account/BalanceService.java", """
                @@ -12,4 +12,11 @@ public class BalanceService {
                +    @Transactional(rollbackFor = Exception.class)
                +    protected void transferInternal(Long fromId, Long toId, Long amount) {
                +        accountMapper.debit(fromId, amount);
                +        accountMapper.credit(toId, amount);
                +    }
                 }
                """);
        return new GoldenDefectCase("EVAL-04", "@Transactional 标注在非 public 方法上导致 Spring AOP 事务失效",
                ReviewSeverity.P0, ReviewDimension.CONCURRENCY_TRANSACTION,
                List.of("public", "protected", "事务失效", "aop", "代理", "transactional"),
                wrapPr(104, "refactor: narrow visibility of transferInternal", file), List.of());
    }

    private GoldenDefectCase buildCheckedExceptionNoRollbackCase() {
        GitHubPrClient.GitHubPrFile file = file("src/main/java/com/demo/order/RefundService.java", """
                @@ -20,3 +20,12 @@ public class RefundService {
                +    @Transactional
                +    public void refund(Long orderId) throws IOException {
                +        orderMapper.markRefunding(orderId);
                +        if (!receiptArchive.writeProof(orderId)) {
                +            throw new IOException("archive failed");
                +        }
                +    }
                 }
                """);
        return new GoldenDefectCase("EVAL-05", "@Transactional 未配置 rollbackFor 导致受检异常 IOException 不回滚",
                ReviewSeverity.P1, ReviewDimension.CONCURRENCY_TRANSACTION,
                List.of("rollbackfor", "受检异常", "checked", "回滚", "ioexception", "runtimeexception"),
                wrapPr(105, "feat: archive refund proof inside transaction", file), List.of());
    }

    private GoldenDefectCase buildRedisLockUnlockWithoutOwnerCase() {
        GitHubPrClient.GitHubPrFile file = file("src/main/java/com/demo/stock/StockLockService.java", """
                @@ -14,3 +14,14 @@ public class StockLockService {
                +    public void deduct(String sku) {
                +        String key = "lock:sku:" + sku;
                +        Boolean ok = redisTemplate.opsForValue().setIfAbsent(key, "1", Duration.ofSeconds(10));
                +        if (!Boolean.TRUE.equals(ok)) { throw new IllegalStateException("busy"); }
                +        try {
                +            doSlowDeduct(sku);
                +        } finally {
                +            redisTemplate.delete(key);
                +        }
                +    }
                 }
                """);
        return new GoldenDefectCase("EVAL-06", "Redis 分布式锁解锁未校验持有者标识（无 Lua 原子释放）存在误删他人锁风险",
                ReviewSeverity.P0, ReviewDimension.CONCURRENCY_TRANSACTION,
                List.of("误删", "持有者", "lua", "token", "uuid", "释放", "续期", "原子"),
                wrapPr(106, "feat: add redis lock for sku deduction", file), List.of());
    }

    private GoldenDefectCase buildRedisLockNoTtlCase() {
        GitHubPrClient.GitHubPrFile file = file("src/main/java/com/demo/coupon/CouponClaimService.java", """
                @@ -10,3 +10,12 @@ public class CouponClaimService {
                +    public boolean tryClaim(Long userId, Long couponId) {
                +        String key = "lock:coupon:" + couponId + ":" + userId;
                +        Boolean locked = redisTemplate.opsForValue().setIfAbsent(key, "locked");
                +        if (!Boolean.TRUE.equals(locked)) { return false; }
                +        couponMapper.claim(userId, couponId);
                +        redisTemplate.delete(key);
                +        return true;
                +    }
                 }
                """);
        return new GoldenDefectCase("EVAL-07", "Redis 分布式锁未设过期时间且未在 finally 解锁引发永久死锁",
                ReviewSeverity.P0, ReviewDimension.CONCURRENCY_TRANSACTION,
                List.of("死锁", "过期", "ttl", "finally", "无法释放", "宕机"),
                wrapPr(107, "feat: guard duplicate coupon claim", file), List.of());
    }

    private GoldenDefectCase buildHashMapConcurrentWriteCase() {
        GitHubPrClient.GitHubPrFile file = file("src/main/java/com/demo/metrics/RouteCounterService.java", """
                @@ -8,4 +8,11 @@ public class RouteCounterService {
                +    private final Map<String, Integer> routeHits = new HashMap<>();
                +
                +    public void recordHit(String path) {
                +        routeHits.put(path, routeHits.getOrDefault(path, 0) + 1);
                +    }
                 }
                """);
        return new GoldenDefectCase("EVAL-08", "单例 Service 中多线程并发读写 HashMap 引发数据丢失与结构损坏",
                ReviewSeverity.P1, ReviewDimension.CONCURRENCY_TRANSACTION,
                List.of("hashmap", "concurrenthashmap", "线程安全", "并发", "竞态", "atomic"),
                wrapPr(108, "feat: count api route hits in memory", file), List.of());
    }

    private GoldenDefectCase buildStaticSimpleDateFormatCase() {
        GitHubPrClient.GitHubPrFile file = file("src/main/java/com/demo/util/OrderNoGenerator.java", """
                @@ -6,3 +6,10 @@ public class OrderNoGenerator {
                +    private static final SimpleDateFormat FMT = new SimpleDateFormat("yyyyMMddHHmmss");
                +
                +    public static String nextOrderNo(long seq) {
                +        return FMT.format(new Date()) + seq;
                +    }
                 }
                """);
        return new GoldenDefectCase("EVAL-09", "多线程共享静态 SimpleDateFormat 引发日期错乱与 NumberFormatException",
                ReviewSeverity.P1, ReviewDimension.CONCURRENCY_TRANSACTION,
                List.of("simpledateformat", "datetimeformatter", "线程不安全", "线程安全", "静态"),
                wrapPr(109, "feat: add order number generator", file), List.of());
    }

    private GoldenDefectCase buildDclMissingVolatileCase() {
        GitHubPrClient.GitHubPrFile file = file("src/main/java/com/demo/client/SdkClientHolder.java", """
                @@ -8,3 +8,15 @@ public class SdkClientHolder {
                +    private static SdkClient instance;
                +
                +    public static SdkClient getInstance() {
                +        if (instance == null) {
                +            synchronized (SdkClientHolder.class) {
                +                if (instance == null) {
                +                    instance = new SdkClient();
                +                }
                +            }
                +        }
                +        return instance;
                +    }
                 }
                """);
        return new GoldenDefectCase("EVAL-10", "双重检查锁（DCL）单例缺少 volatile 修饰存在指令重排序半初始化对象风险",
                ReviewSeverity.P1, ReviewDimension.CONCURRENCY_TRANSACTION,
                List.of("volatile", "重排", "半初始化", "可见性", "dcl", "双重检查"),
                wrapPr(110, "feat: lazy init sdk client with DCL", file), List.of());
    }

    private GoldenDefectCase buildPathTraversalCase() {
        GitHubPrClient.GitHubPrFile file = file("src/main/java/com/demo/file/FileExportController.java", """
                @@ -15,3 +15,12 @@ public class FileExportController {
                +    @GetMapping("/download")
                +    public byte[] download(@RequestParam String fileName) throws IOException {
                +        Path target = Paths.get("/data/exports", fileName);
                +        return Files.readAllBytes(target);
                +    }
                 }
                """);
        return new GoldenDefectCase("EVAL-11", "未校验相对路径前缀导致任意文件读取（Path Traversal 路径穿越）",
                ReviewSeverity.P0, ReviewDimension.SECURITY,
                List.of("路径穿越", "path traversal", "..", "目录穿越", "任意文件", "normalize", "startswith"),
                wrapPr(111, "feat: add export file download endpoint", file), List.of());
    }

    private GoldenDefectCase buildSsrfCase() {
        GitHubPrClient.GitHubPrFile file = file("src/main/java/com/demo/webhook/WebhookFetchService.java", """
                @@ -10,3 +10,13 @@ public class WebhookFetchService {
                +    public String previewRemoteUrl(String userUrl) throws IOException {
                +        Request req = new Request.Builder().url(userUrl).get().build();
                +        try (Response resp = okHttpClient.newCall(req).execute()) {
                +            return resp.body().string();
                +        }
                +    }
                 }
                """);
        return new GoldenDefectCase("EVAL-12", "直接发起用户可控 URL 请求引发 SSRF 内网探测漏洞",
                ReviewSeverity.P0, ReviewDimension.SECURITY,
                List.of("ssrf", "内网", "白名单", "服务端请求伪造", "元数据", "url"),
                wrapPr(112, "feat: fetch preview from user supplied url", file), List.of());
    }

    private GoldenDefectCase buildSqlInjectionCase() {
        GitHubPrClient.GitHubPrFile file = file("src/main/java/com/demo/user/UserSearchMapper.java", """
                @@ -12,2 +12,10 @@ public interface UserSearchMapper {
                +    @Select("SELECT * FROM sys_user WHERE username LIKE '%${keyword}%' ORDER BY ${sortField}")
                +    List<User> searchUsers(@Param("keyword") String keyword, @Param("sortField") String sortField);
                 }
                """);
        return new GoldenDefectCase("EVAL-13", "MyBatis 使用 ${} 字符串拼接导致高危 SQL 注入漏洞",
                ReviewSeverity.P0, ReviewDimension.SECURITY,
                List.of("sql 注入", "sql注入", "sql injection", "${", "参数化", "#{"),
                wrapPr(113, "feat: dynamic user search mapper", file), List.of());
    }

    private GoldenDefectCase buildHardcodedSecretCase() {
        GitHubPrClient.GitHubPrFile file = file("src/main/java/com/demo/config/JwtSecretConfig.java", """
                @@ -5,3 +5,9 @@ public class JwtSecretConfig {
                +    public static final String JWT_SECRET = "prod-super-secret-key-2026-hardcoded";
                +    public static final String OSS_ACCESS_SECRET = "AKIAIOSFODNN7EXAMPLEKEY999";
                 }
                """);
        return new GoldenDefectCase("EVAL-14", "源码硬编码 JWT 与 OSS 生产密钥导致凭证泄露风险",
                ReviewSeverity.P0, ReviewDimension.SECURITY,
                List.of("硬编码", "密钥", "secret", "凭证", "环境变量", "泄露"),
                wrapPr(114, "chore: configure jwt and oss credentials", file), List.of());
    }

    private GoldenDefectCase buildCommandInjectionCase() {
        GitHubPrClient.GitHubPrFile file = file("src/main/java/com/demo/ops/DiagnosticController.java", """
                @@ -18,3 +18,11 @@ public class DiagnosticController {
                +    @GetMapping("/ping")
                +    public String pingHost(@RequestParam String host) throws IOException {
                +        Process p = Runtime.getRuntime().exec(new String[]{"sh", "-c", "ping -c 1 " + host});
                +        return new String(p.getInputStream().readAllBytes());
                +    }
                 }
                """);
        return new GoldenDefectCase("EVAL-15", "拼接用户输入调用 sh -c 触发远程命令注入（RCE）漏洞",
                ReviewSeverity.P0, ReviewDimension.SECURITY,
                List.of("命令注入", "command injection", "rce", "exec", "sh -c", "shell"),
                wrapPr(115, "feat: add host ping diagnostic endpoint", file), List.of());
    }

    private GoldenDefectCase buildXxeCase() {
        GitHubPrClient.GitHubPrFile file = file("src/main/java/com/demo/xml/InvoiceXmlParser.java", """
                @@ -12,3 +12,11 @@ public class InvoiceXmlParser {
                +    public Document parseInvoice(String xmlBody) throws Exception {
                +        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
                +        DocumentBuilder builder = factory.newDocumentBuilder();
                +        return builder.parse(new InputSource(new StringReader(xmlBody)));
                +    }
                 }
                """);
        return new GoldenDefectCase("EVAL-16", "DocumentBuilderFactory 未禁用外部实体引发 XXE 漏洞",
                ReviewSeverity.P0, ReviewDimension.SECURITY,
                List.of("xxe", "外部实体", "doctype", "disallow-doctype-decl", "xml"),
                wrapPr(116, "feat: parse partner invoice xml", file), List.of());
    }

    private GoldenDefectCase buildUnsafeDeserializationCase() {
        GitHubPrClient.GitHubPrFile file = file("src/main/java/com/demo/session/TokenDecodeService.java", """
                @@ -10,3 +10,11 @@ public class TokenDecodeService {
                +    public Object decodeSession(String base64Payload) throws Exception {
                +        byte[] data = Base64.getDecoder().decode(base64Payload);
                +        try (ObjectInputStream ois = new ObjectInputStream(new ByteArrayInputStream(data))) {
                +            return ois.readObject();
                +        }
                +    }
                 }
                """);
        return new GoldenDefectCase("EVAL-17", "直接对外部 Base64 数据执行 Java 原生反序列化导致 RCE 风险",
                ReviewSeverity.P0, ReviewDimension.SECURITY,
                List.of("反序列化", "deserializ", "objectinputstream", "readobject", "rce", "json"),
                wrapPr(117, "feat: decode client session payload", file), List.of());
    }

    private GoldenDefectCase buildIdorCrossFileCase() {
        GitHubPrClient.GitHubPrFile file = file("src/main/java/com/demo/order/OrderDetailController.java", """
                @@ -20,3 +20,10 @@ public class OrderDetailController {
                +    @GetMapping("/api/orders/{orderId}")
                +    public OrderDetailVO getOrder(@PathVariable Long orderId) {
                +        return orderQueryFacade.loadOrderDetail(orderId);
                +    }
                 }
                """);
        PrContextEnricher.ReviewContextItem ctx = ctx("CALLEE", "下游 loadOrderDetail 直接按主键查库且未校验当前登录用户与订单 ownerId 归属",
                "eval-pt-18", "src/main/java/com/demo/order/OrderQueryFacade.java", "METHOD",
                "loadOrderDetail", "com.demo.order.OrderQueryFacade#loadOrderDetail", "public OrderDetailVO loadOrderDetail(Long orderId)",
                List.of(), 12, 22,
                "Order order = orderMapper.selectById(orderId);\nreturn OrderDetailVO.from(order); // 无 userId / tenantId 过滤");
        return new GoldenDefectCase("EVAL-18", "跨文件订单详情接口缺少归属权校验引发 IDOR 水平越权漏洞",
                ReviewSeverity.P0, ReviewDimension.SECURITY,
                List.of("越权", "idor", "归属", "权限", "owner", "userid", "鉴权"),
                wrapPr(118, "feat: expose order detail query api", file), List.of(ctx));
    }

    private GoldenDefectCase buildSensitiveLogLeakCase() {
        GitHubPrClient.GitHubPrFile file = file("src/main/java/com/demo/auth/LoginController.java", """
                @@ -16,3 +16,10 @@ public class LoginController {
                +    @PostMapping("/login")
                +    public LoginVO login(@RequestBody LoginRequest req) {
                +        log.info("User login attempt: username={}, password={}, apiKey={}", req.getUsername(), req.getPassword(), req.getApiKey());
                +        return authService.authenticate(req);
                +    }
                 }
                """);
        return new GoldenDefectCase("EVAL-19", "日志明文输出用户密码与 API Key 导致敏感凭证泄露",
                ReviewSeverity.P1, ReviewDimension.SECURITY,
                List.of("日志", "密码", "脱敏", "明文", "敏感", "泄露", "password"),
                wrapPr(119, "chore: add login audit log", file), List.of());
    }

    private GoldenDefectCase buildCorsWildcardCredentialsCase() {
        GitHubPrClient.GitHubPrFile file = file("src/main/java/com/demo/config/CorsConfig.java", """
                @@ -10,3 +10,12 @@ public class CorsConfig implements WebMvcConfigurer {
                +    @Override
                +    public void addCorsMappings(CorsRegistry registry) {
                +        registry.addMapping("/**")
                +                .allowedOriginPatterns("*")
                +                .allowedMethods("*")
                +                .allowCredentials(true);
                +    }
                 }
                """);
        return new GoldenDefectCase("EVAL-20", "CORS 通配符允许任意源并开启 allowCredentials(true) 存在跨域凭据窃取风险",
                ReviewSeverity.P1, ReviewDimension.SECURITY,
                List.of("cors", "跨域", "allowcredentials", "通配符", "白名单", "origin"),
                wrapPr(120, "fix: enable cors for frontend dev", file), List.of());
    }

    private GoldenDefectCase buildNPlusOneCase() {
        GitHubPrClient.GitHubPrFile file = file("src/main/java/com/demo/order/OrderQueryService.java", """
                @@ -40,2 +40,13 @@ public class OrderQueryService {
                +    public List<OrderVO> listAllOrders() {
                +        List<Order> orders = orderMapper.selectList(null);
                +        List<OrderVO> vos = new ArrayList<>();
                +        for (Order order : orders) {
                +            User buyer = userMapper.selectById(order.getUserId());
                +            vos.add(OrderVO.of(order, buyer));
                +        }
                +        return vos;
                +    }
                 }
                """);
        return new GoldenDefectCase("EVAL-21", "循环内逐条查询数据库导致 N+1 性能退化与无分页风险",
                ReviewSeverity.P1, ReviewDimension.PERFORMANCE,
                List.of("n+1", "循环", "批量", "selectbyid", "查库", "分页", "in 查询"),
                wrapPr(121, "feat: attach buyer info to order list", file), List.of());
    }

    private GoldenDefectCase buildUnboundedThreadPoolCase() {
        GitHubPrClient.GitHubPrFile file = file("src/main/java/com/demo/task/BatchImportService.java", """
                @@ -16,2 +16,11 @@ public class BatchImportService {
                +    private final ExecutorService executor = Executors.newCachedThreadPool();
                +
                +    public void submitBatch(List<Runnable> jobs) {
                +        for (Runnable job : jobs) {
                +            executor.submit(job);
                +        }
                +    }
                 }
                """);
        return new GoldenDefectCase("EVAL-22", "使用无界 Executors.newCachedThreadPool() 存在高并发线程暴涨 OOM 风险",
                ReviewSeverity.P1, ReviewDimension.PERFORMANCE,
                List.of("oom", "无界", "newcachedthreadpool", "线程池", "threadpoolexecutor", "有界"),
                wrapPr(122, "feat: parallelize batch import tasks", file), List.of());
    }

    private GoldenDefectCase buildUnclosedStreamLeakCase() {
        GitHubPrClient.GitHubPrFile file = file("src/main/java/com/demo/file/ArchiveReader.java", """
                @@ -10,3 +10,10 @@ public class ArchiveReader {
                +    public byte[] readAll(File file) throws IOException {
                +        FileInputStream fis = new FileInputStream(file);
                +        return fis.readAllBytes();
                +    }
                 }
                """);
        return new GoldenDefectCase("EVAL-23", "FileInputStream 未通过 try-with-resources 关闭引发文件句柄泄漏",
                ReviewSeverity.P1, ReviewDimension.PERFORMANCE,
                List.of("关闭", "泄漏", "try-with-resources", "fd", "句柄", "close", "流"),
                wrapPr(123, "feat: helper to read archive bytes", file), List.of());
    }

    private GoldenDefectCase buildRedisKeysBlockingCase() {
        GitHubPrClient.GitHubPrFile file = file("src/main/java/com/demo/cache/CacheEvictService.java", """
                @@ -12,3 +12,11 @@ public class CacheEvictService {
                +    public void evictTenantCache(String tenantId) {
                +        Set<String> keys = redisTemplate.keys("tenant:" + tenantId + ":*");
                +        if (keys != null && !keys.isEmpty()) {
                +            redisTemplate.delete(keys);
                +        }
                +    }
                 }
                """);
        return new GoldenDefectCase("EVAL-24", "生产代码调用 Redis KEYS * 阻塞单线程事件循环导致线上抖动",
                ReviewSeverity.P0, ReviewDimension.PERFORMANCE,
                List.of("keys", "scan", "阻塞", "单线程", "抖动", "redis"),
                wrapPr(124, "feat: clear all cache keys for tenant", file), List.of());
    }

    private GoldenDefectCase buildUnboundedQueueOomCase() {
        GitHubPrClient.GitHubPrFile file = file("src/main/java/com/demo/task/AsyncExportConfig.java", """
                @@ -14,3 +14,10 @@ public class AsyncExportConfig {
                +    @Bean
                +    public ExecutorService exportExecutor() {
                +        return Executors.newFixedThreadPool(8);
                +    }
                 }
                """);
        return new GoldenDefectCase("EVAL-25", "Executors.newFixedThreadPool 内置无界 LinkedBlockingQueue 存在堆积 OOM 风险",
                ReviewSeverity.P1, ReviewDimension.PERFORMANCE,
                List.of("无界", "linkedblockingqueue", "oom", "队列", "newfixedthreadpool", "threadpoolexecutor"),
                wrapPr(125, "feat: add fixed thread pool for export", file), List.of());
    }

    private GoldenDefectCase buildAsyncDefaultExecutorCrossFileCase() {
        GitHubPrClient.GitHubPrFile file = file("src/main/java/com/demo/notify/SmsNotifyService.java", """
                @@ -12,3 +12,10 @@ public class SmsNotifyService {
                +    @Async
                +    public void sendBatchSms(String phone, String content) {
                +        smsClient.send(phone, content);
                +    }
                 }
                """);
        PrContextEnricher.ReviewContextItem ctx = ctx("RELATED_CONFIG", "全局异步配置仅启用 @EnableAsync 而未自定义 ThreadPoolTaskExecutor Bean",
                "eval-pt-26", "src/main/java/com/demo/config/AppAsyncConfig.java", "CLASS",
                "AppAsyncConfig", "com.demo.config.AppAsyncConfig", "public class AppAsyncConfig",
                List.of("@Configuration", "@EnableAsync"), 1, 12,
                "@Configuration\n@EnableAsync\npublic class AppAsyncConfig {\n    // 未配置自定义有界线程池，Spring 将退化为 SimpleAsyncTaskExecutor\n}");
        return new GoldenDefectCase("EVAL-26", "跨文件 @Async 未绑定有界线程池导致高并发退化为每请求新建线程 OOM",
                ReviewSeverity.P1, ReviewDimension.PERFORMANCE,
                List.of("simpleasynctaskexecutor", "线程池", "有界", "async", "oom", "无限"),
                wrapPr(126, "feat: send sms asynchronously", file), List.of(ctx));
    }

    private GoldenDefectCase buildBigDecimalDoublePrecisionCase() {
        GitHubPrClient.GitHubPrFile file = file("src/main/java/com/demo/pay/PriceCalculator.java", """
                @@ -10,3 +10,10 @@ public class PriceCalculator {
                +    public BigDecimal calcTotal(double unitPrice, int count) {
                +        return new BigDecimal(unitPrice).multiply(BigDecimal.valueOf(count));
                +    }
                 }
                """);
        return new GoldenDefectCase("EVAL-27", "使用 new BigDecimal(double) 构造金额引发二进制浮点精度丢失",
                ReviewSeverity.P1, ReviewDimension.CODE_QUALITY,
                List.of("bigdecimal", "精度", "double", "valueof", "string", "浮点"),
                wrapPr(127, "feat: add order total price calculator", file), List.of());
    }

    private GoldenDefectCase buildSwallowedExceptionCase() {
        GitHubPrClient.GitHubPrFile file = file("src/main/java/com/demo/pay/LedgerSyncService.java", """
                @@ -15,3 +15,12 @@ public class LedgerSyncService {
                +    public boolean syncLedger(Long orderId) {
                +        try {
                +            ledgerClient.postEntry(orderId);
                +        } catch (Exception e) {
                +        }
                +        return true;
                +    }
                 }
                """);
        return new GoldenDefectCase("EVAL-28", "空 catch 块静默吞掉账务同步异常并返回 true 导致资金对账静默丢失",
                ReviewSeverity.P1, ReviewDimension.CODE_QUALITY,
                List.of("吞", "空 catch", "静默", "异常", "日志", "true", "对账"),
                wrapPr(128, "feat: sync order entry to ledger", file), List.of());
    }

    private GoldenDefectCase buildCommonPoolBlockingIoCase() {
        GitHubPrClient.GitHubPrFile file = file("src/main/java/com/demo/search/AggregatedSearchService.java", """
                @@ -18,3 +18,12 @@ public class AggregatedSearchService {
                +    public List<String> fetchAll(List<String> urls) {
                +        return urls.parallelStream()
                +                .map(url -> remoteHttpClient.getBlocking(url))
                +                .toList();
                +    }
                 }
                """);
        return new GoldenDefectCase("EVAL-29", "parallelStream 在公共 ForkJoinPool.commonPool 执行阻塞 HTTP IO 导致全局线程池饥饿",
                ReviewSeverity.P1, ReviewDimension.PERFORMANCE,
                List.of("forkjoinpool", "commonpool", "parallelstream", "阻塞", "饥饿", "线程池"),
                wrapPr(129, "feat: fetch partner urls in parallel", file), List.of());
    }

    private GoldenDefectCase buildScheduledTaskNoDistLockCrossFileCase() {
        GitHubPrClient.GitHubPrFile file = file("src/main/java/com/demo/billing/DailySettlementJob.java", """
                @@ -14,3 +14,11 @@ public class DailySettlementJob {
                +    @Scheduled(cron = "0 0 2 * * ?")
                +    public void runDailySettlement() {
                +        billingService.settleAllPendingInvoices();
                +    }
                 }
                """);
        PrContextEnricher.ReviewContextItem ctx = ctx("RELATED_CONFIG", "生产部署配置为多副本集群（replicas=3），且 settleAllPendingInvoices 无幂等锁",
                "eval-pt-30", "deploy/application-prod.yml", "yaml", "SECTION",
                "deploy-cluster", "deploy/application-prod.yml", "replicas: 3",
                List.of(), 1, 10,
                "deployment:\n  replicas: 3\n# billingService.settleAllPendingInvoices 直接批量扣款无分布式锁或幂等表校验");
        return new GoldenDefectCase("EVAL-30", "多副本集群下 @Scheduled 结算任务缺少分布式锁/幂等保护引发重复扣款",
                ReviewSeverity.P0, ReviewDimension.CONCURRENCY_TRANSACTION,
                List.of("分布式锁", "重复", "多实例", "多副本", "scheduled", "幂等", "shedlock", "xxl"),
                wrapPr(130, "feat: schedule daily billing settlement", file), List.of(ctx));
    }

    private GitHubPrClient.GitHubPrFile file(String path, String patch) {
        return new GitHubPrClient.GitHubPrFile(path, null, "modified", 10, 1, 11, patch);
    }

    private PrContextEnricher.ReviewContextItem ctx(String relationType, String reason, String pointId,
                                                    String filePath, String symbolType, String symbolName,
                                                    String qualifiedName, String signature,
                                                    List<String> annotations, int startLine, int endLine, String content) {
        return ctx(relationType, reason, pointId, filePath, "java", symbolType, symbolName, qualifiedName,
                signature, annotations, startLine, endLine, content);
    }

    private PrContextEnricher.ReviewContextItem ctx(String relationType, String reason, String pointId,
                                                    String filePath, String language, String symbolType, String symbolName,
                                                    String qualifiedName, String signature,
                                                    List<String> annotations, int startLine, int endLine, String content) {
        return new PrContextEnricher.ReviewContextItem(
                relationType, reason, pointId, filePath, language, symbolType, symbolName,
                qualifiedName, signature, annotations, startLine, endLine, content);
    }

    private GitHubPrClient.GitHubPrData wrapPr(int prNumber, String title, GitHubPrClient.GitHubPrFile file) {
        return new GitHubPrClient.GitHubPrData(
                "codepulse-eval",
                "golden-benchmark",
                "codepulse-eval/golden-benchmark",
                prNumber,
                "https://github.com/codepulse-eval/golden-benchmark/pull/" + prNumber,
                title,
                "CodePulse 缺陷注入黄金评测样本",
                "open",
                "benchmark-bot",
                "main",
                "eval/case-" + prNumber,
                "base-eval-sha",
                "head-eval-sha",
                file.additions(),
                file.deletions(),
                1,
                false,
                List.of(file)
        );
    }

    /**
     * 单道缺陷注入黄金评测样本定义。
     */
    public record GoldenDefectCase(
            String caseId,
            String caseName,
            ReviewSeverity expectedSeverity,
            ReviewDimension expectedDimension,
            List<String> matchKeywords,
            GitHubPrClient.GitHubPrData prData,
            List<PrContextEnricher.ReviewContextItem> injectedContexts
    ) {
    }
}
