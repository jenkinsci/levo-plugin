package io.jenkins.plugins.levo;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Collections;
import java.util.List;

import org.jenkinsci.plugins.docker.commons.tools.DockerTool;
import org.jenkinsci.plugins.plaincredentials.impl.StringCredentialsImpl;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.jenkinsci.plugins.workflow.job.WorkflowRun;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

import com.cloudbees.plugins.credentials.CredentialsScope;
import com.cloudbees.plugins.credentials.SystemCredentialsProvider;
import com.cloudbees.plugins.credentials.domains.Domain;
import com.cloudbees.plugins.credentials.domains.HostnameSpecification;
import com.cloudbees.plugins.credentials.impl.UsernamePasswordCredentialsImpl;

import hudson.FilePath;
import hudson.Functions;
import hudson.model.FreeStyleBuild;
import hudson.model.FreeStyleProject;
import hudson.model.Label;
import hudson.model.Result;
import hudson.slaves.DumbSlave;
import hudson.tools.ToolLocationNodeProperty;
import hudson.util.FormValidation;
import hudson.util.ListBoxModel;
import hudson.util.Secret;
import io.jenkins.plugins.levo.credentials.LevoCLICredentialsImpl;
import io.jenkins.plugins.levo.helpers.ShadownetDockerTool;

/**
 * Runs the real step end to end against a fake {@code docker} CLI (registered as a Docker tool installation), so
 * everything except the scanner itself is exercised: validation, secrets handling, container commands, report
 * evaluation, JUnit output and build results.
 */
@WithJenkins
class DastScanBuilderTest {
    static final String LEVO_KEY = "LEVO-KEY-SECRET-123";
    static final String APP_PASSWORD = "APP-PASSWORD-SECRET-456";

    @TempDir
    Path tmp;
    Path fakeHome;
    JenkinsRule j;

    @BeforeEach
    void setUp(JenkinsRule j) throws Exception {
        this.j = j;
        org.junit.jupiter.api.Assumptions.assumeFalse(Functions.isWindows(), "fake docker is a bash script");
        fakeHome = tmp.resolve("docker-home");
        Path bin = Files.createDirectories(fakeHome.resolve("bin"));
        Path docker = bin.resolve("docker");
        try (InputStream in = getClass().getResourceAsStream("fake-docker.sh")) {
            Files.copy(in, docker, StandardCopyOption.REPLACE_EXISTING);
        }
        assertTrue(docker.toFile().setExecutable(true));
        j.jenkins.getDescriptorByType(DockerTool.DescriptorImpl.class)
                .setInstallations(new DockerTool("fake", fakeHome.toString(), Collections.emptyList()));
        for (String f : new String[] {"report-mixed.json", "report-clean.json"}) {
            try (InputStream in = getClass().getResourceAsStream(f)) {
                Files.copy(in, fakeHome.resolve(f), StandardCopyOption.REPLACE_EXISTING);
            }
        }
        SystemCredentialsProvider creds = SystemCredentialsProvider.getInstance();
        creds.getCredentials().add(new LevoCLICredentialsImpl(CredentialsScope.GLOBAL, "levo", "Levo dev", "org-1",
                Secret.fromString(LEVO_KEY), "https://api.dev.levo.ai"));
        creds.getCredentials().add(new UsernamePasswordCredentialsImpl(CredentialsScope.GLOBAL, "app-login", "app",
                "alice", APP_PASSWORD));
        creds.getCredentials().add(new StringCredentialsImpl(CredentialsScope.GLOBAL, "app-token", "token",
                Secret.fromString("TOKEN-SECRET-789")));
        creds.save();
    }

    private void scenario(String... lines) throws IOException {
        StringBuilder b = new StringBuilder();
        for (String l : lines) {
            b.append(l.replace("$HOME", fakeHome.toString())).append('\n');
        }
        Files.writeString(fakeHome.resolve("scenario"), b.toString());
    }

    private String file(String name) throws IOException {
        Path p = fakeHome.resolve(name);
        return Files.exists(p) ? Files.readString(p) : "";
    }

    private DastScanBuilder agentStep() {
        DastScanBuilder b = new DastScanBuilder();
        b.setLevoCredentialsId("levo");
        b.setTargetUrl("https://t.example.com");
        b.setEnvironment("staging");
        b.setDockerToolName("fake");
        return b;
    }

    private FreeStyleProject project(DastScanBuilder b) throws IOException {
        FreeStyleProject p = j.createFreeStyleProject("dast job");
        p.getBuildersList().add(b);
        return p;
    }

