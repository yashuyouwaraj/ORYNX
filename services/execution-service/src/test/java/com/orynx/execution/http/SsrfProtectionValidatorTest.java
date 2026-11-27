package com.orynx.execution.http;

import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.URI;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SsrfProtectionValidatorTest {

    @Test
    void blocksAllRestrictedIpv4AndIpv6AndMetadataAddresses() {
        SsrfProtectionValidator validator = new SsrfProtectionValidator(new HttpExecutionProperties());

        String[] blockedUrls = {
                "http://127.0.0.1/admin",
                "http://0.0.0.0/",
                "http://10.0.0.1/internal",
                "http://172.16.0.1/internal",
                "http://192.168.1.1/router",
                "http://169.254.169.254/latest/meta-data/",
                "http://100.64.0.1/cgnat",
                "http://224.0.0.1/multicast",
                "http://[::1]/loopback",
                "http://[fe80::1]/link-local",
                "http://[fd00::1]/ula",
                "http://[::ffff:127.0.0.1]/mapped-loopback",
                "http://[::ffff:169.254.169.254]/mapped-metadata",
                "http://localhost/health",
                "http://localhost./trailing-dot",
                "http://metadata.google.internal/computeMetadata/v1/"
        };

        for (String url : blockedUrls) {
            assertThatThrownBy(() -> validator.validateUrl(url))
                    .as("Expected SSRF block for %s", url)
                    .isInstanceOf(SsrfViolationException.class);
        }
    }

    @Test
    void blocksUnsupportedSchemesMalformedUrlsAndUserInfoConfusion() {
        SsrfProtectionValidator validator = new SsrfProtectionValidator(new HttpExecutionProperties());

        assertThatThrownBy(() -> validator.validateUrl("file:///etc/passwd")).isInstanceOf(SsrfViolationException.class);
        assertThatThrownBy(() -> validator.validateUrl("ftp://example.com/file")).isInstanceOf(SsrfViolationException.class);
        assertThatThrownBy(() -> validator.validateUrl("gopher://127.0.0.1:6379/_INFO")).isInstanceOf(SsrfViolationException.class);
        assertThatThrownBy(() -> validator.validateUrl("not a valid url")).isInstanceOf(SsrfViolationException.class);
        assertThatThrownBy(() -> validator.validateUrl("http://allowed.example.com@93.184.216.34/")).isInstanceOf(SsrfViolationException.class);
    }

    @Test
    void blocksDnsResolvingToPrivateAddressAndPreventsDnsRebindingViaPinnedIp() throws Exception {
        InetAddress publicIp = InetAddress.getByAddress("rebind.example.com", new byte[]{93, (byte) 184, (byte) 216, 34});
        InetAddress privateIp = InetAddress.getByAddress("rebind.example.com", new byte[]{10, 0, 0, 5});

        // Multi-record DNS returning both public and private IP must be rejected
        SsrfProtectionValidator multiRecord = new SsrfProtectionValidator(
                new HttpExecutionProperties(),
                host -> new InetAddress[]{publicIp, privateIp}
        );
        assertThatThrownBy(() -> multiRecord.validateUrl("https://rebind.example.com/api"))
                .isInstanceOf(SsrfViolationException.class);

        // DNS rebinding simulation: 1st lookup returns public IP (pinned), 2nd lookup returns private IP (blocked)
        AtomicInteger calls = new AtomicInteger(0);
        SsrfProtectionValidator rebindValidator = new SsrfProtectionValidator(
                new HttpExecutionProperties(),
                host -> calls.incrementAndGet() == 1 ? new InetAddress[]{publicIp} : new InetAddress[]{privateIp}
        );

        SsrfProtectionValidator.ValidatedTarget target = rebindValidator.validateUrl("https://rebind.example.com/api");
        assertThat(target.pinnedAddress()).isEqualTo(publicIp);
        assertThat(target.originalHost()).isEqualTo("rebind.example.com");

        // Redirect re-validation triggers second lookup -> blocked!
        assertThatThrownBy(() -> rebindValidator.validateRedirect(target.uri(), "https://rebind.example.com/step2"))
                .isInstanceOf(SsrfViolationException.class);
    }

    @Test
    void validatesRedirectsAndEnforcesAllowlistAndBlocklistPolicies() throws Exception {
        InetAddress publicIp = InetAddress.getByAddress("api.trusted.com", new byte[]{93, (byte) 184, (byte) 216, 34});
        HttpExecutionProperties props = new HttpExecutionProperties();
        props.setAllowedHosts("*.trusted.com,exact.example.org");
        props.setBlockedHosts("bad.trusted.com");

        SsrfProtectionValidator validator = new SsrfProtectionValidator(props, host -> {
            if ("127.0.0.1".equals(host)) {
                return new InetAddress[]{InetAddress.getByAddress(new byte[]{127, 0, 0, 1})};
            }
            return new InetAddress[]{publicIp};
        });

        SsrfProtectionValidator.ValidatedTarget ok = validator.validateUrl("https://api.trusted.com/v1");
        assertThat(ok.https()).isTrue();
        assertThat(ok.port()).isEqualTo(443);

        // Blocked subdomain denied even if wildcard allowed
        assertThatThrownBy(() -> validator.validateUrl("https://bad.trusted.com/v1"))
                .isInstanceOf(SsrfViolationException.class);

        // Non-allowlisted host denied
        assertThatThrownBy(() -> validator.validateUrl("https://untrusted.net/v1"))
                .isInstanceOf(SsrfViolationException.class);

        // Redirect to loopback denied
        assertThatThrownBy(() -> validator.validateRedirect(URI.create("https://api.trusted.com/v1"), "http://127.0.0.1/secret"))
                .isInstanceOf(SsrfViolationException.class);
    }
}
