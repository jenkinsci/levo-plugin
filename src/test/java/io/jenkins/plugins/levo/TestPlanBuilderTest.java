package io.jenkins.plugins.levo;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import org.jenkinsci.plugins.plaincredentials.impl.StringCredentialsImpl;
import org.jenkinsci.plugins.structs.describable.DescribableModel;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.TestExtension;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

import com.cloudbees.plugins.credentials.CredentialsScope;
import com.cloudbees.plugins.credentials.SystemCredentialsProvider;

import hudson.Functions;
import hudson.Launcher;
import hudson.LauncherDecorator;
import hudson.Proc;
import hudson.model.FreeStyleBuild;
import hudson.model.FreeStyleProject;
import hudson.model.Node;
import hudson.model.Result;
import hudson.util.Secret;
import io.jenkins.plugins.levo.credentials.LevoCLICredentialsImpl;

/**
 * Runs the step end to end against a fake {@code docker} executable that records its arguments, the mode of the
 * environment file while the CLI "runs", and exits with a configurable code.
 */
@WithJenkins
class TestPlanBuilderTest {

    private static final String AUTH_KEY = "levo-super-secret-key-123";
    private static final String ENV_SECRET = "password: env-file-secret-456";

    /** Where the fake docker lives; read by {@link FakeDocker}. Tests in a class run sequentially. */
    static volatile Path fakeDir;

    @TempDir
    Path tmp;

    @BeforeEach
    void setUp() throws IOException {
        assumeFalse(Functions.isWindows(), "the fake docker is a shell script");
        fakeDir = tmp;
        Path script = tmp.resolve("docker");
        Files.writeString(script, String.join("\n",
                "#!/bin/bash",
                "D='" + tmp + "'",
                "printf '%s\\n' \"$*\" >> \"$D/calls.log\"",
                "ws=''",
                "for a in \"$@\"; do case \"$a\" in *:/home/levo/work:rw) ws=\"${a%%:/home/levo/work:rw}\";; esac; done",
                "for a in \"$@\"; do case \"$a\" in login) exit \"$(cat \"$D/loginexit\" 2>/dev/null || echo 0)\";; esac; done",
                "for a in \"$@\"; do case \"$a\" in test|remote-test-run)",
                "  f=\"$ws/environment.yaml\"",
                "  if [ -f \"$f\" ]; then { stat -c %a \"$f\" 2>/dev/null || stat -f %Lp \"$f\"; } > \"$D/envperm\"; fi",
                "  echo 'fake levo running'",
                "  exit \"$(cat \"$D/exitcode\" 2>/dev/null || echo 0)\";;",
                "esac; done",
                "exit 0",
                ""), StandardCharsets.UTF_8);
        assertTrue(script.toFile().setExecutable(true));
    }

    private void exitCode(int code) throws IOException {
        Files.writeString(tmp.resolve("exitcode"), Integer.toString(code), StandardCharsets.UTF_8);
    }

    private List<String> calls() throws IOException {
        Path log = tmp.resolve("calls.log");
        return Files.exists(log) ? Files.readAllLines(log, StandardCharsets.UTF_8) : new ArrayList<>();
    }

    private static void addLevoCredentials() throws IOException {
        SystemCredentialsProvider.getInstance().getCredentials().add(new LevoCLICredentialsImpl(
                CredentialsScope.GLOBAL, "levo", "levo", "org-1", Secret.fromString(AUTH_KEY), null));
        SystemCredentialsProvider.getInstance().save();
    }

    private static TestPlanBuilder testPlanStep() {
        TestPlanBuilder b = new TestPlanBuilder();
        b.setLevoCredentialsId("levo");
        b.setExecutionMode("testPlan");
        b.setTestPlan("lrn:test-plan");
        b.setTarget("https://target.example");
        return b;
    }

    private static TestPlanBuilder remoteStep() {
        TestPlanBuilder b = new TestPlanBuilder();
        b.setLevoCredentialsId("levo");
        b.setExecutionMode("remoteTestRun");
        b.setAppName("app");
        b.setEnvironment("staging");
        b.setDataSource("Traces");
        b.setRunOn("cloud");
        b.setTargetUrl("https://target.example");
        b.setFailSeverity("high");
        return b;
    }