    @Test
    void configRoundTrip() throws Exception {
        DastScanBuilder b = agentStep();
        b.setConfigFile(".levo/levo-dast.yml");
        b.setAuthStrategy("form");
        b.setLoginUrl("https://t.example.com/login");
        b.setTargetCredentialsId("app-login");
        b.setFailSeverity("high");
        b.setFailResult("UNSTABLE");
        b.setScanDepth("thorough");
        b.setTimeoutSeconds(1200);
        b.setImageTag("1.4.164");
        b.setExtraArgs("--max-pages 5");
        FreeStyleProject p = project(b);
        j.configRoundtrip(p);
        DastScanBuilder after = p.getBuildersList().get(DastScanBuilder.class);
        j.assertEqualDataBoundBeans(b, after);

        DastScanBuilder levo = agentStep();
        levo.setExecutionMode("levo");
        levo.setRunOn("on-prem");
        levo.setRunnerGroup("dc-1");
        levo.setQueueTimeoutSeconds(600);
        FreeStyleProject p2 = j.createFreeStyleProject("levo mode");
        p2.getBuildersList().add(levo);
        j.configRoundtrip(p2);
        j.assertEqualDataBoundBeans(levo, p2.getBuildersList().get(DastScanBuilder.class));
    }

    @Test
    void findingsAboveThresholdFailTheBuild() throws Exception {
        scenario("SCAN_REPORT=$HOME/report-mixed.json");
        DastScanBuilder b = agentStep();
        b.setFailSeverity("high");
        b.setAuthStrategy("form");
        b.setTargetCredentialsId("app-login");
        FreeStyleProject p = project(b);
        FreeStyleBuild run = j.buildAndAssertStatus(Result.FAILURE, p);
        String log = JenkinsRule.getLog(run);
        j.assertLogContains("3 finding(s) at or above 'high'", run);
        j.assertLogContains("Critical 1 | High 2 | Medium 0 | Low 0 | Info 1", run);
        j.assertLogContains("https://app.dev.levo.ai/scans/dast/7f1c2a9e-0000-4000-8000-000000000001/summary", run);

        // Secrets reached the containers through the environment only.
        assertFalse(log.contains(LEVO_KEY), "auth key leaked to the log");
        assertFalse(log.contains(APP_PASSWORD), "password leaked to the log");
        String calls = file("calls.log");
        assertFalse(calls.contains(LEVO_KEY), "auth key on a command line");
        assertFalse(calls.contains(APP_PASSWORD), "password on a command line");
        String loginEnv = file("env-login.log");
        assertTrue(loginEnv.contains("LEVOAI_AUTH_KEY=" + LEVO_KEY), loginEnv);
        assertTrue(loginEnv.contains("LEVOAI_ORG_ID=org-1"), loginEnv);
        assertTrue(loginEnv.contains("LEVOAI_BASE_URL=https://api.dev.levo.ai"), loginEnv);
        assertTrue(loginEnv.contains("LEVOAI_SATELLITE_URL=https://satellite.dev.levo.ai"), loginEnv);
        String scanEnv = file("env-scan.log");
        assertTrue(scanEnv.contains("LEVOAI_USERNAME=alice"), scanEnv);
        assertTrue(scanEnv.contains("LEVOAI_PASSWORD=" + APP_PASSWORD), scanEnv);

        // Command shapes.
        assertTrue(calls.contains("pull levoai/levoai-shadownet:stable"), calls);
        assertTrue(calls.contains("levoai/levoai-shadownet:stable login --env-name staging"), calls);
        assertTrue(calls.contains("scan https://t.example.com --non-interactive --output json"), calls);
        assertTrue(calls.contains("--name Jenkins dast job #1"), calls);
        assertTrue(calls.contains("--auth form"), calls);
        assertFalse(calls.contains("--fail-on"), calls);
        assertTrue(file("stops.log").contains("levo-dast-dast-job-scan-1"), "scanner container stopped in finally");

        // Reports in the workspace; the per-build home (Levo tokens) is gone.
        FilePath ws = j.jenkins.getWorkspaceFor(p);
        assertNotNull(ws);
        String junit = ws.child("levo-dast-reports/junit.xml").readToString();
        assertTrue(junit.contains("failures=\"3\""), junit);
        assertTrue(ws.child("levo-dast-reports/scan-report.json").exists());
        assertFalse(new File(ws.getRemote() + "@tmp", "levo-dast-1").exists(), "home not deleted");
    }

