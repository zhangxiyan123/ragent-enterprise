/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.nageoffer.ai.ragent.rag.core.security.guardrail;

import cn.hutool.core.util.StrUtil;
import com.nageoffer.ai.ragent.rag.config.SecurityProperties;
import com.nageoffer.ai.ragent.rag.core.security.AccessPrincipal;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 企业级 PII 敏感信息动态脱敏引擎
 * <p>
 * 支持按用户访问密级决定是否放行原文（例如 L1~L3 自动打码，L4 绝密/管理员可配置豁免）。
 * 覆盖常见高风险敏感字段：
 * <ul>
 *   <li>密钥 / Token（OpenAI sk-***、AWS AKIA***、GitHub ghp_***）</li>
 *   <li>中国大陆居民身份证号（18 位，校验合法出生年份段）</li>
 *   <li>中国大陆手机号（11 位，边界保护防误伤长数字编号）</li>
 *   <li>银行卡号（16~19 位且通过 Luhn 校验，避免误伤雪花 ID / 订单号）</li>
 *   <li>电子邮箱地址</li>
 * </ul>
 */
@Service
public class PiiRedactionService {

    private static final Pattern API_KEY_PATTERN = Pattern.compile(
            "(?<![A-Za-z0-9_-])(sk-[A-Za-z0-9_-]{16,}|AKIA[0-9A-Z]{16}|ghp_[A-Za-z0-9]{20,})(?![A-Za-z0-9_-])"
    );

    private static final Pattern ID_CARD_PATTERN = Pattern.compile(
            "(?<!\\d)([1-9]\\d{5})(19\\d{2}|20\\d{2})(0[1-9]|1[0-2])(0[1-9]|[12]\\d|3[01])(\\d{3}[0-9Xx])(?!\\d)"
    );

    private static final Pattern MOBILE_PATTERN = Pattern.compile(
            "(?<!\\d)(1[3-9]\\d)(\\d{4})(\\d{4})(?!\\d)"
    );

    private static final Pattern BANK_CARD_PATTERN = Pattern.compile(
            "(?<!\\d)([3-6]\\d{15,18})(?!\\d)"
    );

    private static final Pattern EMAIL_PATTERN = Pattern.compile(
            "(?<![A-Za-z0-9._%+-])([A-Za-z0-9._%+-])([A-Za-z0-9._%+-]*)(@[A-Za-z0-9.-]+\\.[A-Za-z]{2,})(?![A-Za-z0-9._%+-])"
    );

    private final SecurityProperties securityProperties;

    @Autowired
    public PiiRedactionService(SecurityProperties securityProperties) {
        this.securityProperties = securityProperties != null ? securityProperties : new SecurityProperties();
    }

    /**
     * 判断当前访问主体是否需要启用 PII 脱敏
     */
    public boolean shouldRedact(AccessPrincipal principal) {
        SecurityProperties.Guardrail cfg = securityProperties.getGuardrail();
        if (cfg == null || !cfg.isPiiRedactionEnabled()) {
            return false;
        }
        if (principal == null) {
            return true;
        }
        if (principal.isBypass() && cfg.getPiiBypassMinSecurityLevel() <= 4) {
            return false;
        }
        return principal.securityLevel() < cfg.getPiiBypassMinSecurityLevel();
    }

    /**
     * 对完整文本执行 PII 动态脱敏
     */
    public String redact(String text) {
        if (StrUtil.isEmpty(text)) {
            return text;
        }
        String result = redactApiKeys(text);
        result = redactIdCards(result);
        result = redactBankCards(result);
        result = redactMobiles(result);
        result = redactEmails(result);
        return result;
    }

    private String redactApiKeys(String input) {
        Matcher m = API_KEY_PATTERN.matcher(input);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            String key = m.group(1);
            String prefix = key.length() >= 4 ? key.substring(0, 4) : "***";
            m.appendReplacement(sb, Matcher.quoteReplacement(prefix + "****REDACTED"));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    private String redactIdCards(String input) {
        return ID_CARD_PATTERN.matcher(input).replaceAll("$1********$5");
    }

    private String redactMobiles(String input) {
        return MOBILE_PATTERN.matcher(input).replaceAll("$1****$3");
    }

    private String redactEmails(String input) {
        return EMAIL_PATTERN.matcher(input).replaceAll("$1***$3");
    }

    private String redactBankCards(String input) {
        Matcher m = BANK_CARD_PATTERN.matcher(input);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            String digits = m.group(1);
            if (passesLuhn(digits)) {
                String masked = digits.substring(0, 4) + "********" + digits.substring(digits.length() - 4);
                m.appendReplacement(sb, Matcher.quoteReplacement(masked));
            } else {
                m.appendReplacement(sb, Matcher.quoteReplacement(digits));
            }
        }
        m.appendTail(sb);
        return sb.toString();
    }

    /**
     * Luhn 校验算法：区分真实银行卡号与普通 16~19 位数字 ID（如雪花 ID）
     */
    static boolean passesLuhn(String digits) {
        int sum = 0;
        boolean alternate = false;
        for (int i = digits.length() - 1; i >= 0; i--) {
            int n = digits.charAt(i) - '0';
            if (n < 0 || n > 9) {
                return false;
            }
            if (alternate) {
                n *= 2;
                if (n > 9) {
                    n = (n % 10) + 1;
                }
            }
            sum += n;
            alternate = !alternate;
        }
        return sum % 10 == 0;
    }
}
