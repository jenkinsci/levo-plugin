/*
 * Copyright 2026 Levo Inc
 *
 *    Licensed under the Apache License, Version 2.0 (the "License");
 *    you may not use this file except in compliance with the License.
 *    You may obtain a copy of the License at
 *
 *        http://www.apache.org/licenses/LICENSE-2.0
 *
 *    Unless required by applicable law or agreed to in writing, software
 *    distributed under the License is distributed on an "AS IS" BASIS,
 *    WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *    See the License for the specific language governing permissions and
 *    limitations under the License.
 */

package io.jenkins.plugins.levo;

import java.io.File;
import java.io.IOException;
import java.io.PrintStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import org.jenkinsci.Symbol;
import org.jenkinsci.plugins.plaincredentials.StringCredentials;
import org.kohsuke.stapler.AncestorInPath;
import org.kohsuke.stapler.DataBoundConstructor;
import org.kohsuke.stapler.DataBoundSetter;
import org.kohsuke.stapler.QueryParameter;
import org.kohsuke.stapler.verb.POST;

import com.cloudbees.plugins.credentials.CredentialsMatchers;
import com.cloudbees.plugins.credentials.CredentialsProvider;
import com.cloudbees.plugins.credentials.common.StandardListBoxModel;
import com.cloudbees.plugins.credentials.common.StandardUsernamePasswordCredentials;
import com.cloudbees.plugins.credentials.domains.DomainRequirement;
import com.cloudbees.plugins.credentials.domains.URIRequirementBuilder;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.AbortException;
import hudson.EnvVars;
import hudson.Extension;
import hudson.FilePath;
import hudson.Launcher;
import hudson.Util;
import hudson.model.AbstractProject;
import hudson.model.Item;
import hudson.model.Result;
import hudson.model.Run;
import hudson.model.TaskListener;
import hudson.remoting.VirtualChannel;
import hudson.security.ACL;
import hudson.tasks.BuildStepDescriptor;
import hudson.tasks.Builder;
import hudson.util.ArgumentListBuilder;
import hudson.util.FormValidation;
import hudson.util.ListBoxModel;
import io.jenkins.plugins.levo.credentials.LevoCLICredentials;
import io.jenkins.plugins.levo.helpers.DastReport;
import io.jenkins.plugins.levo.helpers.LevoUrls;
import io.jenkins.plugins.levo.helpers.ShadownetDockerTool;
import jenkins.MasterToSlaveFileCallable;
import jenkins.model.Jenkins;
import jenkins.tasks.SimpleBuildStep;

/**
 * Build step "Levo DAST Scan" ({@code levoDastScan} in Pipeline): scans a web application with the Levo DAST
 * engine, sends findings to Levo and passes/fails the build on a severity threshold.
 *
 * <ul>
 *   <li><b>agent</b> mode runs {@code levoai/levoai-shadownet} in Docker on the build agent.</li>
 *   <li><b>levo</b> mode runs {@code shadownet remote-scan} from the same image: the scan runs on Levo Cloud or an
 *       on-prem DAST runner and the step waits for it.</li>
 * </ul>
 * Both modes produce {@code levo-dast-reports/scan-report.json} and {@code levo-dast-reports/junit.xml}.
 */
public class DastScanBuilder extends Builder implements SimpleBuildStep {
    public static final String MODE_AGENT = "agent";
    public static final String MODE_LEVO = "levo";
    static final String DEFAULT_SCAN_NAME = "Jenkins ${JOB_NAME} #${BUILD_NUMBER}";

    private String levoCredentialsId;
    private String executionMode = MODE_AGENT;
    private String targetUrl;
    /** Levo environment name or ID (a UUID is treated as an ID). */
    private String environment;
    private String scanName;
    private String configFile;
    private String authStrategy = "none";
    private String loginUrl;
    private String targetCredentialsId;
    private String tokenCredentialsId;
    private String llmProvider;
    private String llmCredentialsId;
    private String scanDepth = "smart";
    private int timeoutSeconds = 1800;
    private String failSeverity = "critical";
    private String failResult = "FAILURE";
    private String imageTag = ShadownetDockerTool.DEFAULT_TAG;
    private String satelliteUrl;
    private String extraArgs;
    // Levo-hosted mode
    private String runOn = "cloud";
    private String runnerGroup;
    private int queueTimeoutSeconds = 900;
    private String dockerToolName;

    @DataBoundConstructor
    public DastScanBuilder() {
        // All fields are optional setters so Pipeline callers only pass what they need.
    }

    // ---------------------------------------------------------------------------------------------- getters/setters

    public String getLevoCredentialsId() {
        return levoCredentialsId;
    }

    @DataBoundSetter
    public void setLevoCredentialsId(String levoCredentialsId) {
        this.levoCredentialsId = Util.fixEmptyAndTrim(levoCredentialsId);
    }

    public String getExecutionMode() {
        return executionMode;
    }

    @DataBoundSetter
    public void setExecutionMode(String executionMode) {
        this.executionMode = MODE_LEVO.equals(Util.fixEmptyAndTrim(executionMode)) ? MODE_LEVO : MODE_AGENT;
    }

    public String getTargetUrl() {
        return targetUrl;
    }