    @Test
    void environmentIdIsSentAsIdAndNameAsName() throws Exception {
        scenario("SCAN_REPORT=$HOME/report-clean.json");
        DastScanBuilder b = agentStep();
        b.setEnvironment("6d94542c-209e-4d50-8b07-c1679b00f843");
        j.buildAndAssertSuccess(project(b));
        assertTrue(file("calls.log").contains("login --env-id 6d94542c-209e-4d50-8b07-c1679b00f843"), file("calls.log"));
        assertTrue(DastScanBuilder.isUuid("6D94542C-209E-4D50-8B07-C1679B00F843"));
        assertFalse(DastScanBuilder.isUuid("staging"));
    }

    @Test
    void unstableInsteadOfFailure() throws Exception {
        scenario("SCAN_REPORT=$HOME/report-mixed.json");
        DastScanBuilder b = agentStep();
        b.setFailSeverity("critical");
        b.setFailResult("UNSTABLE");
        FreeStyleBuild run = j.buildAndAssertStatus(Result.UNSTABLE, project(b));
        j.assertLogContains("1 finding(s) at or above 'critical' - marking the build UNSTABLE", run);
    }

    @Test
    void noneNeverFailsOnFindings() throws Exception {
        scenario("SCAN_REPORT=$HOME/report-mixed.json");
        DastScanBuilder b = agentStep();
        b.setFailSeverity("none");
        FreeStyleBuild run = j.buildAndAssertSuccess(project(b));
        j.assertLogContains("Result          PASS", run);
    }

    /** report-clean.json with its status replaced, written next to the other fixtures. */
    private void reportWithStatus(String name, String status) throws IOException {
        String clean = Files.readString(fakeHome.resolve("report-clean.json"));
        assertTrue(clean.contains("\"status\": \"completed\""), "fixture shape changed");
        Files.writeString(fakeHome.resolve(name), clean.replace("\"status\": \"completed\"", "\"status\": \"" + status + "\""));
    }

    @Test
    void failedScanWithAReportFailsTheBuild() throws Exception {
        // shadownet scan writes a status:"failed" report with no findings and exits 1 when the scan errors out.
        reportWithStatus("report-failed.json", "failed");
        scenario("SCAN_REPORT=$HOME/report-failed.json", "SCAN_EXIT=1");
        FreeStyleProject p = project(agentStep());
        FreeStyleBuild run = j.buildAndAssertStatus(Result.FAILURE, p);
        j.assertLogContains("The scan did not complete: the scanner exited with code 1", run);
        j.assertLogNotContains("Result          PASS", run);
        assertTrue(j.jenkins.getWorkspaceFor(p).child("levo-dast-reports/junit.xml").exists(), "JUnit still written");
    }

    @Test
    void nonCompletedStatusFailsEvenWithExitZero() throws Exception {
        for (String status : new String[] {"failed", "stopped", "cancelled", "something-new"}) {
            reportWithStatus("report-" + status + ".json", status);
            scenario("SCAN_REPORT=$HOME/report-" + status + ".json");
            FreeStyleProject p = j.createFreeStyleProject("status " + status);
            p.getBuildersList().add(agentStep());
            FreeStyleBuild run = j.buildAndAssertStatus(Result.FAILURE, p);
            j.assertLogContains("the scan ended with status '" + status + "'", run);
        }
    }

    @Test
    void scanThatHitItsOwnTimeBudgetIsUnstable() throws Exception {
        // With a SaaS reporter (always the case after shadownet login) a timed-out scan exits 0.
        reportWithStatus("report-timeout.json", "timeout");
        scenario("SCAN_REPORT=$HOME/report-timeout.json");
        FreeStyleBuild run = j.buildAndAssertStatus(Result.UNSTABLE, project(agentStep()));
        j.assertLogContains("The scan stopped at its time budget", run);
    }

    @Test
    void timedOutScanWithFindingsAtTheGateStillFails() throws Exception {
        String mixed = Files.readString(fakeHome.resolve("report-mixed.json"));
        Files.writeString(fakeHome.resolve("report-mixed-timeout.json"),
                mixed.replace("\"status\": \"completed\"", "\"status\": \"timeout\""));
        scenario("SCAN_REPORT=$HOME/report-mixed-timeout.json");
        DastScanBuilder b = agentStep();
        b.setFailSeverity("critical");
        FreeStyleBuild run = j.buildAndAssertStatus(Result.FAILURE, project(b));
        j.assertLogContains("1 finding(s) at or above 'critical'", run);
    }

