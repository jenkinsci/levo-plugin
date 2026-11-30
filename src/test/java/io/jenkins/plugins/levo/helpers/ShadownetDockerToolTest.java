package io.jenkins.plugins.levo.helpers;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import hudson.util.ArgumentListBuilder;

class ShadownetDockerToolTest {

    @Test
    void scanCommandShape() {
        Map<String, String> secrets = ShadownetDockerTool.secrets();
        secrets.put("LEVOAI_AUTH_KEY", "super-secret-key");
        secrets.put("LEVOAI_PASSWORD", "hunter2");
        secrets.put("LEVOAI_TOKEN", "");
        List<String> names = ShadownetDockerTool.presentNames(secrets);
        assertEquals(List.of("LEVOAI_AUTH_KEY", "LEVOAI_PASSWORD"), names);

        ArgumentListBuilder a = ShadownetDockerTool.dockerRun("docker", "/ws@tmp/levo-dast-1", "/ws/levo-dast-reports",
                "1000:1000", "levo-dast-job-scan-1", "/ws/.levo/levo-dast.yml", names);
        a.add(ShadownetDockerTool.image(null));
        ShadownetDockerTool.ScanOptions o = new ShadownetDockerTool.ScanOptions();
        o.targetUrl = "https://t.example.com";
        o.scanName = "Jenkins job #1";
        o.scanDepth = "smart";
        o.timeoutSeconds = 900;
        o.authStrategy = "form";
        o.loginUrl = "https://t.example.com/login";
        o.hasConfigFile = true;
        o.extraArgs = "--max-pages 5";
        ShadownetDockerTool.addScanArgs(a, o);
        String cmd = a.toString();
        List<String> argv = a.toList();

        assertTrue(argv.contains("--shm-size=2g"));
        assertTrue(argv.contains("--rm"));
        assertTrue(cmd.contains("--user 1000:1000"));
        assertTrue(cmd.contains("-v /ws/.levo/levo-dast.yml:/app/levo-dast.yml:ro"));
        assertTrue(cmd.contains("levoai/levoai-shadownet:stable scan https://t.example.com --config /app/levo-dast.yml --non-interactive"), cmd);
        assertTrue(cmd.contains("--output json --output-file /app/reports/scan-report.json"));
        assertTrue(cmd.contains("--auth form --login-url https://t.example.com/login"));
        assertTrue(cmd.endsWith("--max-pages 5"));
        assertTrue(argv.contains("LEVOAI_PASSWORD"), "forwarded by name");
        assertFalse(argv.contains("LEVOAI_TOKEN"), "empty secrets are not forwarded");
        assertFalse(cmd.contains("--fail-on"), "the plugin gates itself");
        assertFalse(cmd.contains("--send-issues"));
        assertFalse(cmd.contains("super-secret-key"));
        assertFalse(cmd.contains("hunter2"));
    }

    @Test
    void noAuthNoConfig() {
        ArgumentListBuilder a = ShadownetDockerTool.dockerRun("docker", "/h", "/r", null, "n", null, List.of());
        a.add("img");
        ShadownetDockerTool.ScanOptions o = new ShadownetDockerTool.ScanOptions();
        o.targetUrl = "https://t";
        o.authStrategy = "none";
        ShadownetDockerTool.addScanArgs(a, o);
        String cmd = a.toString();
        assertFalse(cmd.contains("--user"));
        assertFalse(cmd.contains("--auth"));
        assertFalse(cmd.contains("--config"));
        assertFalse(cmd.contains("levo-dast.yml"));
        assertTrue(cmd.contains("--scan-depth smart"));
    }

    @Test
    void loginArgs() {
        ArgumentListBuilder a = new ArgumentListBuilder();
        ShadownetDockerTool.addLoginArgs(a, null, "staging");
        assertEquals("login --env-name staging", a.toString());
        a = new ArgumentListBuilder();
        ShadownetDockerTool.addLoginArgs(a, "env-1", "staging");
        assertEquals("login --env-id env-1", a.toString());
    }

    @Test
    void imageTag() {
        assertEquals("levoai/levoai-shadownet:stable", ShadownetDockerTool.image(" "));
        assertEquals("levoai/levoai-shadownet:1.4.164", ShadownetDockerTool.image("1.4.164"));
    }
}