    @DataBoundSetter
    public void setTargetUrl(String targetUrl) {
        this.targetUrl = Util.fixEmptyAndTrim(targetUrl);
    }





    public String getEnvironment() {
        return environment;
    }

    /** Levo environment name (e.g. {@code staging}) or ID. Required: without it findings are not sent to Levo. */
    @DataBoundSetter
    public void setEnvironment(String environment) {
        this.environment = Util.fixEmptyAndTrim(environment);
    }

    public String getScanName() {
        return scanName;
    }

    @DataBoundSetter
    public void setScanName(String scanName) {
        this.scanName = Util.fixEmptyAndTrim(scanName);
    }

    public String getConfigFile() {
        return configFile;
    }

    @DataBoundSetter
    public void setConfigFile(String configFile) {
        this.configFile = Util.fixEmptyAndTrim(configFile);
    }

    public String getAuthStrategy() {
        return authStrategy;
    }

    @DataBoundSetter
    public void setAuthStrategy(String authStrategy) {
        String v = Util.fixEmptyAndTrim(authStrategy);
        this.authStrategy = v == null ? "none" : v.toLowerCase(Locale.ROOT);
    }

    public String getLoginUrl() {
        return loginUrl;
    }

    @DataBoundSetter
    public void setLoginUrl(String loginUrl) {
        this.loginUrl = Util.fixEmptyAndTrim(loginUrl);
    }

    public String getTargetCredentialsId() {
        return targetCredentialsId;
    }

    @DataBoundSetter
    public void setTargetCredentialsId(String targetCredentialsId) {
        this.targetCredentialsId = Util.fixEmptyAndTrim(targetCredentialsId);
    }

    public String getTokenCredentialsId() {
        return tokenCredentialsId;
    }

    @DataBoundSetter
    public void setTokenCredentialsId(String tokenCredentialsId) {
        this.tokenCredentialsId = Util.fixEmptyAndTrim(tokenCredentialsId);
    }

    public String getLlmProvider() {
        return llmProvider;
    }

    @DataBoundSetter
    public void setLlmProvider(String llmProvider) {
        this.llmProvider = Util.fixEmptyAndTrim(llmProvider);
    }

    public String getLlmCredentialsId() {
        return llmCredentialsId;
    }

    @DataBoundSetter
    public void setLlmCredentialsId(String llmCredentialsId) {
        this.llmCredentialsId = Util.fixEmptyAndTrim(llmCredentialsId);
    }

    public String getScanDepth() {
        return scanDepth;
    }

    @DataBoundSetter
    public void setScanDepth(String scanDepth) {
        this.scanDepth = "thorough".equals(Util.fixEmptyAndTrim(scanDepth)) ? "thorough" : "smart";
    }

    public int getTimeoutSeconds() {
        return timeoutSeconds;
    }

    @DataBoundSetter
    public void setTimeoutSeconds(int timeoutSeconds) {
        this.timeoutSeconds = timeoutSeconds;
    }

    public String getFailSeverity() {
        return failSeverity;
    }

    @DataBoundSetter
    public void setFailSeverity(String failSeverity) {
        String v = Util.fixEmptyAndTrim(failSeverity);
        this.failSeverity = v == null ? "critical" : v.toLowerCase(Locale.ROOT);
    }

    public String getFailResult() {
        return failResult;
    }

    @DataBoundSetter
    public void setFailResult(String failResult) {
        this.failResult = "UNSTABLE".equalsIgnoreCase(Util.fixEmptyAndTrim(failResult)) ? "UNSTABLE" : "FAILURE";
    }

    public String getImageTag() {
        return imageTag;
    }

    @DataBoundSetter
    public void setImageTag(String imageTag) {
        String v = Util.fixEmptyAndTrim(imageTag);
        this.imageTag = v == null ? ShadownetDockerTool.DEFAULT_TAG : v;
    }

    public String getSatelliteUrl() {
        return satelliteUrl;
    }

    @DataBoundSetter
    public void setSatelliteUrl(String satelliteUrl) {
        this.satelliteUrl = Util.fixEmptyAndTrim(satelliteUrl);
    }

    public String getExtraArgs() {
        return extraArgs;
    }

    @DataBoundSetter
    public void setExtraArgs(String extraArgs) {
        this.extraArgs = Util.fixEmptyAndTrim(extraArgs);
    }







    public String getRunOn() {
        return runOn;
    }

    @DataBoundSetter
    public void setRunOn(String runOn) {
        String v = Util.fixEmptyAndTrim(runOn);
        this.runOn = v != null && (v.equalsIgnoreCase("on-prem") || v.equalsIgnoreCase("onprem")) ? "on-prem" : "cloud";
    }

    public String getRunnerGroup() {
        return runnerGroup;
    }

    @DataBoundSetter
    public void setRunnerGroup(String runnerGroup) {
        this.runnerGroup = Util.fixEmptyAndTrim(runnerGroup);
    }

    public int getQueueTimeoutSeconds() {
        return queueTimeoutSeconds;
    }

    @DataBoundSetter
    public void setQueueTimeoutSeconds(int queueTimeoutSeconds) {
        this.queueTimeoutSeconds = queueTimeoutSeconds;
    }

    public String getDockerToolName() {
        return dockerToolName;
    }