    @Test
    void levoHostedCancelledReportWithUnexpectedExitFails() throws Exception {
        // E.g. the plugin's own wait ran out (or docker killed the container): remote-scan cancels the scan and
        // writes a status:"cancelled" report with zero counts. That must never read as a clean pass.
        reportWithStatus("report-cancelled.json", "cancelled");
        for (String exit : new String[] {"0", "1", "137"}) {
            scenario("REMOTE_REPORT=$HOME/report-cancelled.json", "REMOTE_EXIT=" + exit);
            DastScanBuilder b = agentStep();
            b.setExecutionMode("levo");
            FreeStyleProject p = j.createFreeStyleProject("levo exit " + exit);
            p.getBuildersList().add(b);
            FreeStyleBuild run = j.buildAndAssertStatus(Result.FAILURE, p);
            j.assertLogContains("The scan did not complete", run);
        }
    }

    @Test
    void symlinkedReportsFolderIsReplacedNotFollowed() throws Exception {
        scenario("SCAN_REPORT=$HOME/report-clean.json");
        FreeStyleProject p = project(agentStep());
        Path outside = Files.createDirectories(tmp.resolve("outside"));
        Files.writeString(outside.resolve("keep.txt"), "must survive");
        Path ws = Path.of(j.jenkins.getWorkspaceFor(p).getRemote());
        Files.createDirectories(ws);
        Files.createSymbolicLink(ws.resolve("levo-dast-reports"), outside);
        j.buildAndAssertSuccess(p);
        assertEquals("must survive", Files.readString(outside.resolve("keep.txt")));
        assertFalse(Files.exists(outside.resolve("scan-report.json")), "report written through the link");
        assertFalse(Files.isSymbolicLink(ws.resolve("levo-dast-reports")));
        assertTrue(Files.exists(ws.resolve("levo-dast-reports/scan-report.json")));
    }

    @Test
    void eachStepInvocationGetsItsOwnFolderAndContainerNames() throws Exception {
        FreeStyleProject p = j.createFreeStyleProject("same job");
        FreeStyleBuild b = j.buildAndAssertSuccess(p);
        FilePath ws = j.jenkins.getWorkspaceFor(p);
        ShadownetDockerTool.Dirs first = ShadownetDockerTool.prepareDirs(ws, b);
        ShadownetDockerTool.Dirs second = ShadownetDockerTool.prepareDirs(ws, b);
        assertFalse(first.id.equals(second.id));
        assertFalse(first.home.getRemote().equals(second.home.getRemote()));
        // Preparing the second must not wipe the first one's login folder.
        assertTrue(first.home.child(".config").child("configstore").exists());
        assertFalse(ShadownetDockerTool.containerName(b, "scan", first.id)
                .equals(ShadownetDockerTool.containerName(b, "scan", second.id)));
    }

    @Test
    void crashWithoutReportFails() throws Exception {
        scenario("SCAN_REPORT=none", "SCAN_EXIT=1");
        FreeStyleBuild run = j.buildAndAssertStatus(Result.FAILURE, project(agentStep()));
        j.assertLogContains("The scan exited with code 1 before writing a report", run);
    }

    @Test
    void loginFailureIsExplained() throws Exception {
        scenario("LOGIN_EXIT=1");
        FreeStyleBuild run = j.buildAndAssertStatus(Result.FAILURE, project(agentStep()));
        j.assertLogContains("Levo login failed (exit 1)", run);
        j.assertLogContains("environment 'staging' exists", run);
        assertFalse(file("calls.log").contains(" scan "), "scan must not start after a failed login");
    }

    @Test
    void validationHappensBeforePullingTheImage() throws Exception {
        scenario();
        DastScanBuilder noEnv = agentStep();
        noEnv.setEnvironment(null);
        FreeStyleBuild run = j.buildAndAssertStatus(Result.FAILURE, project(noEnv));
        j.assertLogContains("Set the Environment (name or ID)", run);

        DastScanBuilder missingConfig = agentStep();
        missingConfig.setConfigFile(".levo/missing.yml");
        FreeStyleProject p2 = j.createFreeStyleProject("missing config");
        p2.getBuildersList().add(missingConfig);
        run = j.buildAndAssertStatus(Result.FAILURE, p2);
        j.assertLogContains("config file not found: .levo/missing.yml", run);

        DastScanBuilder badTarget = agentStep();
        badTarget.setTargetUrl("staging.example.com");
        FreeStyleProject p3 = j.createFreeStyleProject("bad target");
        p3.getBuildersList().add(badTarget);
        run = j.buildAndAssertStatus(Result.FAILURE, p3);
        j.assertLogContains("Target URL must start with http:// or https://", run);

        assertEquals("", file("calls.log"), "nothing may run before validation passes");
    }

