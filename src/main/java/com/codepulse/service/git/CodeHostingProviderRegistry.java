package com.codepulse.service.git;

import com.codepulse.config.CodePulseProperties;
import com.codepulse.exception.BusinessException;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 代码托管平台策略注册表与安全路由器。
 * <p>
 * 接收请求 URL 后，先由 {@link HostingHostWhitelistValidator} 做管理员白名单与防 SSRF 校验，
 * 再根据命中的平台标识动态路由到对应 {@link CodeHostingProvider} 实现；未来接入 GitLab / Gitea 时，
 * 仅需新增 Spring Bean 并配置白名单即可生效。
 */
@Component
public class CodeHostingProviderRegistry {

    private final HostingHostWhitelistValidator whitelistValidator;
    private final Map<String, CodeHostingProvider> providersByPlatform;

    /**
     * 构造平台注册表（自动收集全部 {@link CodeHostingProvider} 实现）。
     *
     * @param whitelistValidator 管理员主机白名单防 SSRF 校验器
     * @param providers          所有已注册的托管平台实现列表
     */
    public CodeHostingProviderRegistry(HostingHostWhitelistValidator whitelistValidator,
                                       List<CodeHostingProvider> providers) {
        this.whitelistValidator = whitelistValidator;
        Map<String, CodeHostingProvider> map = new LinkedHashMap<>();
        if (providers != null) {
            for (CodeHostingProvider provider : providers) {
                if (provider != null && provider.platformId() != null && !provider.platformId().isBlank()) {
                    map.put(provider.platformId().trim().toLowerCase(Locale.ROOT), provider);
                }
            }
        }
        this.providersByPlatform = Collections.unmodifiableMap(map);
    }

    /**
     * 校验仓库 URL 并路由到对应托管平台实现。
     *
     * @param rawRepoUrl 原始仓库地址
     * @return 路由后的平台实现与规范化仓库坐标
     */
    public ResolvedRepo resolveForRepoUrl(String rawRepoUrl) {
        CodeHostingProvider provider = routeProviderByUrl(rawRepoUrl, "仓库地址");
        CodeHostingProvider.ParsedRepoRef parsed = provider.parseAndValidateRepoUrl(rawRepoUrl);
        return new ResolvedRepo(provider, parsed);
    }

    /**
     * 校验 PR/MR URL 并路由到对应托管平台实现。
     *
     * @param rawPrUrl 原始 PR/MR 地址
     * @return 路由后的平台实现与规范化 PR 坐标
     */
    public ResolvedPr resolveForPrUrl(String rawPrUrl) {
        CodeHostingProvider provider = routeProviderByUrl(rawPrUrl, "PR 地址");
        CodeHostingProvider.ParsedPrRef parsed = provider.parseAndValidatePrUrl(rawPrUrl);
        return new ResolvedPr(provider, parsed);
    }

    /**
     * 返回当前已注册的全部托管平台标识列表。
     *
     * @return 平台标识列表
     */
    public List<String> listRegisteredPlatforms() {
        return List.copyOf(providersByPlatform.keySet());
    }

    private CodeHostingProvider routeProviderByUrl(String rawUrl, String label) {
        if (rawUrl == null || rawUrl.isBlank()) {
            throw new BusinessException(400, label + "不能为空");
        }
        URI uri;
        try {
            uri = URI.create(rawUrl.trim());
        } catch (IllegalArgumentException ex) {
            throw new BusinessException(400, label + "格式不合法");
        }
        CodePulseProperties.AllowedHostRule rule = whitelistValidator.validateAndMatchHost(uri);
        String platformKey = rule.getPlatform() == null ? "" : rule.getPlatform().trim().toLowerCase(Locale.ROOT);
        CodeHostingProvider provider = providersByPlatform.get(platformKey);
        if (provider == null) {
            throw new BusinessException(400, "白名单主机 " + rule.getHost() + " 绑定的平台 (" + platformKey
                    + ") 尚未注册对应适配器实现，当前已支持平台: " + String.join(", ", providersByPlatform.keySet()));
        }
        return provider;
    }

    /**
     * 仓库地址路由结果。
     */
    public record ResolvedRepo(CodeHostingProvider provider, CodeHostingProvider.ParsedRepoRef repo) {
    }

    /**
     * PR 地址路由结果。
     */
    public record ResolvedPr(CodeHostingProvider provider, CodeHostingProvider.ParsedPrRef pr) {
    }
}