    /** Name of a Docker installation (Manage Jenkins → Tools); empty means {@code docker} on the agent's PATH. */
    @DataBoundSetter
    public void setDockerToolName(String dockerToolName) {
        this.dockerToolName = Util.fixEmptyAndTrim(dockerToolName);
    }

    static final int DEFAULT_TIMEOUT_S = 1800;
    static final int DEFAULT_QUEUE_TIMEOUT_S = 900;

    /** Pipeline bypasses the form checks: a non-positive timeout means the default, not "wait forever". */
    int effectiveTimeoutSeconds() {
        return timeoutSeconds > 0 ? timeoutSeconds : DEFAULT_TIMEOUT_S;
    }

    int effectiveQueueTimeoutSeconds() {
        return queueTimeoutSeconds > 0 ? queueTimeoutSeconds : DEFAULT_QUEUE_TIMEOUT_S;
    }

    /** Defaults for fields missing from configurations saved by an older plugin version. */
    protected Object readResolve() {
        if (executionMode == null) {
            executionMode = MODE_AGENT;
        }
        if (runOn == null) {
            runOn = "cloud";
        }
        if (authStrategy == null) {
            authStrategy = "none";
        }
        if (scanDepth == null) {
            scanDepth = "smart";
        }
        if (failSeverity == null) {
            failSeverity = "critical";
        }
        if (failResult == null) {
            failResult = "FAILURE";
        }
        if (imageTag == null) {
            imageTag = ShadownetDockerTool.DEFAULT_TAG;
        }
        if (timeoutSeconds <= 0) {
            timeoutSeconds = 1800;
        }
        if (queueTimeoutSeconds <= 0) {
            queueTimeoutSeconds = 900;
        }
        return this;
    }

    // ------------------------------------------------------------------------------------------------------ perform