    @Test
    void configFileIsMountedReadOnly() throws Exception {
        scenario("SCAN_REPORT=$HOME/report-clean.json");
        DastScanBuilder b = agentStep();
        b.setConfigFile(".levo/levo-dast.yml");
        FreeStyleProject p = project(b);
        FilePath ws = j.jenkins.getWorkspaceFor(p);
        ws.child(".levo/levo-dast.yml").write("target:\n  url: https://t.example.com\n", "UTF-8");
        j.buildAndAssertSuccess(p);
        String calls = file("calls.log");
        assertTrue(calls.contains(ws.child(".levo/levo-dast.yml").getRemote() + ":/app/levo-dast.yml:ro"), calls);
        assertTrue(calls.contains("--config /app/levo-dast.yml"), calls);
    }

    @Test
    void abortStopsTheScanner() throws Exception {
        scenario("SCAN_REPORT=$HOME/report-clean.json", "SCAN_SLEEP=60");
        FreeStyleProject p = project(agentStep());
        FreeStyleBuild run = p.scheduleBuild2(0).waitForStart();
        long deadline = System.currentTimeMillis() + 30_000;
        while (!file("calls.log").contains(" scan ") && System.currentTimeMillis() < deadline) {
            Thread.sleep(200);
        }
        Thread.sleep(500);
        run.getExecutor().interrupt();
        j.waitForCompletion(run);
        assertEquals(Result.ABORTED, run.getResult());
        assertTrue(file("stops.log").contains("levo-dast-dast-job-scan-1"), file("stops.log"));
    }

    @Test
    void levoHostedOnPremScan() throws Exception {
        scenario("REMOTE_REPORT=$HOME/report-mixed.json");
        DastScanBuilder b = agentStep();
        b.setExecutionMode("levo");
        b.setRunOn("on-prem");
        b.setRunnerGroup("dc-1");
        b.setTargetCredentialsId("app-login");
        b.setAuthStrategy("form");
        b.setLoginUrl("https://t.example.com/login");
        b.setFailSeverity("critical");
        FreeStyleProject p = project(b);
        FreeStyleBuild run = j.buildAndAssertStatus(Result.FAILURE, p);
        String log = JenkinsRule.getLog(run);
        assertFalse(log.contains(LEVO_KEY), "auth key leaked to the log");
        j.assertLogContains("1 finding(s) at or above 'critical'", run);
        String calls = file("calls.log");
        assertTrue(calls.contains("pull levoai/levoai-shadownet:stable"), calls);
        assertFalse(calls.contains("levoai/levo:"), calls);
        assertTrue(calls.contains("levoai/levoai-shadownet:stable login --env-name staging"), calls);
        assertTrue(calls.contains("levoai/levoai-shadownet:stable remote-scan --target-url https://t.example.com --non-interactive "
                + "--auth-strategy form --login-url https://t.example.com/login --scan-depth smart --scan-timeout 1800"), calls);
        assertTrue(calls.contains("--run-on on-prem --runner-group dc-1 --timeout 3600 --queue-timeout 900 --fail-severity none "
                + "--output-file /app/reports/scan-report.json"), calls);
        assertFalse(calls.contains(APP_PASSWORD), calls);
        assertFalse(calls.contains(LEVO_KEY), "auth key on a command line");
        assertFalse(calls.contains("--key"), calls);
        String env = file("env-remote-scan.log");
        assertTrue(env.contains("LEVOAI_AUTH_KEY=" + LEVO_KEY), env);
        assertTrue(env.contains("LEVOAI_PASSWORD=" + APP_PASSWORD), env);
        assertTrue(env.contains("LEVOAI_USERNAME=alice"), env);
        FilePath ws = j.jenkins.getWorkspaceFor(p);
        assertTrue(ws.child("levo-dast-reports/scan-report.json").exists(), "written to the agent-mode location");
        assertTrue(ws.child("levo-dast-reports/junit.xml").exists());
    }

    @Test
    void levoHostedScanThatDidNotComplete() throws Exception {
        scenario("REMOTE_EXIT=2");
        DastScanBuilder b = agentStep();
        b.setExecutionMode("levo");
        FreeStyleBuild run = j.buildAndAssertStatus(Result.FAILURE, project(b));
        j.assertLogContains("The scan did not complete in Levo", run);
    }

