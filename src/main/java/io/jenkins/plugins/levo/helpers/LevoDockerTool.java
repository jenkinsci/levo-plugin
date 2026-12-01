/*
 * Copyright 2022 Levo Inc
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

package io.jenkins.plugins.levo.helpers;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

import org.jenkinsci.plugins.docker.commons.tools.DockerTool;

import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import hudson.EnvVars;
import hudson.FilePath;
import hudson.Launcher;
import hudson.model.Computer;
import hudson.model.Executor;
import hudson.model.Node;
import hudson.model.Run;
import hudson.model.TaskListener;
import hudson.util.ArgumentListBuilder;
import hudson.util.Secret;

public class LevoDockerTool {
    public static final int CLIENT_TIMEOUT = 1800;
    public static final int PULL_TIMEOUT = 300;
    public static final int CMD_TIMEOUT = 60;
    public static final String ENV_FILE_NAME = "environment.yaml";
    public static final String LEVO_CONFIG_FOLDER_NAME = ".levoconfig";
    public static final String LEVO_REPORTS_FOLDER_NAME = "levo-reports";


    private static String runAndParseOutput(Launcher launcher, EnvVars envVars, ArgumentListBuilder cmd) throws IOException, InterruptedException {
        return runAndParseOutput(launcher, envVars, cmd, CMD_TIMEOUT);
    }

    private static String runAndParseOutput(Launcher launcher, EnvVars envVars, ArgumentListBuilder cmd, int timeout) throws IOException, InterruptedException {
        Launcher.ProcStarter procStarter = launcher.launch();
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        procStarter.quiet(false)
                .cmds(cmd)
                .envs(envVars)
                .stdout(baos)
                .start()
                .joinWithTimeout(timeout, TimeUnit.SECONDS, launcher.getListener());
        return baos.toString(StandardCharsets.UTF_8.name()).trim();
    }
    static String getUserId(Launcher launcher, EnvVars launchEnv) throws IOException, InterruptedException {
        ArgumentListBuilder argb = new ArgumentListBuilder();
        argb.add("id", "-u");
        return runAndParseOutput(launcher, launchEnv, argb);
    }

    static String getUserGroupId(Launcher launcher, EnvVars launchEnv) throws IOException, InterruptedException {
        ArgumentListBuilder argb = new ArgumentListBuilder();
        argb.add("id", "-g");
        return runAndParseOutput(launcher, launchEnv, argb);
    }

    private static ArgumentListBuilder buildLevoCommand(@NonNull Run run, @NonNull Launcher launcher, @NonNull EnvVars launchEnv, @Nullable EnvVars buildEnv, String workdir, @Nullable String baseUrl) throws IOException, InterruptedException {
        return buildLevoCommand(run, launcher, launchEnv, buildEnv, workdir, baseUrl, null, null, null);
    }

    /**
     * @param passEnvNames names of variables forwarded to the container with {@code -e NAME} (no value on the
     *                     command line); their values must be present in the env given to the launcher.
     */
    static ArgumentListBuilder buildLevoCommand(@NonNull Run run, @NonNull Launcher launcher, @NonNull EnvVars launchEnv, @Nullable EnvVars buildEnv, String workdir, @Nullable String baseUrl, @Nullable String containerName, @Nullable Iterable<String> passEnvNames, @Nullable String dockerToolName) throws IOException, InterruptedException {
        Node currentNode = Optional.of(run)
                .map(Run::getExecutor)
                .map(Executor::getOwner)
                .map(Computer::getNode)
                .orElse(null);
        if (currentNode == null) {
            throw new IllegalStateException("Run has no executor");
        }
        ArgumentListBuilder argb = new ArgumentListBuilder();
        argb.add(DockerTool.getExecutable(dockerToolName, currentNode, launcher.getListener(), launchEnv), "run", "--rm");
        if (containerName != null) {
            argb.add("--name", containerName);
        }

        // Create the mounted folders on the agent that runs Docker, not on the controller.
        FilePath workspace = new FilePath(launcher.getChannel(), workdir);
        FilePath levoConfigPath = workspace.child(LEVO_CONFIG_FOLDER_NAME);
        levoConfigPath.mkdirs();
        FilePath levoReportsPath = workspace.child(LEVO_REPORTS_FOLDER_NAME);
        levoReportsPath.mkdirs();
        argb.add("-v", levoConfigPath.getRemote() + ":/home/levo/.config/configstore:rw");
        argb.add("-v", levoReportsPath.getRemote() + ":/home/levo/reports:rw");
        argb.add("-v", workdir + ":/home/levo/work:rw");

        // If Jenkins agent is running on Linux, set the current user and group ids because Docker volume mounts
        // on Linux need these special settings.
        Computer computer = Optional.of(currentNode).map(Node::toComputer).orElse(null);
        Map<Object, Object> systemProperties = null;
        if (computer != null) {
            systemProperties = computer.getSystemProperties();
        }
        if (systemProperties != null)
        {
            Object osName = systemProperties.get("os.name");
            if (osName instanceof String && ((String) osName).toLowerCase().contains("linux")) {
                argb.add("-e", "LOCAL_USER_ID=" + getUserId(launcher, launchEnv));
                argb.add("-e", "LOCAL_GROUP_ID=" + getUserGroupId(launcher, launchEnv));
            }
        }

        argb.add("-e", "TERM=xterm-256color");
        
        // Set API base URL from credentials (defaults to production if not provided)
        String apiBaseUrl = (baseUrl != null && !baseUrl.trim().isEmpty()) ? baseUrl : "https://api.levo.ai";
        argb.add("-e", "LEVO_BASE_URL=" + apiBaseUrl);
        if (passEnvNames != null) {
            for (String name : passEnvNames) {
                argb.add("-e", name);
            }
        }

        argb.add("levoai/levo:stable");

        return argb;
    }

    private static void runDockerPull(@NonNull Run run, @NonNull Launcher launcher, @NonNull EnvVars launchEnv) throws IOException, InterruptedException {
        runDockerPull(run, launcher, launchEnv, null);
    }

    private static void runDockerPull(@NonNull Run run, @NonNull Launcher launcher, @NonNull EnvVars launchEnv, @Nullable String dockerToolName) throws IOException, InterruptedException {
        Node currentNode = Optional.of(run)
                .map(Run::getExecutor)
                .map(Executor::getOwner)
                .map(Computer::getNode)
                .orElse(null);
        if (currentNode == null) {
            throw new IllegalStateException("Run has no executor");
        }
        ArgumentListBuilder argb = new ArgumentListBuilder();
        argb.add(DockerTool.getExecutable(dockerToolName, currentNode, launcher.getListener(), launchEnv), "pull");
        argb.add("levoai/levo:stable");
        runAndParseOutput(launcher, launchEnv, argb, PULL_TIMEOUT);
    }

    public static void runLevoLogin(@NonNull Run run, @NonNull Launcher launcher, @NonNull EnvVars launchEnv, String workdir, Secret authorizationKey, String organizationId, @Nullable String baseUrl) throws IOException, InterruptedException {
        if (authorizationKey == null || authorizationKey.getPlainText() == null || authorizationKey.getPlainText().trim().isEmpty()) {
            throw new IllegalArgumentException("Authorization key is missing or empty");
        }
        if (organizationId == null || organizationId.trim().isEmpty()) {
            throw new IllegalArgumentException("Organization ID is missing or empty");
        }
        
        // Clean up any existing credentials before login to ensure fresh authentication
        cleanupCredentials(run, launcher, launchEnv, workdir, baseUrl, launcher.getListener());
        
        // Pull latest Docker image to ensure we're using the most recent version
        launcher.getListener().getLogger().println("Pulling latest Levo CLI image...");
        runDockerPull(run, launcher, launchEnv);
        
        ArgumentListBuilder argb = buildLevoCommand(run, launcher, launchEnv, null, workdir, baseUrl);
        // The key stays on argv (masked in the log): the released Levo CLI's login command only accepts it via
        // -k/--key and has no environment-variable fallback.
        argb.add("login", "-k");
        argb.addMasked(authorizationKey);
        argb.add("-o", organizationId);

        // toString() renders masked arguments (the authorization key) as ******
        launcher.getListener().getLogger().println("Starting launch for: " + argb.toString());
        Launcher.ProcStarter procStarter = launcher.launch();
        int exitCode = procStarter.quiet(false).cmds(argb).envs(launchEnv).stdout(launcher.getListener().getLogger()).stderr(launcher.getListener().getLogger()).start().joinWithTimeout((long)CLIENT_TIMEOUT, TimeUnit.SECONDS, launcher.getListener());
        
        if (exitCode != 0) {
            throw new IOException("Levo login failed with exit code: " + exitCode + ". Please verify your API key and organization ID are correct.");
        }
    }

    /** @return the Levo CLI exit code; non-zero means the run failed (including the configured failure criteria). */
    public static int runLevoTestPlan(@NonNull Run run, @NonNull Launcher launcher, @NonNull EnvVars launchEnv, @Nullable EnvVars buildEnv, String workdir, String target, String testPlan, @Nullable String appName, @Nullable String env, @Nullable String categories, @Nullable String dataSource, @Nullable String testUsers, @Nullable String environment, Boolean generateJUnitReports, String extraCLIArgs, @Nullable String organizationId, @Nullable String baseUrl) throws IOException, InterruptedException {
        // Everything after login runs inside try/finally so the credentials and the environment file
        // (which holds secrets) are always removed, even when the pull, argument validation or the write fails.
        try {
            runDockerPull(run, launcher, launchEnv);
            ArgumentListBuilder argb = buildLevoCommand(run, launcher, launchEnv, buildEnv, workdir, baseUrl);

            argb.add("test");
            
            // Add organization ID as CLI flag (required for backend to propagate OrganizationId header)
            if (organizationId != null && !organizationId.trim().isEmpty()) {
                argb.add("--organization", organizationId);
            }
            
            // Support app-name mode (mutually exclusive with test-plan)
            if (appName != null && !appName.trim().isEmpty()) {
                if (testPlan != null && !testPlan.trim().isEmpty()) {
                    throw new IllegalArgumentException("--app-name cannot be used with --test-plan");
                }
                argb.add("--app-name", appName);
                if (env == null || env.trim().isEmpty()) {
                    throw new IllegalArgumentException("--env is required when using --app-name");
                }
                argb.add("--env", env);
                if (categories != null && !categories.trim().isEmpty()) {
                    argb.add("--categories", categories);
                }
                // Add data-source if provided (optional, default is "Test User Data")
                if (dataSource != null && !dataSource.trim().isEmpty()) {
                    argb.add("--data-source", dataSource);
                }
                // Add test-users if provided (only used with "Test User Data" data source)
                if (testUsers != null && !testUsers.trim().isEmpty()) {
                    argb.add("--test-users", testUsers);
                }
            } else if (testPlan != null && !testPlan.trim().isEmpty()) {
                // Use existing test-plan mode
                argb.add("--test-plan", testPlan);
            } else {
                throw new IllegalArgumentException("One of --test-plan or --app-name must be provided");
            }
            
            // Target URL is optional when using --app-name (will use default from app config if available)
            // But still required for --test-plan mode
            if (target != null && !target.trim().isEmpty()) {
                argb.add("--target-url", target);
            } else if (testPlan != null && !testPlan.trim().isEmpty()) {
                // Target URL is required for test-plan mode
                throw new IllegalArgumentException("--target-url is required when using --test-plan");
            }
            
            if (generateJUnitReports != null && generateJUnitReports) {
                argb.add("--export-junit-xml=/home/levo/reports/junit.xml");
            }
            if (environment != null) {
                // Written on the agent (the workspace is mounted into the container), not on the controller.
                writeSecretFile(new FilePath(launcher.getChannel(), workdir).child(ENV_FILE_NAME), environment);
                argb.add("--env-file", ENV_FILE_NAME);
            }
            if (extraCLIArgs != null && !extraCLIArgs.isEmpty()) {
                argb.addTokenized(extraCLIArgs);
            }
            launcher.getListener().getLogger().println("Starting launch for: " + argb.toString());
            Launcher.ProcStarter procStarter = launcher.launch();
            return procStarter.quiet(false).cmds(argb).envs(launchEnv).stdout(launcher.getListener().getLogger()).stderr(launcher.getListener().getLogger()).start().joinWithTimeout((long)CLIENT_TIMEOUT, TimeUnit.SECONDS, launcher.getListener());
        } finally {
            // Always clean up credentials and the environment file after run
            afterRunCleanUp(run, launcher, launchEnv, workdir, baseUrl, launcher.getListener());
        }
    }

    /**
     * Writes secret content to {@code file} with owner-only permissions (0600). The file is created empty and
     * restricted before the content is written, so the secret is never readable by other users on the agent.
     */
    static void writeSecretFile(FilePath file, String content) throws IOException, InterruptedException {
        file.write("", StandardCharsets.UTF_8.name());
        file.chmod(0600);
        file.write(content, StandardCharsets.UTF_8.name());
        // write() may have recreated the file on some platforms; enforce the mode again.
        file.chmod(0600);
    }

    /** @return the Levo CLI exit code; non-zero means the run failed (including the configured failure criteria). */
    public static int runLevoRemoteTestRun(@NonNull Run run, @NonNull Launcher launcher, @NonNull EnvVars launchEnv, @Nullable EnvVars buildEnv, String workdir,
                                             String appName, String environment, String categories, String httpMethods, String excludeMethods,
                                             String endpointPattern, String excludeEndpointPattern, String testUsers, String targetUrl,
                                             String dataSource, String runOn,
                                             String failSeverity, String failScope, String failThreshold,
                                             Secret authorizationKey, String organizationId, @Nullable String baseUrl) throws IOException, InterruptedException {
        try {
            runDockerPull(run, launcher, launchEnv);
            ArgumentListBuilder argb = buildLevoCommand(run, launcher, launchEnv, buildEnv, workdir, baseUrl);
            addRemoteTestRunArgs(argb, appName, environment, categories, httpMethods, excludeMethods, endpointPattern,
                    excludeEndpointPattern, testUsers, targetUrl, dataSource, runOn, failSeverity, failScope, failThreshold,
                    authorizationKey, organizationId);

            // toString() renders masked arguments (the authorization key) as ******
            launcher.getListener().getLogger().println("Starting remote test run: " + argb.toString());
            Launcher.ProcStarter procStarter = launcher.launch();
            return procStarter.quiet(false).cmds(argb).envs(launchEnv).stdout(launcher.getListener().getLogger()).stderr(launcher.getListener().getLogger()).start().joinWithTimeout((long)CLIENT_TIMEOUT, TimeUnit.SECONDS, launcher.getListener());
        } finally {
            // Always clean up credentials after run
            afterRunCleanUp(run, launcher, launchEnv, workdir, baseUrl, launcher.getListener());
        }
    }

    static void addRemoteTestRunArgs(ArgumentListBuilder argb,
                                     String appName, String environment, String categories, String httpMethods, String excludeMethods,
                                     String endpointPattern, String excludeEndpointPattern, String testUsers, String targetUrl,
                                     String dataSource, String runOn,
                                     String failSeverity, String failScope, String failThreshold,
                                     Secret authorizationKey, String organizationId) {
        argb.add("remote-test-run");
        
        // Required parameters
        if (appName != null && !appName.trim().isEmpty()) {
            argb.add("--app-name", appName);
        }
        if (environment != null && !environment.trim().isEmpty()) {
            argb.add("--env", environment);
        }
        
        // Required: Data Source (user-facing: "Test User Data" or "Traces")
        if (dataSource == null || dataSource.trim().isEmpty()) {
            throw new IllegalArgumentException("--data-source is required");
        }
        // Map user-facing values to CLI values (CLI accepts both user-facing and internal values)
        // The CLI will handle the mapping internally, so we pass the user-facing value directly
        argb.add("--data-source", dataSource.trim());
        
        // Required: Run On
        if (runOn == null || runOn.trim().isEmpty()) {
            throw new IllegalArgumentException("--run-on is required");
        }
        // Normalize to on-prem (new standard value)
        String normalizedRunOn = runOn.trim().toLowerCase();
        if ("onprem".equalsIgnoreCase(normalizedRunOn) || "on-premises".equalsIgnoreCase(normalizedRunOn)) {
            normalizedRunOn = "on-prem";
        }
        argb.add("--run-on", normalizedRunOn);
        
        // Optional filter parameters
        if (categories != null && !categories.trim().isEmpty()) {
            argb.add("--categories", categories);
        }
        if (httpMethods != null && !httpMethods.trim().isEmpty()) {
            argb.add("--methods", httpMethods);
        }
        if (excludeMethods != null && !excludeMethods.trim().isEmpty()) {
            argb.add("--exclude-methods", excludeMethods);
        }
        if (endpointPattern != null && !endpointPattern.trim().isEmpty()) {
            argb.add("--endpoint-pattern", endpointPattern);
        }
        if (excludeEndpointPattern != null && !excludeEndpointPattern.trim().isEmpty()) {
            argb.add("--exclude-endpoint-pattern", excludeEndpointPattern);
        }
        // Parse comma-separated test users and add --test-users flag (only used with "Test User Data" data source)
        if (testUsers != null && !testUsers.trim().isEmpty()) {
            argb.add("--test-users", testUsers);
        }
        // Target URL is required
        if (targetUrl == null || targetUrl.trim().isEmpty()) {
            throw new IllegalArgumentException("--target-url is required for remote-test-run");
        }
        argb.add("--target-url", targetUrl);
        
        // Failure criteria
        if (failSeverity != null && !failSeverity.trim().isEmpty() && !"none".equals(failSeverity)) {
            argb.add("--fail-severity", failSeverity);
        }
        if (failScope != null && !failScope.trim().isEmpty() && !"none".equals(failScope)) {
            argb.add("--fail-scope", failScope);
        }
        if (failThreshold != null && !failThreshold.trim().isEmpty()) {
            argb.add("--fail-threshold", failThreshold);
        }
        
        // Authentication (required). The key is masked so it never reaches the build log. It is still on the
        // docker client's argv: the released Levo CLI's remote-test-run (like login) has no environment-variable
        // fallback for --key, so it cannot be passed by name with "-e" yet.
        argb.add("--key");
        argb.addMasked(authorizationKey);
        argb.add("--organization", organizationId);
        
        // Verbosity
        argb.add("--verbosity", "INFO");
    }

    /** File the Levo CLI writes in Levo-hosted DAST mode, inside the mounted {@link #LEVO_REPORTS_FOLDER_NAME}. */
    public static final String REMOTE_DAST_REPORT_FILE = "levo-dast-report.json";
    /** Levo CLI exit codes of {@code levo remote-dast-scan}. */
    public static final int REMOTE_DAST_EXIT_GATE = 1;
    public static final int REMOTE_DAST_EXIT_SCAN_FAILED = 2;
    public static final int REMOTE_DAST_EXIT_USAGE = 3;
    /** Extra wait on top of the CLI's own --timeout. */
    static final int REMOTE_DAST_WAIT_GRACE_S = 300;

    /** Options for {@code levo remote-dast-scan}, already validated and env-expanded. */
    public static final class RemoteDastOptions {
        public String env;
        public String targetUrl;
        public String authStrategy;
        public String loginUrl;
        public String scanDepth;
        /** The scan's own time budget (passed as --scan-timeout); 0 leaves the platform default. */
        public int scanTimeoutSeconds;
        /** Container path of the YAML config, or null. */
        public String configPath;
        public String scanName;
        public String runOn;
        public String runnerGroup;
        public int timeoutSeconds;
        public int queueTimeoutSeconds;
    }

    /** The authorization key is not an argument: it is passed as LEVOAI_AUTH_KEY so it never appears in {@code ps}. */
    static void addRemoteDastArgs(ArgumentListBuilder argb, RemoteDastOptions o, String organizationId) {
        argb.add("remote-dast-scan");
        argb.add("--env", o.env);
        argb.add("--target-url", o.targetUrl);
        if (o.configPath != null) {
            argb.add("--config", o.configPath);
        }
        if (o.authStrategy != null && !o.authStrategy.trim().isEmpty()) {
            argb.add("--auth-strategy", o.authStrategy.trim());
        }
        if (o.loginUrl != null && !o.loginUrl.trim().isEmpty()) {
            argb.add("--login-url", o.loginUrl.trim());
        }
        if (o.scanDepth != null && !o.scanDepth.trim().isEmpty()) {
            argb.add("--scan-depth", o.scanDepth.trim());
        }
        if (o.scanTimeoutSeconds > 0) {
            argb.add("--scan-timeout", String.valueOf(o.scanTimeoutSeconds));
        }
        if (o.scanName != null && !o.scanName.trim().isEmpty()) {
            argb.add("--scan-name", o.scanName);
        }
        argb.add("--run-on", "on-prem".equals(o.runOn) ? "on-prem" : "cloud");
        if (o.runnerGroup != null && !o.runnerGroup.trim().isEmpty()) {
            argb.add("--runner-group", o.runnerGroup.trim());
        }
        argb.add("--timeout", String.valueOf(o.timeoutSeconds));
        argb.add("--queue-timeout", String.valueOf(o.queueTimeoutSeconds));
        // The plugin applies the severity threshold itself (same code as agent mode).
        argb.add("--fail-severity", "none");
        argb.add("--output-file", "/home/levo/reports/" + REMOTE_DAST_REPORT_FILE);
        argb.add("--organization", organizationId);
        argb.add("--verbosity", "INFO");
    }

    /**
     * Runs {@code levo remote-dast-scan}: the scan executes on Levo Cloud or an on-prem DAST runner and this waits.
     * Aborting the build stops the container; the CLI cancels the scan in Levo on SIGTERM.
     *
     * @param secrets target-app secrets for the CLI (LEVOAI_PASSWORD, LEVOAI_TOKEN, LEVOAI_LLM_API_KEY); forwarded by
     *                name only, never on the command line
     * @return the CLI exit code, or {@link Integer#MIN_VALUE} when the wait timed out
     */
    public static int runLevoRemoteDastScan(@NonNull Run run, @NonNull Launcher launcher, @NonNull EnvVars launchEnv, String workdir,
                                            RemoteDastOptions options, Map<String, String> secrets,
                                            Secret authorizationKey, String organizationId, @Nullable String baseUrl,
                                            String containerName, @Nullable String dockerToolName) throws IOException, InterruptedException {
        runDockerPull(run, launcher, launchEnv, dockerToolName);
        EnvVars procEnv = new EnvVars(launchEnv);
        java.util.List<String> names = new java.util.ArrayList<>();
        Map<String, String> allSecrets = new java.util.LinkedHashMap<>(secrets);
        allSecrets.put("LEVOAI_AUTH_KEY", authorizationKey.getPlainText());
        for (Map.Entry<String, String> e : allSecrets.entrySet()) {
            procEnv.remove(e.getKey());
            if (e.getValue() != null && !e.getValue().isEmpty()) {
                procEnv.put(e.getKey(), e.getValue());
                names.add(e.getKey());
            }
        }
        FilePath report = new FilePath(launcher.getChannel(), workdir).child(LEVO_REPORTS_FOLDER_NAME).child(REMOTE_DAST_REPORT_FILE);
        if (report.exists()) {
            report.delete();
        }
        ArgumentListBuilder argb = buildLevoCommand(run, launcher, launchEnv, null, workdir, baseUrl, containerName, names, dockerToolName);
        addRemoteDastArgs(argb, options, organizationId);
        launcher.getListener().getLogger().println("Starting Levo-hosted DAST scan: " + argb.toString());
        long timeout = (long) options.timeoutSeconds + options.queueTimeoutSeconds + REMOTE_DAST_WAIT_GRACE_S;
        long start = System.nanoTime();
        try {
            int code = launcher.launch().cmds(argb).envs(procEnv).stdout(launcher.getListener()).quiet(false).start()
                    .joinWithTimeout(timeout, TimeUnit.SECONDS, launcher.getListener());
            if (TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - start) >= timeout) {
                return Integer.MIN_VALUE;
            }
            return code;
        } finally {
            // On abort/timeout this sends SIGTERM so the CLI cancels the scan in Levo; a no-op if it already exited.
            stopContainerQuietly(run, launcher, launchEnv, containerName, dockerToolName);
            // The CLI cached Levo tokens in the mounted config folder; deleting it is the logout.
            try {
                new FilePath(launcher.getChannel(), workdir).child(LEVO_CONFIG_FOLDER_NAME).deleteContents();
            } catch (IOException e) {
                launcher.getListener().getLogger().println("Note: could not clear " + LEVO_CONFIG_FOLDER_NAME + ": " + e.getMessage());
            }
        }
    }

    private static void stopContainerQuietly(Run run, Launcher launcher, EnvVars env, String containerName, @Nullable String dockerToolName) {
        try {
            Node node = Optional.ofNullable(run.getExecutor()).map(Executor::getOwner).map(Computer::getNode).orElse(null);
            String docker = DockerTool.getExecutable(dockerToolName, node, launcher.getListener(), env);
            launcher.launch().cmds(new ArgumentListBuilder(docker, "stop", "-t", "60", containerName)).envs(env)
                    .stdout(new ByteArrayOutputStream()).quiet(true).start()
                    .joinWithTimeout(90, TimeUnit.SECONDS, launcher.getListener());
        } catch (IOException | InterruptedException | RuntimeException e) {
            launcher.getListener().getLogger().println("Note: could not stop " + containerName + ": " + e.getMessage());
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /**
     * Clean up credentials using levo logout command
     */
    private static void cleanupCredentials(@NonNull Run run, @NonNull Launcher launcher, @NonNull EnvVars launchEnv, String workdir, @Nullable String baseUrl, TaskListener listener) throws IOException, InterruptedException {
        try {
            ArgumentListBuilder argb = buildLevoCommand(run, launcher, launchEnv, null, workdir, baseUrl);
            argb.add("logout");
            
            if (listener != null) {
                listener.getLogger().println("Cleaning up credentials using levo logout...");
            }
            
            Launcher.ProcStarter procStarter = launcher.launch();
            int exitCode = procStarter.quiet(false)
                    .cmds(argb)
                    .envs(launchEnv)
                    .stdout(listener != null ? listener.getLogger() : System.out)
                    .stderr(listener != null ? listener.getLogger() : System.err)
                    .start()
                    .joinWithTimeout(CMD_TIMEOUT, TimeUnit.SECONDS, listener);
            
            // Logout command may fail if there's no existing config, which is fine
            if (exitCode != 0 && listener != null) {
                listener.getLogger().println("Note: logout command exited with code " + exitCode + " (this is expected if no credentials exist)");
            }
        } catch (IOException | InterruptedException e) {
            // Don't fail if logout fails - it's just cleanup
            if (listener != null) {
                listener.getLogger().println("Warning: Could not run levo logout: " + e.getMessage());
            }
        } catch (RuntimeException e) {
            // Re-throw runtime exceptions as they may indicate programming errors
            throw e;
        }
    }

    private static void afterRunCleanUp(@NonNull Run run, @NonNull Launcher launcher, @NonNull EnvVars launchEnv, String workdir, @Nullable String baseUrl, TaskListener listener) throws IOException, InterruptedException {
        // Clean up environment file (on the agent)
        FilePath envFile = new FilePath(launcher.getChannel(), workdir).child(ENV_FILE_NAME);
        if (envFile.exists()) {
            envFile.delete();
        }
        
        // Clean up credentials using levo logout command
        try {
            ArgumentListBuilder argb = buildLevoCommand(run, launcher, launchEnv, null, workdir, baseUrl);
            argb.add("logout");
            
            Launcher.ProcStarter procStarter = launcher.launch();
            procStarter.quiet(true)
                    .cmds(argb)
                    .envs(launchEnv)
                    .start()
                    .joinWithTimeout(CMD_TIMEOUT, TimeUnit.SECONDS, listener);
        } catch (IOException | InterruptedException e) {
            if (listener != null) {
                listener.getLogger().println("Note: Could not run levo logout during cleanup: " + e.getMessage());
            }
        } catch (RuntimeException e) {
            // Re-throw runtime exceptions as they may indicate programming errors
            throw e;
        }
    }
}
