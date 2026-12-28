package com.codepulse.service.git;

import com.codepulse.config.CodePulseProperties;
import com.codepulse.exception.BusinessException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 管理员可配置的代码托管主机白名单与防 SSRF 纵深校验器。
 * <p>
 * 解决“内网自建 Git 服务器”与“防 SSRF 禁止内网地址”的冲突：
 * <ol>
 *     <li>请求 URL 的主机名必须精确命中管理员在 {@code codepulse.hosting.allowed-hosts} 登记的白名单条目；</li>
 *     <li>默认禁止解析到内网私有网段与回环地址；仅当管理员为特定内网域名显式开启 {@code allow-private-network: true} 时放行；</li>
 *     <li>云厂商元数据地址（如 {@code 169.254.169.254} / Link-Local 网段 / {@code 100.100.100.200}）永远硬禁止，不可通过任何配置绕过。</li>
 * </ol>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class HostingHostWhitelistValidator {

    private static final Set<String> HARD_BLOCKED_METADATA_IPS = Set.of(
            "169.254.169.254",
            "169.254.170.2",
            "100.100.100.200",
            "fd00:ec2::254"
    );

    private final CodePulseProperties properties;

    /**
     * 创建仅放行默认公网 {@code github.com} 的默认白名单校验器（便于无 Spring 容器的单元测试复用）。
     *
     * @return 默认白名单校验器实例
     */
    public static HostingHostWhitelistValidator withDefaultProperties() {
        return new HostingHostWhitelistValidator(new CodePulseProperties());
    }

    /**
     * 校验目标 URI 的协议、端口、主机白名单与防 SSRF 目标 IP 约束，返回命中的白名单规则。
     *
     * @param uri 解析后的远程托管 URI
     * @return 命中的管理员白名单规则
     */
    public CodePulseProperties.AllowedHostRule validateAndMatchHost(URI uri) {
        if (uri == null) {
            throw new BusinessException(400, "仓库或 PR 地址不合法");
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!"https".equals(scheme) && !"http".equals(scheme)) {
            throw new BusinessException(400, "仅允许使用 HTTPS（或管理员显式授权的内网 HTTP）协议访问代码托管平台");
        }
        if (uri.getRawUserInfo() != null || uri.getUserInfo() != null) {
            throw new BusinessException(400, "地址禁止携带内嵌认证信息");
        }
        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            throw new BusinessException(400, "地址缺少合法主机名");
        }
        String normalizedHost = host.trim().toLowerCase(Locale.ROOT);

        // 云元数据地址永远硬禁止，即便被误填进白名单也不放行
        if (isHardBlockedMetadataHost(normalizedHost)) {
            throw new BusinessException(400, "禁止访问云厂商元数据或链路本地保留地址");
        }

        CodePulseProperties.AllowedHostRule matchedRule = findAllowedRule(normalizedHost);
        if (matchedRule == null) {
            throw new BusinessException(400, "主机名 " + normalizedHost + " 不在管理员允许的代码托管白名单内，已按防 SSRF 策略拦截");
        }

        if ("http".equals(scheme) && !matchedRule.isAllowHttp()) {
            throw new BusinessException(400, "主机 " + normalizedHost + " 仅允许使用 HTTPS 协议访问");
        }

        int port = uri.getPort();
        if (!matchedRule.isAllowPrivateNetwork()) {
            if ("https".equals(scheme) && port != -1 && port != 443) {
                throw new BusinessException(400, "公网托管主机 " + normalizedHost + " 仅允许标准 HTTPS 443 端口");
            }
            if ("http".equals(scheme) && port != -1 && port != 80) {
                throw new BusinessException(400, "公网托管主机 " + normalizedHost + " 仅允许标准 HTTP 80 端口");
            }
        }

        verifyResolvedIpSafety(normalizedHost, matchedRule.isAllowPrivateNetwork());
        return matchedRule;
    }

    /**
     * 仅按主机名查询是否命中白名单规则（用于注册表快速判定）。
     *
     * @param host 主机名
     * @return 命中的规则或 {@code null}
     */
    public CodePulseProperties.AllowedHostRule findAllowedRule(String host) {
        if (host == null || host.isBlank()) {
            return null;
        }
        String target = host.trim().toLowerCase(Locale.ROOT);
        List<CodePulseProperties.AllowedHostRule> rules = properties.getHosting().getAllowedHosts();
        if (rules == null || rules.isEmpty()) {
            return null;
        }
        for (CodePulseProperties.AllowedHostRule rule : rules) {
            if (rule == null || rule.getHost() == null || rule.getHost().isBlank()) {
                continue;
            }
            String allowed = rule.getHost().trim().toLowerCase(Locale.ROOT);
            // 严禁通配符白名单导致 SSRF 绕过
            if (allowed.contains("*")) {
                continue;
            }
            if (allowed.equals(target)) {
                return rule;
            }
        }
        return null;
    }

    /**
     * 校验目标主机解析出的 IP 地址安全性（包级可见的解析方法便于单元测试验证 DNS Rebinding 拦截）。
     */
    void verifyResolvedIpSafety(String normalizedHost, boolean allowPrivateNetwork) {
        if (!allowPrivateNetwork && ("localhost".equals(normalizedHost) || normalizedHost.endsWith(".localhost"))) {
            throw new BusinessException(400, "禁止访问本机回环地址: " + normalizedHost);
        }
        InetAddress[] addresses;
        try {
            addresses = resolveAddresses(normalizedHost);
        } catch (UnknownHostException ex) {
            // 离线环境或仅通过出口代理访问时允许放行已登记的白名单公网域名
            log.debug("本地无法直接 DNS 解析白名单域名（将交由后续受控客户端/代理处理）: host={}", normalizedHost);
            return;
        }
        if (addresses == null) {
            return;
        }
        for (InetAddress addr : addresses) {
            if (addr == null) {
                continue;
            }
            String ip = addr.getHostAddress();
            if (isHardBlockedMetadataAddress(addr, ip)) {
                throw new BusinessException(400, "目标地址解析命中云元数据或链路本地保留网段，已强制拦截");
            }
            if (!allowPrivateNetwork && isPrivateOrLocalAddress(addr)) {
                throw new BusinessException(400, "目标主机 " + normalizedHost + " 解析到未授权内网/回环地址，已按防 SSRF 策略拦截");
            }
        }
    }

    /**
     * 解析主机对应 IP 列表（受保护方法，便于测试子类覆盖模拟内网/元数据 DNS 响应）。
     *
     * @param host 主机名
     * @return 解析结果数组
     * @throws UnknownHostException DNS 无法解析
     */
    protected InetAddress[] resolveAddresses(String host) throws UnknownHostException {
        return InetAddress.getAllByName(host);
    }

    private boolean isHardBlockedMetadataHost(String host) {
        return HARD_BLOCKED_METADATA_IPS.contains(host)
                || host.startsWith("169.254.")
                || "metadata.google.internal".equals(host);
    }

    private boolean isHardBlockedMetadataAddress(InetAddress addr, String ip) {
        if (addr.isLinkLocalAddress() || addr.isMulticastAddress()) {
            return true;
        }
        if (ip != null) {
            String lower = ip.toLowerCase(Locale.ROOT);
            if (HARD_BLOCKED_METADATA_IPS.contains(lower) || lower.startsWith("169.254.")) {
                return true;
            }
        }
        return false;
    }

    private boolean isPrivateOrLocalAddress(InetAddress addr) {
        return addr.isAnyLocalAddress()
                || addr.isLoopbackAddress()
                || addr.isSiteLocalAddress()
                || addr.isLinkLocalAddress()
                || addr.isMulticastAddress();
    }
}
