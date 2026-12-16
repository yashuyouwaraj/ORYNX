package com.orynx.execution.handler;

import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Safe, bounded HTML extraction node.
 * Strips script/style blocks, never executes scripts, enforces 512 KB input cap,
 * and supports deterministic CSS-like selectors (tag, #id, .class, tag.class, [attr], [attr=val])
 * for TEXT, ATTR, and HTML extraction (single or repeated).
 */
@Component
public class HtmlExtractTaskHandler implements TaskHandler {

    public static final int MAX_HTML_BYTES = 524_288;
    public static final int MAX_SELECTORS = 32;
    private static final Pattern STRIP_SCRIPT_STYLE = Pattern.compile("(?is)<(script|style)\\b[^>]*>.*?</\\1>");
    private static final Pattern VALID_SELECTOR = Pattern.compile("^[A-Za-z0-9_.*#\\[\\]='\"\\s-]+$");
    private static final Pattern ELEMENT_PATTERN = Pattern.compile(
            "(?is)<([A-Za-z][A-Za-z0-9-]*)(\\s+[^>]*)?>([\\s\\S]*?)</\\1>|<([A-Za-z][A-Za-z0-9-]*)(\\s+[^>]*)?/?>");
    private static final Pattern ATTR_PATTERN = Pattern.compile(
            "([A-Za-z_:][A-Za-z0-9_.:-]*)\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)'|([^\\s>]+))");

    @Override
    public String getTaskType() {
        return "HTML_EXTRACT";
    }

    @Override
    public TaskHandlerResult execute(TaskHandlerContext context) {
        Map<String, Object> cfg = context.getConfig() != null ? context.getConfig() : Map.of();
        Object rawHtml = cfg.get("html");
        if (!(rawHtml instanceof String html)) {
            return TaskHandlerResult.nonRetryableFailed("HTML_EXTRACT requires string 'html' input");
        }
        if (html.getBytes(StandardCharsets.UTF_8).length > MAX_HTML_BYTES) {
            return TaskHandlerResult.nonRetryableFailed("HTML_EXTRACT input exceeds maximum size of " + MAX_HTML_BYTES + " bytes");
        }

        Object rawSelectors = cfg.get("selectors");
        if (!(rawSelectors instanceof List<?> selectors) || selectors.isEmpty()) {
            return TaskHandlerResult.nonRetryableFailed("HTML_EXTRACT requires non-empty 'selectors' list");
        }
        if (selectors.size() > MAX_SELECTORS) {
            return TaskHandlerResult.nonRetryableFailed("HTML_EXTRACT exceeds maximum selector count of " + MAX_SELECTORS);
        }

        String safeHtml = STRIP_SCRIPT_STYLE.matcher(html).replaceAll("");
        Map<String, Object> extracted = new LinkedHashMap<>();

        for (Object item : selectors) {
            if (!(item instanceof Map<?, ?> selMap)) {
                return TaskHandlerResult.nonRetryableFailed("HTML_EXTRACT selector entry must be an object");
            }
            String name = selMap.get("name") != null ? String.valueOf(selMap.get("name")).trim() : "";
            String selector = selMap.get("selector") != null ? String.valueOf(selMap.get("selector")).trim() : "";
            if (name.isEmpty() || selector.isEmpty()) {
                return TaskHandlerResult.nonRetryableFailed("HTML_EXTRACT selector requires non-blank 'name' and 'selector'");
            }
            if (!VALID_SELECTOR.matcher(selector).matches()) {
                return TaskHandlerResult.nonRetryableFailed("HTML_EXTRACT invalid selector syntax: " + selector);
            }

            String mode = String.valueOf(selMap.get("mode") != null ? selMap.get("mode") : "TEXT")
                    .trim()
                    .toUpperCase(Locale.ROOT);
            String attribute = selMap.get("attribute") != null ? String.valueOf(selMap.get("attribute")).trim() : null;
            boolean multiple = Boolean.TRUE.equals(selMap.get("multiple"));

            List<String> matches = extractMatches(safeHtml, selector, mode, attribute, multiple ? 200 : 1);
            if (multiple) {
                extracted.put(name, matches);
            } else {
                extracted.put(name, matches.isEmpty() ? null : matches.get(0));
            }
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("extracted", extracted);
        out.put("selectorCount", selectors.size());
        out.putAll(extracted);
        return TaskHandlerResult.ok(out);
    }

    static List<String> extractMatches(String html, String selector, String mode, String attrName, int limit) {
        String[] chain = selector.trim().split("\\s+");
        String targetSel = chain[chain.length - 1];

        List<String> results = new ArrayList<>();
        collectMatchesRecursive(html, targetSel, mode, attrName, limit, results);
        return results;
    }

    private static void collectMatchesRecursive(
            String html, String targetSel, String mode, String attrName, int limit, List<String> results) {
        if (html == null || html.isEmpty() || results.size() >= limit) return;
        Matcher m = ELEMENT_PATTERN.matcher(html);
        while (m.find() && results.size() < limit) {
            String tag = m.group(1) != null ? m.group(1) : m.group(4);
            String rawAttrs = m.group(2) != null ? m.group(2) : m.group(5);
            String inner = m.group(3) != null ? m.group(3) : "";
            Map<String, String> attrs = parseAttributes(rawAttrs);

            if (matchesSimpleSelector(tag, attrs, targetSel)) {
                String val = switch (mode) {
                    case "ATTR" -> attrName != null ? attrs.getOrDefault(attrName.toLowerCase(Locale.ROOT), "") : "";
                    case "HTML" -> inner.trim();
                    default -> stripTags(inner).trim();
                };
                results.add(val);
            }
            if (!inner.isEmpty() && results.size() < limit) {
                collectMatchesRecursive(inner, targetSel, mode, attrName, limit, results);
            }
        }
    }

    private static boolean matchesSimpleSelector(String tag, Map<String, String> attrs, String sel) {
        if (tag == null) return false;
        String s = sel.trim();
        if ("*".equals(s)) return true;

        // [attr=val] or [attr]
        if (s.startsWith("[") && s.endsWith("]")) {
            String expr = s.substring(1, s.length() - 1);
            int eq = expr.indexOf('=');
            if (eq > 0) {
                String k = expr.substring(0, eq).trim().toLowerCase(Locale.ROOT);
                String v = expr.substring(eq + 1).trim().replaceAll("^['\"]|['\"]$", "");
                return v.equals(attrs.get(k));
            }
            return attrs.containsKey(expr.trim().toLowerCase(Locale.ROOT));
        }
        if (s.startsWith("#")) {
            return s.substring(1).equals(attrs.get("id"));
        }
        if (s.startsWith(".")) {
            return hasClass(attrs.get("class"), s.substring(1));
        }
        int dot = s.indexOf('.');
        if (dot > 0) {
            String expectedTag = s.substring(0, dot);
            String expectedCls = s.substring(dot + 1);
            return expectedTag.equalsIgnoreCase(tag) && hasClass(attrs.get("class"), expectedCls);
        }
        int hash = s.indexOf('#');
        if (hash > 0) {
            String expectedTag = s.substring(0, hash);
            String expectedId = s.substring(hash + 1);
            return expectedTag.equalsIgnoreCase(tag) && expectedId.equals(attrs.get("id"));
        }
        return s.equalsIgnoreCase(tag);
    }

    private static boolean hasClass(String classAttr, String targetClass) {
        if (classAttr == null || classAttr.isBlank()) return false;
        for (String token : classAttr.trim().split("\\s+")) {
            if (token.equals(targetClass)) return true;
        }
        return false;
    }

    private static Map<String, String> parseAttributes(String rawAttrs) {
        Map<String, String> map = new LinkedHashMap<>();
        if (rawAttrs == null || rawAttrs.isBlank()) return map;
        Matcher m = ATTR_PATTERN.matcher(rawAttrs);
        while (m.find()) {
            String name = m.group(1).toLowerCase(Locale.ROOT);
            String val = m.group(2) != null ? m.group(2) : (m.group(3) != null ? m.group(3) : m.group(4));
            map.put(name, val != null ? val : "");
        }
        return map;
    }

    private static String stripTags(String html) {
        return html.replaceAll("<[^>]+>", " ").replaceAll("\\s+", " ");
    }
}