    @Override
    public void perform(@NonNull Run<?, ?> run, @NonNull FilePath workspace, @NonNull EnvVars env,
                        @NonNull Launcher launcher, @NonNull TaskListener listener) throws InterruptedException, IOException {
        PrintStream log = listener.getLogger();

        // 1. Validate everything that can fail before pulling a multi-GB image.
        LevoCLICredentials levo = levoCredentialsId == null ? null : CredentialsProvider.findCredentialById(
                levoCredentialsId, LevoCLICredentials.class, run, Collections.emptyList());
        if (levo == null) {
            throw new AbortException("[Levo DAST] Levo credential '" + levoCredentialsId + "' not found. "
                    + "Add a 'Levo CLI Credentials' credential and select it in the step.");
        }
        if (levo.getAuthorizationKey() == null || levo.getAuthorizationKey().getPlainText().trim().isEmpty()
                || LevoUrls.isBlank(levo.getOrganizationId())) {
            throw new AbortException("[Levo DAST] The Levo credential '" + levoCredentialsId
                    + "' needs both an organization ID and an authorization key.");
        }
        if (!launcher.isUnix()) {
            throw new AbortException("[Levo DAST] Levo DAST Scan requires a Linux (or macOS) agent with Docker; "
                    + "Windows agents are not supported.");
        }
        String expTarget = expand(env, targetUrl);
        String expEnvironment = expand(env, environment);
        String expScanName = expand(env, scanName == null ? DEFAULT_SCAN_NAME : scanName);
        String expConfig = expand(env, configFile);
        if (expEnvironment == null) {
            throw new AbortException("[Levo DAST] Set the Environment (name or ID): without an environment "
                    + "the scanner does not create the scan in Levo and findings are not sent.");
        }
        boolean levoMode = MODE_LEVO.equals(executionMode);
        if (expTarget == null || !(expTarget.startsWith("http://") || expTarget.startsWith("https://"))) {
            throw new AbortException("[Levo DAST] Target URL must start with http:// or https:// (got: "
                    + (expTarget == null ? "nothing" : expTarget) + ")");
        }
        if (workspace.getRemote().contains(":")) {
            throw new AbortException("[Levo DAST] The workspace path contains ':', which Docker cannot mount: "
                    + workspace.getRemote());
        }
        FilePath config = null;
        if (expConfig != null) {
            String problem = configPathProblem(expConfig);
            if (problem != null) {
                throw new AbortException("[Levo DAST] Config file " + problem + " (got: " + expConfig + ")");
            }
            FilePath candidate = workspace.child(expConfig);
            if (!candidate.exists() || candidate.isDirectory()) {
                throw new AbortException("[Levo DAST] config file not found: " + expConfig
                        + " (relative to the workspace " + workspace.getRemote() + ")");
            }
            // Mount the resolved file, and only if it is really inside the workspace (no symlink escape).
            String real = candidate.act(new RealPathInside(workspace.getRemote()));
            if (real == null) {
                throw new AbortException("[Levo DAST] Config file " + expConfig + " resolves outside the workspace "
                        + "(symbolic link?); it must be a file inside the workspace.");
            }
            if (real.contains(":")) {
                throw new AbortException("[Levo DAST] Config file path contains ':', which Docker cannot mount: " + real);
            }
            config = new FilePath(workspace.getChannel(), real);
        }
        String extraArgsProblem = extraArgsProblem(extraArgs == null ? null : env.expand(extraArgs));
        if (extraArgsProblem != null) {
            throw new AbortException("[Levo DAST] Extra CLI arguments: " + extraArgsProblem);
        }
        if (!ShadownetDockerTool.isValidImageTag(imageTag)) {
            throw new AbortException("[Levo DAST] Invalid scanner image tag '" + imageTag + "': use a tag such as "
                    + "1.4.164 or a digest such as sha256:<64 hex characters>.");
        }
        if (DastReport.rank(failSeverity) < 0 && !DastReport.NONE.equals(failSeverity)) {
            throw new AbortException("[Levo DAST] Unknown fail severity '" + failSeverity
                    + "'; use none, low, medium, high or critical.");
        }

        // 2. Secrets (forwarded by name only; never logged).
        Map<String, String> secrets = ShadownetDockerTool.secrets();
        resolveTargetSecrets(run, secrets, expTarget);

        // 3. Run (both modes write the report to levo-dast-reports/scan-report.json).
        FilePath reportsDir = workspace.child(ShadownetDockerTool.REPORTS_DIR);
        FilePath report = reportsDir.child(ShadownetDockerTool.REPORT_FILE);
        int exitCode = runShadownet(run, workspace, env, launcher, listener, levo, expTarget, expEnvironment,
                expScanName, config, secrets, levoMode);
        boolean timedOut = exitCode == Integer.MIN_VALUE;
        if (levoMode) {
            if (exitCode == ShadownetDockerTool.REMOTE_EXIT_USAGE) {
                throw new AbortException("[Levo DAST] shadownet remote-scan rejected the request (exit 3: "
                        + "authentication, profile or configuration) - see the log above.");
            }
            if (exitCode == ShadownetDockerTool.REMOTE_EXIT_SCAN_FAILED) {
                throw new AbortException("[Levo DAST] The scan did not complete in Levo (failed, cancelled, timed out "
                        + "or no runner picked it up) - see the log above.");
            }
            if (exitCode == 130 || exitCode == 143) {
                throw new AbortException("[Levo DAST] shadownet remote-scan was interrupted (exit " + exitCode + ").");
            }
        }

        // 4. Evaluate the report.
        if (!report.exists()) {
            if (timedOut) {
                throw new AbortException("[Levo DAST] The scan did not finish in time and wrote no report.");
            }
            throw new AbortException(exitCode != 0
                    ? "[Levo DAST] The scan exited with code " + exitCode + " before writing a report - see the log "
                      + "above (Levo credential, environment, target reachability)."
                    : "[Levo DAST] The scan finished (exit 0) but no report was written at " + report.getRemote());
        }
        DastReport parsed;
        try {
            parsed = DastReport.parse(report.readToString());
        } catch (IllegalArgumentException e) {
            throw new AbortException("[Levo DAST] Could not read " + report.getRemote() + ": " + e.getMessage());
        }
        String link = LevoUrls.scanLink(levo.getBaseUrl(), parsed.getScanId());
        int hits = parsed.countAtOrAbove(failSeverity);
        // Findings from a scan that did not run to the end are a lower bound, never a pass. Any non-zero exit
        // counts (including the plugin's own wait running out, and remote-scan codes not handled above), and so
        // does any status other than completed - failed, stopped, cancelled, error or one this plugin does not know.
        String incomplete = null;
        if (timedOut) {
            incomplete = "the scanner did not finish within the step's wait and was stopped";
        } else if (exitCode != 0) {
            incomplete = "the scanner exited with code " + exitCode;
        } else if (!parsed.isCompleted() && !parsed.isTimedOut()) {
            incomplete = "the scan ended with status '" + parsed.getStatus() + "'";
        }
        reportsDir.child(ShadownetDockerTool.JUNIT_FILE).write(parsed.junitXml(failSeverity, link), StandardCharsets.UTF_8.name());
        String outcome = incomplete != null ? "FAILURE" : hits == 0 ? "PASS" : failResult;
        log.println();
        log.print(parsed.summaryTable(link, failSeverity, outcome));
        log.println("[Levo DAST] Reports: " + report.getRemote() + " and "
                + reportsDir.child(ShadownetDockerTool.JUNIT_FILE).getRemote());
        if (link == null) {
            log.println("[Levo DAST] WARNING: the report has no Levo scan ID, so findings were probably NOT sent to "
                    + "Levo. Check the environment and the login output above.");
        }
        String hitsMessage = hits > 0 ? hits + " finding(s) at or above '" + failSeverity + "'" : null;
        if (incomplete != null) {
            throw new AbortException("[Levo DAST] The scan did not complete: " + incomplete
                    + (hitsMessage != null ? "; " + hitsMessage + " so far" : "")
                    + ". Its findings are incomplete - see the log above.");
        }
        if (hitsMessage != null) {
            String msg = "[Levo DAST] " + hitsMessage;
            if ("UNSTABLE".equals(failResult)) {
                log.println(msg + " - marking the build UNSTABLE.");
                run.setResult(Result.UNSTABLE);
            } else {
                throw new AbortException(msg + ".");
            }
        }
        if (parsed.isTimedOut()) {
            log.println("[Levo DAST] The scan stopped at its time budget, so its findings are incomplete - marking the "
                    + "build UNSTABLE. Raise 'Timeout' to scan the whole application.");
            run.setResult(Result.UNSTABLE);
        }
    }

