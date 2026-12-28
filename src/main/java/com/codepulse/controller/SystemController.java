package com.codepulse.controller;

import com.codepulse.common.Result;
import com.codepulse.config.AiProperties;
import com.codepulse.config.CodePulseProperties;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 系统健康检查与非敏感运行元信息控制器。
 */
@RestController
@RequestMapping("/api/system")
@RequiredArgsConstructor
public class SystemController {

    private final CodePulseProperties properties;
    private final AiProperties aiProperties;

    @GetMapping("/health")
    public Result<Map<String, Object>> health() {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("status", "UP");
        data.put("service", properties.getName());
        data.put("version", properties.getVersion());
        data.put("timestamp", OffsetDateTime.now().toString());
        return Result.ok(data);
    }

    @GetMapping("/info")
    public Result<Map<String, Object>> info() {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("service", properties.getName());
        data.put("version", properties.getVersion());
        data.put("chatModel", aiProperties.getSiliconflow().getChatModel());
        data.put("embeddingModel", aiProperties.getSiliconflow().getEmbeddingModel());
        data.put("rerankModel", aiProperties.getSiliconflow().getRerankModel());
        data.put("qdrantCollection", aiProperties.getQdrant().getCollection());
        data.put("siliconflowKeyConfigured", isConfigured(aiProperties.getSiliconflow().getApiKey()));
        data.put("githubTokenConfigured", isConfigured(properties.getGithub().getToken()));
        data.put("authEnabled", properties.getAuth().isEnabled());
        data.put("rateLimitEnabled", properties.getRateLimit().isEnabled());
        data.put("allowedHostingHosts", properties.getHosting().getAllowedHosts().stream()
                .map(CodePulseProperties.AllowedHostRule::getHost)
                .toList());
        return Result.ok(data);
    }

    private boolean isConfigured(String secret) {
        return secret != null && !secret.isBlank();
    }
}
