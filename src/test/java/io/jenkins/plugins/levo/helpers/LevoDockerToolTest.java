package io.jenkins.plugins.levo.helpers;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

import hudson.util.ArgumentListBuilder;
import hudson.util.Secret;

@WithJenkins
class LevoDockerToolTest {

    @Test
    void remoteTestRunMasksTheAuthorizationKey(JenkinsRule j) {
        ArgumentListBuilder argb = new ArgumentListBuilder("docker", "run");
        LevoDockerTool.addRemoteTestRunArgs(argb, "app", "staging", null, null, null, null, null, null,
                "https://t", "Traces", "cloud", "high", "none", null, Secret.fromString("abc123secret"), "org-1");
        String printed = argb.toString();
        assertFalse(printed.contains("abc123secret"), printed);
        assertTrue(printed.contains("--key ******"), printed);
        // The real value is still passed to the process.
        assertTrue(argb.toList().contains("abc123secret"));
        assertTrue(argb.toMaskArray()[argb.toList().indexOf("abc123secret")]);
    }

    @Test
    void remoteDastArgs(JenkinsRule j) {
        LevoDockerTool.RemoteDastOptions o = new LevoDockerTool.RemoteDastOptions();
        o.env = "staging";
        o.targetUrl = "https://t.example.com";
        o.authStrategy = "form";
        o.loginUrl = "https://t.example.com/login";
        o.scanDepth = "smart";
        o.scanTimeoutSeconds = 1800;
        o.scanName = "Jenkins #1";
        o.runOn = "on-prem";
        o.runnerGroup = "dc-1";
        o.timeoutSeconds = 3600;
        o.queueTimeoutSeconds = 600;
        ArgumentListBuilder argb = new ArgumentListBuilder();
        LevoDockerTool.addRemoteDastArgs(argb, o, "org-1");
        String printed = argb.toString();
        assertTrue(printed.startsWith("remote-dast-scan --env staging --target-url https://t.example.com --auth-strategy form"), printed);
        assertTrue(printed.contains("--run-on on-prem --runner-group dc-1 --timeout 3600 --queue-timeout 600"));
        assertTrue(printed.contains("--auth-strategy form --login-url https://t.example.com/login --scan-depth smart --scan-timeout 1800"), printed);
        assertTrue(printed.contains("--fail-severity none"), "the plugin gates itself");
        assertTrue(printed.contains("--output-file /home/levo/reports/levo-dast-report.json"));
        assertFalse(printed.contains("--key"), "the key travels in LEVOAI_AUTH_KEY, not on the command line");

        o.targetUrl = "https://t";
        o.configPath = "/home/levo/work/.levo/levo-dast.yml";
        o.runOn = "cloud";
        o.runnerGroup = null;
        argb = new ArgumentListBuilder();
        LevoDockerTool.addRemoteDastArgs(argb, o, "org-1");
        printed = argb.toString();
        assertTrue(printed.contains("--target-url https://t --config /home/levo/work/.levo/levo-dast.yml"), printed);
        assertTrue(printed.contains("--run-on cloud --timeout"), printed);
    }
}