    /**
     * Pulls the image, logs in with {@code shadownet login} and runs {@code shadownet scan} (agent mode) or
     * {@code shadownet remote-scan} (levo mode).
     *
     * @return the scanner's exit code; {@link Integer#MIN_VALUE} when the wait timed out
     */
    private int runShadownet(Run<?, ?> run, FilePath workspace, EnvVars env, Launcher launcher, TaskListener listener,
                             LevoCLICredentials levo, String expTarget, String expEnvironment,
                             String expScanName, @CheckForNull FilePath config, Map<String, String> secrets,
                             boolean levoMode)
            throws IOException, InterruptedException {
        PrintStream log = listener.getLogger();
        String apiUrl = LevoUrls.apiUrl(levo.getBaseUrl());
        if (levoMode) {
            // remote-scan reads the LLM key from LEVOAI_LLM_API_KEY.
            String llm = secrets.remove("OPENAI_API_KEY");
            String anthropic = secrets.remove("ANTHROPIC_API_KEY");
            if (llm == null) {
                llm = anthropic;
            }
            if (llm != null) {
                secrets.put("LEVOAI_LLM_API_KEY", llm);
            }
        } else if (satelliteUrl == null && !LevoUrls.isConventionalApiHost(apiUrl)) {
            log.println("[Levo DAST] WARNING: cannot derive the satellite URL from base URL " + apiUrl
                    + "; using " + LevoUrls.DEFAULT_SATELLITE_URL + ". Set 'Satellite URL' if that is wrong.");
        }
        secrets.put("LEVOAI_AUTH_KEY", levo.getAuthorizationKey().getPlainText());
        secrets.put("LEVOAI_ORG_ID", levo.getOrganizationId().trim());
        secrets.put("LEVOAI_BASE_URL", apiUrl);
        secrets.put("LEVOAI_SATELLITE_URL", LevoUrls.satelliteFor(apiUrl, satelliteUrl));

        ShadownetDockerTool.Dirs dirs = ShadownetDockerTool.prepareDirs(workspace, run);
        ShadownetDockerTool.Context ctx = new ShadownetDockerTool.Context(run, workspace, launcher, listener, env, secrets, dockerToolName);
        String image = ShadownetDockerTool.image(imageTag);
        try {
            ShadownetDockerTool.pull(ctx, image);
            String uidGid = ShadownetDockerTool.linuxUidGid(launcher, env);
            java.util.List<String> names = ShadownetDockerTool.presentNames(secrets);

            // Login (key, org and base URL come from the forwarded environment).
            String loginName = ShadownetDockerTool.containerName(run, "login", dirs.id);
            ArgumentListBuilder login = ShadownetDockerTool.dockerRun(ctx, dirs, uidGid, loginName, null, names);
            login.add(image);
            boolean envIsId = isUuid(expEnvironment);
            ShadownetDockerTool.addLoginArgs(login, envIsId ? expEnvironment : null, envIsId ? null : expEnvironment);
            log.println("[Levo DAST] Logging in to " + apiUrl + " (organization " + levo.getOrganizationId().trim()
                    + ", environment " + expEnvironment + ")");
            int loginCode = ShadownetDockerTool.runContainer(ctx, login, loginName, 180);
            if (loginCode != 0) {
                throw new AbortException("[Levo DAST] Levo login failed (exit " + loginCode + "). Check the Levo "
                        + "credential's organization ID, authorization key and base URL, and that environment '"
                        + expEnvironment + "' exists in the organization's default workspace.");
            }

            if (levoMode) {
                return runRemoteScan(run, env, listener, ctx, dirs, uidGid, image, names, expTarget, expScanName, config);
            }

            // Scan.
            ShadownetDockerTool.ScanOptions o = new ShadownetDockerTool.ScanOptions();
            o.targetUrl = expTarget;
            o.scanName = expScanName;
            o.scanDepth = scanDepth;
            o.timeoutSeconds = effectiveTimeoutSeconds();
            o.authStrategy = authStrategy;
            o.loginUrl = expand(env, loginUrl);
            o.llmProvider = llmProvider;
            o.hasConfigFile = config != null;
            o.extraArgs = extraArgs == null ? null : env.expand(extraArgs);
            String scanName = ShadownetDockerTool.containerName(run, "scan", dirs.id);
            ArgumentListBuilder scan = ShadownetDockerTool.dockerRun(ctx, dirs, uidGid, scanName,
                    config == null ? null : config.getRemote(), names);
            scan.add(image);
            ShadownetDockerTool.addScanArgs(scan, o);
            log.println("[Levo DAST] Scanning " + expTarget + " (depth " + scanDepth + ", timeout " + o.timeoutSeconds + "s)");
            long wait = (long) o.timeoutSeconds + ShadownetDockerTool.SCAN_WAIT_GRACE_S;
            return ShadownetDockerTool.runContainer(ctx, scan, scanName, wait);
        } finally {
            // Holds the Levo access/refresh tokens; deleting it is the logout.
            try {
                dirs.home.deleteRecursive();
            } catch (IOException e) {
                log.println("[Levo DAST] Note: could not delete " + dirs.home.getRemote() + ": " + e.getMessage());
            }
        }
    }

