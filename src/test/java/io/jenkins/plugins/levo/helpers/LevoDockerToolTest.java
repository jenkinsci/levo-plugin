package io.jenkins.plugins.levo.helpers;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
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
}