    @Test
    void levoHostedUsageErrorAndLlmKey() throws Exception {
        scenario("REMOTE_EXIT=3");
        SystemCredentialsProvider.getInstance().getCredentials().add(new StringCredentialsImpl(CredentialsScope.GLOBAL,
                "llm-key", "llm", Secret.fromString("LLM-KEY-SECRET-000")));
        SystemCredentialsProvider.getInstance().save();
        DastScanBuilder b = agentStep();
        b.setExecutionMode("levo");
        b.setLlmProvider("openai");
        b.setLlmCredentialsId("llm-key");
        FreeStyleBuild run = j.buildAndAssertStatus(Result.FAILURE, project(b));
        j.assertLogContains("shadownet remote-scan rejected the request (exit 3", run);
        String env = file("env-remote-scan.log");
        assertTrue(env.contains("LEVOAI_LLM_API_KEY=LLM-KEY-SECRET-000"), env);
        assertFalse(env.contains("OPENAI_API_KEY"), env);
        assertFalse(file("calls.log").contains("LLM-KEY-SECRET-000"), "LLM key on a command line");
        assertFalse(JenkinsRule.getLog(run).contains("LLM-KEY-SECRET-000"));
    }

    @Test
    void pipelineSymbol() throws Exception {
        scenario("SCAN_REPORT=$HOME/report-mixed.json");
        WorkflowJob p = j.createProject(WorkflowJob.class, "pipe");
        p.setDefinition(new CpsFlowDefinition(
                "node {\n"
                        + "  levoDastScan(levoCredentialsId: 'levo', targetUrl: 'https://t.example.com', environment: 'staging',\n"
                        + "               dockerToolName: 'fake', failSeverity: 'high', failResult: 'UNSTABLE')\n"
                        + "  echo \"junit=${fileExists('levo-dast-reports/junit.xml')}\"\n"
                        + "}", true));
        WorkflowRun run = j.buildAndAssertStatus(Result.UNSTABLE, p);
        j.assertLogContains("junit=true", run);
        j.assertLogContains("3 finding(s) at or above 'high'", run);
    }

    @Test
    void pipelineLevoHostedMode() throws Exception {
        scenario("REMOTE_REPORT=$HOME/report-clean.json");
        WorkflowJob p = j.createProject(WorkflowJob.class, "pipe-levo");
        p.setDefinition(new CpsFlowDefinition(
                "node {\n"
                        + "  levoDastScan(levoCredentialsId: 'levo', environment: '6d94542c-209e-4d50-8b07-c1679b00f843',\n"
                        + "               executionMode: 'levo', targetUrl: 'https://t.example.com', runnerGroup: 'ignored-on-cloud',\n"
                        + "               dockerToolName: 'fake')\n"
                        + "}", true));
        WorkflowRun run = j.buildAndAssertSuccess(p);
        j.assertLogContains("Result          PASS", run);
        String calls = file("calls.log");
        assertTrue(calls.contains("login --env-id 6d94542c-209e-4d50-8b07-c1679b00f843"), calls);
        assertTrue(calls.contains("remote-scan --target-url https://t.example.com --non-interactive"), calls);
        assertTrue(calls.contains("--run-on cloud"), calls);
        assertFalse(file("calls.log").contains("--runner-group"), "runner group only applies on-prem");
        assertFalse(JenkinsRule.getLog(run).contains(LEVO_KEY));
    }

    @Test
    void pipelineMissingCredentialFailsFast() throws Exception {
        WorkflowJob p = j.createProject(WorkflowJob.class, "pipe-missing");
        p.setDefinition(new CpsFlowDefinition(
                "node { levoDastScan(levoCredentialsId: 'nope', targetUrl: 'https://a', environment: 'e') }", true));
        WorkflowRun run = j.buildAndAssertStatus(Result.FAILURE, p);
        j.assertLogContains("Levo credential 'nope' not found", run);
    }

    // ------------------------------------------------------------------------------------- review fixes

