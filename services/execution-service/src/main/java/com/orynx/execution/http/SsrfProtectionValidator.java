package com.orynx.execution.http;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Component;

import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.*;

/**
 * DNS-rebinding-safe SSRF defense-in-depth validator for outbound HTTP_CALL tasks.
 * Guarantees:
 * - Only http and https schemes are permitted.
 * - Rejects credentials in URL userInfo to prevent parser-confusion bypasses.
 * - Normalizes hostnames (lowercase, trailing-dot stripping) and enforces host allow/block policies.
 * - Resolves ALL DNS records and rejects if ANY record points to loopback, private IPv4/IPv6,
 *   link-local, cloud metadata (169.254.169.254), multicast, unspecified, CGNAT, or IPv4-mapped IPv6.
 * - Returns a pinned InetAddress so the HTTP client connects directly to the validated IP
 *   without performing a second DNS lookup (mitigating DNS rebinding TOCTOU).
 */
@Component
@EnableConfigurationProperties(HttpExecutionProperties.class)
public class SsrfProtectionValidator {

    @FunctionalInterface
    public interface DnsResolver {
        InetAddress[] resolveAll(String host) throws UnknownHostException;
    }

    public record ValidatedTarget(
            URI uri,
            String originalHost,
            int port,
            InetAddress pinnedAddress,
            boolean https
    ) {}

    private static final Set<String> ALWAYS_BLOCKED_HOSTS = Set.of(
            "localhost",
            "localhost.localdomain",
            "metadata.google.internal",
            "metadata.goog",
            "instance-data"
    );

    private final HttpExecutionProperties properties;
    private final DnsResolver dnsResolver;

    @Autowired
    public SsrfProtectionValidator(HttpExecutionProperties properties) {
        this(properties, InetAddress::getAllByName);
    }

    public SsrfProtectionValidator(HttpExecutionProperties properties, DnsResolver dnsResolver) {
        this.properties = properties != null ? properties : new HttpExecutionProperties();
        this.dnsResolver = dnsResolver != null ? dnsResolver : InetAddress::getAllByName;
    }