    private int runRemoteScan(Run<?, ?> run, EnvVars env, TaskListener listener, ShadownetDockerTool.Context ctx, ShadownetDockerTool.Dirs dirs,
                              @CheckForNull String uidGid, String image, java.util.List<String> names, String expTarget,
                              String expScanName, @CheckForNull FilePath config) throws IOException, InterruptedException {
        ShadownetDockerTool.RemoteScanOptions o = new ShadownetDockerTool.RemoteScanOptions();
        o.targetUrl = expTarget;
        o.hasConfigFile = config != null;
        // Same login and depth settings as agent mode; a config file's values apply when the step leaves them unset.
        o.authStrategy = "none".equals(authStrategy) && config != null ? null : authStrategy;
        o.loginUrl = expand(env, loginUrl);
        o.scanDepth = scanDepth;
        o.scanName = expScanName;
        o.runOn = runOn;
        // A runner group only applies to on-prem runners.
        boolean onPrem = "on-prem".equals(runOn);
        o.runnerGroup = onPrem ? expand(env, runnerGroup) : null;
        // The scan gets the step's budget; remote-scan waits longer because analysis and upload follow the budget.
        int budget = effectiveTimeoutSeconds();
        o.scanTimeoutSeconds = budget > 0 ? Math.max(budget, 60) : 0;
        o.timeoutSeconds = (budget > 0 ? budget : 600) + 1800;
        o.queueTimeoutSeconds = effectiveQueueTimeoutSeconds();

        String name = ShadownetDockerTool.containerName(run, "remote", dirs.id);
        ArgumentListBuilder remote = ShadownetDockerTool.dockerRun(ctx, dirs, uidGid, name,
                config == null ? null : config.getRemote(), names);
        remote.add(image);
        ShadownetDockerTool.addRemoteScanArgs(remote, o);
        listener.getLogger().println("[Levo DAST] Starting the scan of " + expTarget + " on "
                + (onPrem ? "your on-prem DAST runner" : "Levo Cloud") + " and waiting for it");
        return ShadownetDockerTool.runContainer(ctx, remote, name,
                (long) o.timeoutSeconds + o.queueTimeoutSeconds + ShadownetDockerTool.REMOTE_WAIT_GRACE_S,
                ShadownetDockerTool.REMOTE_STOP_GRACE_S);
    }

    /**
     * Target-application secrets from Jenkins credentials into scanner env vars. The target login and token
     * credentials must be valid for the target URL's host: a credential stored in a credentials domain for other
     * hosts is rejected (credentials in the global domain match every host).
     */
    private void resolveTargetSecrets(Run<?, ?> run, Map<String, String> secrets, String expTarget) throws AbortException {
        List<DomainRequirement> targetDomain = URIRequirementBuilder.fromUri(expTarget).build();
        if (targetCredentialsId != null) {
            StandardUsernamePasswordCredentials up = CredentialsProvider.findCredentialById(
                    targetCredentialsId, StandardUsernamePasswordCredentials.class, run, targetDomain);
            if (up == null) {
                throw new AbortException("[Levo DAST] Target login credential '" + targetCredentialsId
                        + "' not found" + domainHint(run, targetCredentialsId, StandardUsernamePasswordCredentials.class, expTarget)
                        + " (expected a 'Username with password' credential).");
            }
            secrets.put("LEVOAI_USERNAME", up.getUsername());
            secrets.put("LEVOAI_PASSWORD", up.getPassword().getPlainText());
        }
        if (tokenCredentialsId != null) {
            StringCredentials token = CredentialsProvider.findCredentialById(
                    tokenCredentialsId, StringCredentials.class, run, targetDomain);
            if (token == null) {
                throw new AbortException("[Levo DAST] Token credential '" + tokenCredentialsId
                        + "' not found" + domainHint(run, tokenCredentialsId, StringCredentials.class, expTarget)
                        + " (expected a 'Secret text' credential).");
            }
            secrets.put("LEVOAI_TOKEN", token.getSecret().getPlainText());
        }
        if (llmCredentialsId != null) {
            // Sent to the LLM provider, not to the target, so it is not scoped to the target host.
            StringCredentials key = CredentialsProvider.findCredentialById(
                    llmCredentialsId, StringCredentials.class, run, Collections.emptyList());
            if (key == null) {
                throw new AbortException("[Levo DAST] LLM key credential '" + llmCredentialsId + "' not found.");
            }
            secrets.put("anthropic".equalsIgnoreCase(llmProvider) ? "ANTHROPIC_API_KEY" : "OPENAI_API_KEY",
                    key.getSecret().getPlainText());
        }
    }

    private static <C extends com.cloudbees.plugins.credentials.common.IdCredentials> String domainHint(
            Run<?, ?> run, String id, Class<C> type, String target) {
        // Only says whether the ID exists at all; never resolves or prints the secret.
        return CredentialsProvider.findCredentialById(id, type, run, Collections.emptyList()) != null
                ? " for target host " + URI.create(target).getHost() + " (it is in a credentials domain that does not "
                  + "include this host)"
                : "";
    }