    @Test
    void nonZeroExitFailsTheBuild(JenkinsRule j) throws Exception {
        addLevoCredentials();
        exitCode(3);
        FreeStyleProject p = j.createFreeStyleProject();
        p.getBuildersList().add(testPlanStep());
        FreeStyleBuild b = j.buildAndAssertStatus(Result.FAILURE, p);
        j.assertLogContains("Levo CLI exited with code 3", b);
        // The "Fail severity" hint only applies to Remote Test Run mode.
        j.assertLogNotContains("Fail severity", b);
    }

    @Test
    void zeroExitPasses(JenkinsRule j) throws Exception {
        addLevoCredentials();
        exitCode(0);
        FreeStyleProject p = j.createFreeStyleProject();
        p.getBuildersList().add(testPlanStep());
        j.buildAndAssertSuccess(p);
    }

    @Test
    void nonZeroExitWithOptOutMarksUnstable(JenkinsRule j) throws Exception {
        addLevoCredentials();
        exitCode(1);
        FreeStyleProject p = j.createFreeStyleProject();
        TestPlanBuilder step = testPlanStep();
        step.setFailBuildOnError(false);
        p.getBuildersList().add(step);
        FreeStyleBuild b = j.buildAndAssertStatus(Result.UNSTABLE, p);
        j.assertLogContains("Levo CLI exited with code 1", b);
    }

    @Test
    void failBuildOnErrorDefaultsToTrueAndIsAPipelineParameter() {
        assertTrue(new TestPlanBuilder().isFailBuildOnError());
        assertNotNull(new DescribableModel<>(TestPlanBuilder.class).getParameter("failBuildOnError"));
    }

    @Test
    void missingCredentialsFailTheBuild(JenkinsRule j) throws Exception {
        FreeStyleProject p = j.createFreeStyleProject();
        p.getBuildersList().add(testPlanStep());
        FreeStyleBuild b = j.buildAndAssertStatus(Result.FAILURE, p);
        j.assertLogContains("Levo Credentials not found", b);
        assertTrue(calls().isEmpty(), "docker must not be called without credentials");
    }

    @Test
    void missingSecretEnvironmentFailsTheBuild(JenkinsRule j) throws Exception {
        addLevoCredentials();
        FreeStyleProject p = j.createFreeStyleProject();
        TestPlanBuilder step = testPlanStep();
        step.setSecretEnvironmentId("does-not-exist");
        p.getBuildersList().add(step);
        FreeStyleBuild b = j.buildAndAssertStatus(Result.FAILURE, p);
        j.assertLogContains("Defined Secret Environment not found", b);
        assertTrue(calls().isEmpty(), "docker must not be called without the environment secret");
    }

    @Test
    void remoteTestRunKeepsTheKeyOutOfTheLogAndHintsAtFailSeverity(JenkinsRule j) throws Exception {
        addLevoCredentials();
        exitCode(2);
        FreeStyleProject p = j.createFreeStyleProject();
        p.getBuildersList().add(remoteStep());
        FreeStyleBuild b = j.buildAndAssertStatus(Result.FAILURE, p);
        j.assertLogNotContains(AUTH_KEY, b);
        j.assertLogContains("login -k ******", b);
        j.assertLogContains("--key ******", b);
        j.assertLogContains("Fail severity", b);
        // The released CLI only reads the key from -k/--key, so it is still passed to docker on argv.
        assertTrue(calls().stream().anyMatch(c -> c.contains("remote-test-run") && c.contains("--key " + AUTH_KEY)));
    }

    @Test
    void environmentFileIsOwnerOnlyAndDeletedAfterTheRun(JenkinsRule j) throws Exception {
        addLevoCredentials();
        SystemCredentialsProvider.getInstance().getCredentials().add(new StringCredentialsImpl(
                CredentialsScope.GLOBAL, "env", "env", Secret.fromString(ENV_SECRET)));
        exitCode(1);
        FreeStyleProject p = j.createFreeStyleProject();
        TestPlanBuilder step = testPlanStep();
        step.setSecretEnvironmentId("env");
        p.getBuildersList().add(step);
        FreeStyleBuild b = j.buildAndAssertStatus(Result.FAILURE, p);
        assertEquals("600", Files.readString(tmp.resolve("envperm"), StandardCharsets.UTF_8).trim());
        File envFile = new File(b.getWorkspace().getRemote(), "environment.yaml");
        assertFalse(envFile.exists(), "environment file must be deleted after the run, even on failure");
        j.assertLogNotContains("env-file-secret-456", b);
    }