    public ValidatedTarget validateUrl(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) {
            throw new SsrfViolationException("URL must not be blank");
        }
        URI uri;
        try {
            uri = URI.create(rawUrl.trim()).normalize();
        } catch (IllegalArgumentException e) {
            throw new SsrfViolationException("Malformed URL syntax");
        }
        return validateUri(uri);
    }

    public ValidatedTarget validateRedirect(URI currentUri, String locationHeader) {
        if (locationHeader == null || locationHeader.isBlank()) {
            throw new SsrfViolationException("Redirect response missing Location header");
        }
        URI nextUri;
        try {
            nextUri = currentUri.resolve(locationHeader.trim()).normalize();
        } catch (IllegalArgumentException e) {
            throw new SsrfViolationException("Malformed redirect Location URL");
        }
        return validateUri(nextUri);
    }

    public ValidatedTarget validateUri(URI uri) {
        if (uri == null) {
            throw new SsrfViolationException("URI must not be null");
        }
        String scheme = uri.getScheme();
        if (scheme == null || (!scheme.equalsIgnoreCase("http") && !scheme.equalsIgnoreCase("https"))) {
            throw new SsrfViolationException("Unsupported URL scheme: only http and https are allowed");
        }
        if (uri.getRawUserInfo() != null && !uri.getRawUserInfo().isEmpty()) {
            throw new SsrfViolationException("URL userInfo credentials are not permitted");
        }
        String rawHost = uri.getHost();
        if (rawHost == null || rawHost.isBlank()) {
            throw new SsrfViolationException("URL must contain a valid host");
        }

        String normalizedHost = normalizeHost(rawHost);
        validateHostPolicy(normalizedHost);

        boolean https = scheme.equalsIgnoreCase("https");
        int port = uri.getPort() > 0 ? uri.getPort() : (https ? 443 : 80);
        if (port < 1 || port > 65535) {
            throw new SsrfViolationException("Invalid URL port");
        }

        InetAddress[] resolved;
        try {
            resolved = dnsResolver.resolveAll(normalizedHost);
        } catch (UnknownHostException e) {
            throw new SsrfViolationException("DNS resolution failed for host");
        } catch (Exception e) {
            throw new SsrfViolationException("Host security validation failed");
        }

        if (resolved == null || resolved.length == 0) {
            throw new SsrfViolationException("DNS resolution returned no addresses");
        }

        // Reject if ANY resolved address is unsafe (prevents multi-A/AAAA record bypass)
        for (InetAddress addr : resolved) {
            if (!isPublicRoutableAddress(addr)) {
                throw new SsrfViolationException("Target host resolves to a restricted or non-public IP address");
            }
        }

        return new ValidatedTarget(uri, normalizedHost, port, resolved[0], https);
    }

    private String normalizeHost(String rawHost) {
        String h = rawHost.trim().toLowerCase(Locale.ROOT);
        // Strip IPv6 brackets if present
        if (h.startsWith("[") && h.endsWith("]") && h.length() > 2) {
            h = h.substring(1, h.length() - 1);
        }
        // Strip trailing DNS root dot(s)
        while (h.endsWith(".")) {
            h = h.substring(0, h.length() - 1);
        }
        if (h.isBlank()) {
            throw new SsrfViolationException("URL host is empty after normalization");
        }
        return h;
    }

    private void validateHostPolicy(String normalizedHost) {
        if (ALWAYS_BLOCKED_HOSTS.contains(normalizedHost)
                || normalizedHost.endsWith(".local")
                || normalizedHost.endsWith(".internal")
                || normalizedHost.endsWith(".localhost")) {
            throw new SsrfViolationException("Target host is blocked by SSRF policy");
        }

        Set<String> blocked = parseHostList(properties.getBlockedHosts());
        for (String b : blocked) {
            if (matchesHostRule(normalizedHost, b)) {
                throw new SsrfViolationException("Target host is blocked by egress policy");
            }
        }

        Set<String> allowed = parseHostList(properties.getAllowedHosts());
        if (!allowed.isEmpty()) {
            boolean matched = false;
            for (String a : allowed) {
                if (matchesHostRule(normalizedHost, a)) {
                    matched = true;
                    break;
                }
            }
            if (!matched) {
                throw new SsrfViolationException("Target host is not in the configured egress allowlist");
            }
        }
    }

    private boolean matchesHostRule(String host, String rule) {
        if (rule.startsWith("*.")) {
            String suffix = rule.substring(1); // ".example.com"
            return host.endsWith(suffix) && host.length() > suffix.length();
        }
        return host.equals(rule);
    }

    private Set<String> parseHostList(String csv) {
        if (csv == null || csv.isBlank()) {
            return Set.of();
        }
        Set<String> result = new LinkedHashSet<>();
        for (String part : csv.split(",")) {
            String trimmed = part.trim().toLowerCase(Locale.ROOT);
            if (!trimmed.isEmpty()) {
                result.add(trimmed);
            }
        }
        return result;
    }

    public static boolean isPublicRoutableAddress(InetAddress address) {
        if (address == null) {
            return false;
        }
        if (address.isAnyLocalAddress()
                || address.isLoopbackAddress()
                || address.isLinkLocalAddress()
                || address.isSiteLocalAddress()
                || address.isMulticastAddress()) {
            return false;
        }

        byte[] raw = address.getAddress();
        if (address instanceof Inet4Address && raw.length == 4) {
            return isPublicIpv4(raw);
        }

        if (address instanceof Inet6Address && raw.length == 16) {
            // Check IPv4-mapped IPv6 (::ffff:a.b.c.d)
            if (isIpv4MappedIpv6(raw)) {
                byte[] v4 = new byte[]{raw[12], raw[13], raw[14], raw[15]};
                return isPublicIpv4(v4);
            }
            // Check IPv6 Unique Local Address (fc00::/7)
            int firstByte = raw[0] & 0xFF;
            if ((firstByte & 0xFE) == 0xFC) {
                return false;
            }
            // Check IPv6 link-local (fe80::/10)
            int secondByte = raw[1] & 0xFF;
            if (firstByte == 0xFE && (secondByte & 0xC0) == 0x80) {
                return false;
            }
            // Check IPv6 documentation (2001:db8::/32)
            if (firstByte == 0x20 && secondByte == 0x01 && (raw[2] & 0xFF) == 0x0D && (raw[3] & 0xFF) == 0xB8) {
                return false;
            }
            return true;
        }

        return false;
    }

    private static boolean isPublicIpv4(byte[] b) {
        int b0 = b[0] & 0xFF;
        int b1 = b[1] & 0xFF;
        int b2 = b[2] & 0xFF;

        // 0.0.0.0/8 (unspecified / current network)
        if (b0 == 0) return false;
        // 10.0.0.0/8 (RFC1918 private)
        if (b0 == 10) return false;
        // 100.64.0.0/10 (Carrier-grade NAT)
        if (b0 == 100 && b1 >= 64 && b1 <= 127) return false;
        // 127.0.0.0/8 (loopback)
        if (b0 == 127) return false;
        // 169.254.0.0/16 (link-local & cloud metadata 169.254.169.254)
        if (b0 == 169 && b1 == 254) return false;
        // 172.16.0.0/12 (RFC1918 private)
        if (b0 == 172 && b1 >= 16 && b1 <= 31) return false;
        // 192.0.0.0/24, 192.0.2.0/24 (IETF / TEST-NET-1)
        if (b0 == 192 && b1 == 0 && (b2 == 0 || b2 == 2)) return false;
        // 192.168.0.0/16 (RFC1918 private)
        if (b0 == 192 && b1 == 168) return false;
        // 198.18.0.0/15 (benchmarking)
        if (b0 == 198 && (b1 == 18 || b1 == 19)) return false;
        // 224.0.0.0/4 (multicast) & 240.0.0.0/4 (reserved/broadcast)
        if (b0 >= 224) return false;

        return true;
    }

    private static boolean isIpv4MappedIpv6(byte[] b) {
        for (int i = 0; i < 10; i++) {
            if (b[i] != 0) return false;
        }
        return (b[10] & 0xFF) == 0xFF && (b[11] & 0xFF) == 0xFF;
    }
}