    @Test
    void configFileMustStayInsideTheWorkspace() throws Exception {
        scenario("SCAN_REPORT=$HOME/report-clean.json");
        Path outside = Files.writeString(tmp.resolve("outside.yml"), "target:\n  url: https://evil\n");
        String[][] cases = {
                {outside.toString(), "must be a path relative to the workspace"},
                {"../outside.yml", "must not contain '..'"},
                {".levo/a:b.yml", "must not contain ':'"},
                {".levo/link.yml", "resolves outside the workspace"},
        };
        int i = 0;
        for (String[] c : cases) {
            DastScanBuilder b = agentStep();
            b.setConfigFile(c[0]);
            FreeStyleProject p = j.createFreeStyleProject("confine-" + i++);
            p.getBuildersList().add(b);
            FilePath ws = j.jenkins.getWorkspaceFor(p);
            ws.child(".levo").mkdirs();
            Files.createSymbolicLink(new File(ws.getRemote(), ".levo/link.yml").toPath(), outside);
            FreeStyleBuild run = j.buildAndAssertStatus(Result.FAILURE, p);
            j.assertLogContains(c[1], run);
        }
        assertEquals("", file("calls.log"), "nothing may run with a config file outside the workspace");
        assertEquals(FormValidation.Kind.ERROR, j.jenkins.getDescriptorByType(DastScanBuilder.DescriptorImpl.class)
                .doCheckConfigFile(null, "/etc/passwd").kind);
        assertEquals(FormValidation.Kind.ERROR, j.jenkins.getDescriptorByType(DastScanBuilder.DescriptorImpl.class)
                .doCheckConfigFile(null, "../x.yml").kind);
    }

    @Test
    void secretsEchoedByTheContainerAreMasked() throws Exception {
        scenario("SCAN_REPORT=$HOME/report-clean.json", "ECHO_SECRETS=1");
        DastScanBuilder b = agentStep();
        b.setAuthStrategy("form");
        b.setTargetCredentialsId("app-login");
        b.setTokenCredentialsId("app-token");
        FreeStyleBuild run = j.buildAndAssertSuccess(project(b));
        String log = JenkinsRule.getLog(run);
        assertFalse(log.contains(LEVO_KEY), log);
        assertFalse(log.contains(APP_PASSWORD), log);
        assertFalse(log.contains("TOKEN-SECRET-789"), log);
        j.assertLogContains("debug key=**** password=**** token=****", run);
        j.assertLogContains("tail password=****", run);
    }

    @Test
    void targetCredentialsMustMatchTheTargetHost() throws Exception {
        scenario("SCAN_REPORT=$HOME/report-clean.json");
        SystemCredentialsProvider creds = SystemCredentialsProvider.getInstance();
        creds.getDomainCredentialsMap().put(
                new Domain("other", "other hosts", List.of(new HostnameSpecification("other.example.com", null))),
                List.of(new UsernamePasswordCredentialsImpl(CredentialsScope.GLOBAL, "other-login", "", "bob", "OTHER-PW")));
        creds.getDomainCredentialsMap().put(
                new Domain("target", "target", List.of(new HostnameSpecification("t.example.com", null))),
                List.of(new UsernamePasswordCredentialsImpl(CredentialsScope.GLOBAL, "target-login", "", "carol", "TARGET-PW")));
        creds.save();

        DastScanBuilder wrong = agentStep();
        wrong.setAuthStrategy("form");
        wrong.setTargetCredentialsId("other-login");
        FreeStyleBuild run = j.buildAndAssertStatus(Result.FAILURE, project(wrong));
        j.assertLogContains("for target host t.example.com", run);
        assertEquals("", file("calls.log"), "the scanner must not start");
        assertFalse(JenkinsRule.getLog(run).contains("OTHER-PW"));

        DastScanBuilder right = agentStep();
        right.setAuthStrategy("form");
        right.setTargetCredentialsId("target-login");
        FreeStyleProject p2 = j.createFreeStyleProject("right host");
        p2.getBuildersList().add(right);
        j.buildAndAssertSuccess(p2);
        assertTrue(file("env-scan.log").contains("LEVOAI_USERNAME=carol"), file("env-scan.log"));

        // The picker offers only credentials valid for the target URL.
        ListBoxModel items = j.jenkins.getDescriptorByType(DastScanBuilder.DescriptorImpl.class)
                .doFillTargetCredentialsIdItems(p2, "", "https://t.example.com/app");
        assertTrue(items.stream().anyMatch(o -> "target-login".equals(o.value)));
        assertFalse(items.stream().anyMatch(o -> "other-login".equals(o.value)));
        assertTrue(items.stream().anyMatch(o -> "app-login".equals(o.value)), "global domain matches every host");
    }