    /** Why {@code path} cannot be used as the config file path, or null when it is fine. Public for form checks. */
    @CheckForNull
    static String configPathProblem(@CheckForNull String path) {
        if (path == null) {
            return null;
        }
        String p = path.trim();
        if (p.startsWith("/") || p.startsWith("\\") || p.startsWith("~") || p.matches("^[A-Za-z]:.*")) {
            return "must be a path relative to the workspace";
        }
        for (String segment : p.split("[/\\\\]")) {
            if ("..".equals(segment)) {
                return "must not contain '..'";
            }
        }
        if (p.contains(":")) {
            return "must not contain ':'";
        }
        return null;
    }

    /** Options that would override where the step reads its config or writes the report it evaluates. */
    @CheckForNull
    static String extraArgsProblem(@CheckForNull String extra) {
        if (extra == null) {
            return null;
        }
        for (String t : Util.tokenize(extra)) {
            if (t.equals("--config") || t.startsWith("--config=") || t.startsWith("--output")) {
                return "'" + t + "' is set by the step and cannot be overridden (use the Config file field).";
            }
        }
        return null;
    }

    /** Real path of the file if it lies inside {@code workspace} (after resolving symbolic links), else null. */
    static final class RealPathInside extends MasterToSlaveFileCallable<String> {
        private static final long serialVersionUID = 1L;
        private final String workspace;

        RealPathInside(String workspace) {
            this.workspace = workspace;
        }

        @Override
        public String invoke(File f, VirtualChannel channel) throws IOException {
            Path real = f.toPath().toRealPath();
            Path ws = new File(workspace).toPath().toRealPath();
            return real.startsWith(ws) && !real.equals(ws) ? real.toString() : null;
        }
    }

    private static final java.util.regex.Pattern UUID_RE =
            java.util.regex.Pattern.compile("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$");

    /** Levo environment IDs are UUIDs; anything else is a name. */
    static boolean isUuid(@CheckForNull String value) {
        return value != null && UUID_RE.matcher(value.trim()).matches();
    }

    @CheckForNull
    private static String expand(EnvVars env, @CheckForNull String value) {
        return value == null ? null : Util.fixEmptyAndTrim(env.expand(value));
    }

    // ------------------------------------------------------------------------------------------------- descriptor

    @Symbol("levoDastScan")
    @Extension
    public static final class DescriptorImpl extends BuildStepDescriptor<Builder> {

        public DescriptorImpl() {
            super(DastScanBuilder.class);
        }

        @NonNull
        @Override
        public String getDisplayName() {
            return "Levo DAST Scan";
        }

        @Override
        public boolean isApplicable(Class<? extends AbstractProject> jobType) {
            return true;
        }

        private static boolean cannotList(Item item) {
            if (item == null) {
                return !Jenkins.get().hasPermission(Jenkins.ADMINISTER);
            }
            return !item.hasPermission(Item.EXTENDED_READ) && !item.hasPermission(CredentialsProvider.USE_ITEM);
        }

        @POST
        public ListBoxModel doFillLevoCredentialsIdItems(@AncestorInPath Item item, @QueryParameter String levoCredentialsId) {
            StandardListBoxModel result = new StandardListBoxModel();
            if (cannotList(item)) {
                return result.includeCurrentValue(levoCredentialsId);
            }
            result.includeEmptyValue();
            for (LevoCLICredentials c : CredentialsProvider.lookupCredentialsInItem(LevoCLICredentials.class, item, ACL.SYSTEM2)) {
                result.add(CredentialsNameProviderHolder.name(c), c.getId());
            }
            return result.includeCurrentValue(levoCredentialsId);
        }

        @POST
        public ListBoxModel doFillTargetCredentialsIdItems(@AncestorInPath Item item, @QueryParameter String targetCredentialsId,
                                                           @QueryParameter String targetUrl) {
            StandardListBoxModel result = new StandardListBoxModel();
            if (cannotList(item)) {
                return result.includeCurrentValue(targetCredentialsId);
            }
            // Only credentials whose domain matches the target host (as at build time).
            return result.includeEmptyValue()
                    .includeMatchingAs(ACL.SYSTEM2, item, StandardUsernamePasswordCredentials.class,
                            targetDomain(targetUrl), CredentialsMatchers.always())
                    .includeCurrentValue(targetCredentialsId);
        }

        @POST
        public ListBoxModel doFillTokenCredentialsIdItems(@AncestorInPath Item item, @QueryParameter String tokenCredentialsId,
                                                          @QueryParameter String targetUrl) {
            return stringCredentials(item, tokenCredentialsId, targetDomain(targetUrl));
        }

        @POST
        public ListBoxModel doFillLlmCredentialsIdItems(@AncestorInPath Item item, @QueryParameter String llmCredentialsId) {
            // Sent to the LLM provider, not to the target.
            return stringCredentials(item, llmCredentialsId, URIRequirementBuilder.create().build());
        }

        private static List<DomainRequirement> targetDomain(@CheckForNull String targetUrl) {
            String v = Util.fixEmptyAndTrim(targetUrl);
            if (v == null || v.contains("${")) {
                return URIRequirementBuilder.create().build();
            }
            return URIRequirementBuilder.fromUri(v).build();
        }