    @Test
    void symlinkedEnvironmentFileInTheWorkspaceIsReplacedNotFollowed(JenkinsRule j) throws Exception {
        addLevoCredentials();
        SystemCredentialsProvider.getInstance().getCredentials().add(new StringCredentialsImpl(
                CredentialsScope.GLOBAL, "env", "env", Secret.fromString(ENV_SECRET)));
        exitCode(0);
        FreeStyleProject p = j.createFreeStyleProject();
        TestPlanBuilder step = testPlanStep();
        step.setSecretEnvironmentId("env");
        p.getBuildersList().add(step);
        // As if the checked-out repository committed environment.yaml as a symlink to a file outside the workspace.
        Path outside = tmp.resolve("outside.txt");
        Files.writeString(outside, "original", StandardCharsets.UTF_8);
        Path ws = Path.of(j.jenkins.getWorkspaceFor(p).getRemote());
        Files.createDirectories(ws);
        Files.createSymbolicLink(ws.resolve("environment.yaml"), outside);

        j.buildAndAssertSuccess(p);
        assertEquals("original", Files.readString(outside, StandardCharsets.UTF_8), "the secret must not be written through the link");
        assertEquals("600", Files.readString(tmp.resolve("envperm"), StandardCharsets.UTF_8).trim());
        assertFalse(Files.exists(ws.resolve("environment.yaml"), java.nio.file.LinkOption.NOFOLLOW_LINKS),
                "neither the secret file nor the link may survive the run");
    }

    @Test
    void failedLoginStillLogsOutAndRemovesTheEnvironmentFile(JenkinsRule j) throws Exception {
        addLevoCredentials();
        Files.writeString(tmp.resolve("loginexit"), "1", StandardCharsets.UTF_8);
        FreeStyleProject p = j.createFreeStyleProject();
        p.getBuildersList().add(testPlanStep());
        j.buildAndAssertStatus(Result.FAILURE, p);
        List<String> calls = calls();
        int login = -1;
        for (int i = 0; i < calls.size(); i++) {
            if (calls.get(i).contains(" login ")) {
                login = i;
            }
        }
        assertTrue(login >= 0, "login must have been attempted");
        assertTrue(calls.subList(login + 1, calls.size()).stream().anyMatch(c -> c.endsWith(" logout")),
                "cleanup (logout) must run after a failure between login and the run: " + calls);
        assertFalse(calls.stream().anyMatch(c -> c.contains(" test ")), "the run must not start after a failed login");
    }

    @Test
    void appNameModeWithoutTargetFailsBeforeLoggingIn(JenkinsRule j) throws Exception {
        addLevoCredentials();
        FreeStyleProject p = j.createFreeStyleProject();
        TestPlanBuilder step = new TestPlanBuilder();
        step.setLevoCredentialsId("levo");
        step.setExecutionMode("appName");
        step.setAppName("app");
        step.setEnvironment("staging");
        p.getBuildersList().add(step);
        FreeStyleBuild b = j.buildAndAssertStatus(Result.FAILURE, p);
        j.assertLogContains("Target URL is required when using Application Name mode", b);
        assertFalse(calls().stream().anyMatch(c -> c.contains(" login ")), "no login for a configuration error");
    }

    /** Points every {@code docker} invocation of the build at the fake script. */
    @TestExtension
    public static class FakeDocker extends LauncherDecorator {
        @Override
        public Launcher decorate(Launcher launcher, Node node) {
            return new Launcher.DecoratedLauncher(launcher) {
                @Override
                public Proc launch(ProcStarter starter) throws IOException {
                    List<String> cmds = starter.cmds();
                    Path dir = fakeDir;
                    if (dir != null && !cmds.isEmpty() && "docker".equals(cmds.get(0))) {
                        List<String> replaced = new ArrayList<>(cmds);
                        replaced.set(0, dir.resolve("docker").toString());
                        starter.cmds(replaced);
                    }
                    return super.launch(starter);
                }
            };
        }
    }
}