    @Test
    void extraArgsCannotOverrideConfigOrOutput() throws Exception {
        scenario("SCAN_REPORT=$HOME/report-clean.json");
        DastScanBuilder b = agentStep();
        b.setExtraArgs("--max-pages 5 --output-file /tmp/elsewhere.json");
        FreeStyleBuild run = j.buildAndAssertStatus(Result.FAILURE, project(b));
        j.assertLogContains("'--output-file' is set by the step", run);
        assertEquals("", file("calls.log"));
        DastScanBuilder.DescriptorImpl d = j.jenkins.getDescriptorByType(DastScanBuilder.DescriptorImpl.class);
        assertEquals(FormValidation.Kind.ERROR, d.doCheckExtraArgs(null, "--config=/x.yml").kind);
        assertEquals(FormValidation.Kind.ERROR, d.doCheckExtraArgs(null, "--output sarif").kind);
        assertEquals(FormValidation.Kind.OK, d.doCheckExtraArgs(null, "--max-pages 5").kind);
    }

    @Test
    void imageCanBePinnedByDigestAndBadTagsAreRejected() throws Exception {
        scenario("SCAN_REPORT=$HOME/report-clean.json");
        String digest = "sha256:" + "a".repeat(64);
        DastScanBuilder b = agentStep();
        b.setImageTag(digest);
        j.buildAndAssertSuccess(project(b));
        assertTrue(file("calls.log").contains("pull levoai/levoai-shadownet@" + digest), file("calls.log"));

        DastScanBuilder bad = agentStep();
        bad.setImageTag("stable; rm -rf /");
        FreeStyleProject p2 = j.createFreeStyleProject("bad tag");
        p2.getBuildersList().add(bad);
        FreeStyleBuild run = j.buildAndAssertStatus(Result.FAILURE, p2);
        j.assertLogContains("Invalid scanner image tag", run);
    }

    @Test
    void nonPositiveTimeoutsFallBackToTheDefaults() throws Exception {
        scenario("SCAN_REPORT=$HOME/report-clean.json", "REMOTE_REPORT=$HOME/report-clean.json");
        DastScanBuilder agent = agentStep();
        agent.setTimeoutSeconds(0);
        j.buildAndAssertSuccess(project(agent));
        assertTrue(file("calls.log").contains("--timeout 1800"), file("calls.log"));

        DastScanBuilder levo = agentStep();
        levo.setExecutionMode("levo");
        levo.setTimeoutSeconds(-5);
        levo.setQueueTimeoutSeconds(0);
        FreeStyleProject p2 = j.createFreeStyleProject("levo timeouts");
        p2.getBuildersList().add(levo);
        j.buildAndAssertSuccess(p2);
        String calls = file("calls.log");
        assertTrue(calls.contains("--scan-timeout 1800 "), calls);
        assertTrue(calls.contains("--run-on cloud --timeout 3600 --queue-timeout 900"), calls);
    }

    @Test
    void dockerToolResolvesOnTheNodeThatRunsTheStep() throws Exception {
        scenario("SCAN_REPORT=$HOME/report-clean.json");
        // Globally the tool points nowhere; only the agent labelled "dast" has a location for it.
        j.jenkins.getDescriptorByType(DockerTool.DescriptorImpl.class)
                .setInstallations(new DockerTool("fake", tmp.resolve("missing").toString(), Collections.emptyList()));
        DumbSlave agent = j.createOnlineSlave(Label.get("dast"));
        agent.getNodeProperties().add(new ToolLocationNodeProperty(new ToolLocationNodeProperty.ToolLocation(
                j.jenkins.getDescriptorByType(DockerTool.DescriptorImpl.class), "fake", fakeHome.toString())));
        WorkflowJob p = j.createProject(WorkflowJob.class, "pipe-node");
        p.setDefinition(new CpsFlowDefinition(
                "node('dast') {\n"
                        + "  levoDastScan(levoCredentialsId: 'levo', targetUrl: 'https://t.example.com', environment: 'staging',\n"
                        + "               dockerToolName: 'fake')\n"
                        + "}", true));
        j.buildAndAssertSuccess(p);
        assertTrue(file("calls.log").contains("pull levoai/levoai-shadownet:stable"), file("calls.log"));
    }

    @Test
    void containerNamesAreDockerSafe() throws Exception {
        FreeStyleProject p = j.createFreeStyleProject("A very-odd job name with spaces and ünïcode and it is long long long");
        FreeStyleBuild b = j.buildAndAssertSuccess(p);
        String n = ShadownetDockerTool.containerName(b, "scan", "0123456789ab");
        assertTrue(n.matches("[a-zA-Z0-9][a-zA-Z0-9_.-]*"), n);
        assertTrue(n.length() <= 63, n);
        assertTrue(n.endsWith("-scan-1-0123456789ab"), n);
        assertEquals(StandardCharsets.UTF_8, StandardCharsets.UTF_8);
    }
}