        private static ListBoxModel stringCredentials(Item item, String current, List<DomainRequirement> domain) {
            StandardListBoxModel result = new StandardListBoxModel();
            if (cannotList(item)) {
                return result.includeCurrentValue(current);
            }
            return result.includeEmptyValue()
                    .includeMatchingAs(ACL.SYSTEM2, item, StringCredentials.class, domain, CredentialsMatchers.always())
                    .includeCurrentValue(current);
        }

        public ListBoxModel doFillAuthStrategyItems() {
            ListBoxModel m = new ListBoxModel();
            m.add("None (public pages only)", "none");
            m.add("Form login (username/password)", "form");
            m.add("Bearer token", "token");
            m.add("AI-driven login (username/password)", "ai");
            return m;
        }

        public ListBoxModel doFillScanDepthItems() {
            ListBoxModel m = new ListBoxModel();
            m.add("Smart (faster)", "smart");
            m.add("Thorough (every rule on every endpoint)", "thorough");
            return m;
        }

        public ListBoxModel doFillFailSeverityItems() {
            ListBoxModel m = new ListBoxModel();
            m.add("Critical", "critical");
            m.add("High or above", "high");
            m.add("Medium or above", "medium");
            m.add("Low or above", "low");
            m.add("None (never fail on findings)", "none");
            return m;
        }

        public ListBoxModel doFillFailResultItems() {
            ListBoxModel m = new ListBoxModel();
            m.add("Fail the build (FAILURE)", "FAILURE");
            m.add("Mark the build unstable (UNSTABLE)", "UNSTABLE");
            return m;
        }

        public ListBoxModel doFillLlmProviderItems() {
            ListBoxModel m = new ListBoxModel();
            m.add("Levo-managed (default)", "");
            m.add("OpenAI", "openai");
            m.add("Anthropic", "anthropic");
            return m;
        }

        @POST
        public FormValidation doCheckTargetUrl(@AncestorInPath Item item, @QueryParameter String value) {
            if (item != null) {
                item.checkPermission(Item.CONFIGURE);
            }
            String v = Util.fixEmptyAndTrim(value);
            if (v == null) {
                return FormValidation.error("Target URL is required");
            }
            if (!v.contains("${") && !(v.startsWith("http://") || v.startsWith("https://"))) {
                return FormValidation.error("Must start with http:// or https://");
            }
            return FormValidation.ok();
        }

        @POST
        public FormValidation doCheckEnvironment(@AncestorInPath Item item, @QueryParameter String value) {
            if (item != null) {
                item.checkPermission(Item.CONFIGURE);
            }
            String v = Util.fixEmptyAndTrim(value);
            if (v == null) {
                return FormValidation.error("Required: the Levo environment name (e.g. staging) or its ID. "
                        + "Without it, findings are not sent to Levo.");
            }
            if (isUuid(v)) {
                return FormValidation.ok("Treated as an environment ID.");
            }
            return FormValidation.ok();
        }

        @POST
        public FormValidation doCheckTimeoutSeconds(@AncestorInPath Item item, @QueryParameter String value) {
            if (item != null) {
                item.checkPermission(Item.CONFIGURE);
            }
            if (Util.fixEmptyAndTrim(value) == null) {
                return FormValidation.ok();
            }
            try {
                int v = Integer.parseInt(value.trim());
                if (v < 60 || v > 86400) {
                    return FormValidation.error("Use between 60 and 86400 seconds");
                }
                return FormValidation.ok();
            } catch (NumberFormatException e) {
                return FormValidation.error("Not a number");
            }
        }

        @POST
        public FormValidation doCheckConfigFile(@AncestorInPath Item item, @QueryParameter String value) {
            if (item != null) {
                item.checkPermission(Item.CONFIGURE);
            }
            String v = Util.fixEmptyAndTrim(value);
            String problem = v == null || v.contains("${") ? null : configPathProblem(v);
            if (problem != null) {
                return FormValidation.error("The config file " + problem + ", e.g. .levo/levo-dast.yml");
            }
            return FormValidation.ok();
        }

        @POST
        public FormValidation doCheckExtraArgs(@AncestorInPath Item item, @QueryParameter String value) {
            if (item != null) {
                item.checkPermission(Item.CONFIGURE);
            }
            String problem = extraArgsProblem(Util.fixEmptyAndTrim(value));
            return problem == null ? FormValidation.ok() : FormValidation.error(problem);
        }

        @POST
        public FormValidation doCheckImageTag(@AncestorInPath Item item, @QueryParameter String value) {
            if (item != null) {
                item.checkPermission(Item.CONFIGURE);
            }
            String v = Util.fixEmptyAndTrim(value);
            if (v == null || ShadownetDockerTool.isValidImageTag(v)) {
                return FormValidation.ok();
            }
            return FormValidation.error("Use a tag (e.g. 1.4.164) or a digest (sha256: followed by 64 hex characters)");
        }
    }

    /** Display name of a Levo credential, as the existing Levo Test Plan step shows it. */
    static final class CredentialsNameProviderHolder {
        static String name(LevoCLICredentials c) {
            String d = Util.fixEmptyAndTrim(c.getDescription());
            return d != null ? d + " (" + c.getId() + ")" : c.getId();
        }
    }
}
