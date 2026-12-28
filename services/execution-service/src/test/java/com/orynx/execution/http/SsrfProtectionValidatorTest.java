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

    @Test
    void enforcesAllowedPortsAndRejectsMalformedOrDisallowedRedirectPorts() throws Exception {
        InetAddress publicIp = InetAddress.getByAddress("api.example.com", new byte[]{93, (byte) 184, (byte) 216, 34});
        HttpExecutionProperties props = new HttpExecutionProperties();
        SsrfProtectionValidator validator = new SsrfProtectionValidator(props, host -> new InetAddress[]{publicIp});

        // Default dev/docker ports 80 and 443 allowed
        assertThat(validator.validateUrl("http://api.example.com/v1").port()).isEqualTo(80);
        assertThat(validator.validateUrl("https://api.example.com/v1").port()).isEqualTo(443);

        // Disallowed ports rejected before connecting
        for (String url : new String[]{
                "http://api.example.com:22/",
                "http://api.example.com:25/",
                "http://api.example.com:5432/",
                "http://api.example.com:6379/",
                "http://api.example.com:2375/",
                "https://api.example.com:8443/",
                "http://api.example.com:8080/",
                "http://api.example.com:0/",
                "http://api.example.com:65536/",
                "http://api.example.com:080/",
                "http://api.example.com:abc/",
                "http://api.example.com:/"
        }) {
            assertThatThrownBy(() -> validator.validateUrl(url))
                    .as("Expected port rejection for %s", url)
                    .isInstanceOf(SsrfViolationException.class);
        }

        // Redirect to disallowed port rejected
        assertThatThrownBy(() -> validator.validateRedirect(
                URI.create("https://api.example.com/start"),
                "https://api.example.com:8443/next"))
                .isInstanceOf(SsrfViolationException.class);

        // Invalid/blank port config fails closed instead of allowing unrestricted access
        for (String badPorts : new String[]{"", "   ", "*", "80-443", "0", "70000", "80,bad", "080"}) {
            HttpExecutionProperties badProps = new HttpExecutionProperties();
            badProps.setAllowedPorts(badPorts);
            SsrfProtectionValidator badValidator = new SsrfProtectionValidator(badProps, host -> new InetAddress[]{publicIp});
            assertThatThrownBy(() -> badValidator.validateUrl("https://api.example.com/v1"))
                    .as("Expected fail-closed rejection for allowedPorts='%s'", badPorts)
                    .isInstanceOf(SsrfViolationException.class);
        }
    }

    @Test
    void productionProfileDefaultsToPort443AndFailsClosedOnEmptyAllowlist() throws Exception {
        InetAddress publicIp = InetAddress.getByAddress("api.trusted.com", new byte[]{93, (byte) 184, (byte) 216, 34});
        HttpExecutionProperties props = new HttpExecutionProperties();
        SsrfProtectionValidator prodEmpty = new SsrfProtectionValidator(props, host -> new InetAddress[]{publicIp});
        org.springframework.mock.env.MockEnvironment prodEnv = new org.springframework.mock.env.MockEnvironment();
        prodEnv.setActiveProfiles("prod");
        prodEmpty.applyRuntimeEnvironment(prodEnv);

        // Empty allowlist in prod fails closed
        assertThatThrownBy(() -> prodEmpty.validateUrl("https://api.trusted.com/v1"))
                .isInstanceOf(SsrfViolationException.class)
                .hasMessageContaining("allowlist");

        // With explicit allowlist, prod still defaults to port 443 only (blocks 80)
        HttpExecutionProperties allowProps = new HttpExecutionProperties();
        allowProps.setAllowedHosts("api.trusted.com");
        SsrfProtectionValidator prodAllowed = new SsrfProtectionValidator(allowProps, host -> new InetAddress[]{publicIp});
        prodAllowed.applyRuntimeEnvironment(prodEnv);

        assertThat(prodAllowed.validateUrl("https://api.trusted.com/v1").port()).isEqualTo(443);
        assertThatThrownBy(() -> prodAllowed.validateUrl("http://api.trusted.com/v1"))
                .isInstanceOf(SsrfViolationException.class)
                .hasMessageContaining("port 80");

        // Explicit allowed-ports property in staging is respected
        org.springframework.mock.env.MockEnvironment stagingEnv = new org.springframework.mock.env.MockEnvironment();
        stagingEnv.setActiveProfiles("staging");
        stagingEnv.setProperty("orynx.execution.http.allowed-ports", "443,8443");
        HttpExecutionProperties stagingProps = new HttpExecutionProperties();
        stagingProps.setAllowedHosts("api.trusted.com");
        stagingProps.setAllowedPorts("443,8443");
        SsrfProtectionValidator stagingValidator = new SsrfProtectionValidator(stagingProps, host -> new InetAddress[]{publicIp});
        stagingValidator.applyRuntimeEnvironment(stagingEnv);
        assertThat(stagingValidator.validateUrl("https://api.trusted.com:8443/v1").port()).isEqualTo(8443);
        assertThatThrownBy(() -> stagingValidator.validateUrl("http://api.trusted.com/v1"))
                .isInstanceOf(SsrfViolationException.class);
    }

    @Test
    void blocksIpv4TestNet23AndIpv6TransitionSpecialRangesWhileAllowingGlobalPublicIps() throws Exception {
        SsrfProtectionValidator validator = new SsrfProtectionValidator(new HttpExecutionProperties());

        String[] blocked = {
                "http://198.51.100.1/",
                "http://203.0.113.42/",
                "http://192.88.99.1/",
                "http://[64:ff9b::10.0.0.1]/",
                "http://[64:ff9b:1::1]/",
                "http://[2002:7f00:1::]/",
                "http://[2001:0:4136:e378:8000:63bf:3fff:fdd2]/",
                "http://[100::1]/",
                "http://[2001:2::1]/",
                "http://[2001:20::1]/",
                "http://[::10.0.0.1]/",
                "http://[::127.0.0.1]/"
        };
        for (String url : blocked) {
            assertThatThrownBy(() -> validator.validateUrl(url))
                    .as("Expected SSRF block for %s", url)
                    .isInstanceOf(SsrfViolationException.class);
        }

        // Globally routable IPv4 & IPv6 literals remain allowed (avoid over-blocking)
        assertThat(SsrfProtectionValidator.isPublicRoutableAddress(InetAddress.getByName("93.184.216.34"))).isTrue();
        assertThat(SsrfProtectionValidator.isPublicRoutableAddress(InetAddress.getByName("1.1.1.1"))).isTrue();
        assertThat(SsrfProtectionValidator.isPublicRoutableAddress(InetAddress.getByName("198.51.101.1"))).isTrue();
        assertThat(SsrfProtectionValidator.isPublicRoutableAddress(InetAddress.getByName("203.0.114.1"))).isTrue();
        assertThat(SsrfProtectionValidator.isPublicRoutableAddress(InetAddress.getByName("2606:2800:220:1:248:1893:25c8:1946"))).isTrue();
        assertThat(SsrfProtectionValidator.isPublicRoutableAddress(InetAddress.getByName("2001:4860:4860::8888"))).isTrue();
    }
}
