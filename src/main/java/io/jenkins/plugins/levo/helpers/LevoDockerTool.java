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
import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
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
import hudson.remoting.VirtualChannel;
import hudson.util.Secret;
import jenkins.MasterToSlaveFileCallable;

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
    private static String getUserId(Launcher launcher, EnvVars launchEnv) throws IOException, InterruptedException {
        ArgumentListBuilder argb = new ArgumentListBuilder();
        argb.add("id", "-u");
        return runAndParseOutput(launcher, launchEnv, argb);
    }

    private static String getUserGroupId(Launcher launcher, EnvVars launchEnv) throws IOException, InterruptedException {
        ArgumentListBuilder argb = new ArgumentListBuilder();
        argb.add("id", "-g");
        return runAndParseOutput(launcher, launchEnv, argb);
    }

    private static ArgumentListBuilder buildLevoCommand(@NonNull Run run, @NonNull Launcher launcher, @NonNull EnvVars launchEnv, @Nullable EnvVars buildEnv, String workdir, @Nullable String baseUrl) throws IOException, InterruptedException {
        Node currentNode = Optional.of(run)
                .map(Run::getExecutor)
                .map(Executor::getOwner)
                .map(Computer::getNode)
                .orElse(null);
        if (currentNode == null) {
            throw new IllegalStateException("Run has no executor");
        }
        ArgumentListBuilder argb = new ArgumentListBuilder();
        // --rm: one-off CLI containers would otherwise pile up on the agent.
        argb.add(DockerTool.getExecutable(null, currentNode, launcher.getListener(), launchEnv), "run", "--rm");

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

        argb.add("levoai/levo:stable");

        return argb;
    }

    private static void runDockerPull(@NonNull Run run, @NonNull Launcher launcher, @NonNull EnvVars launchEnv) throws IOException, InterruptedException {
        Node currentNode = Optional.of(run)
                .map(Run::getExecutor)
                .map(Executor::getOwner)
                .map(Computer::getNode)
                .orElse(null);
        if (currentNode == null) {
            throw new IllegalStateException("Run has no executor");
        }
        ArgumentListBuilder argb = new ArgumentListBuilder();
        argb.add(DockerTool.getExecutable(null, currentNode, launcher.getListener(), launchEnv), "pull");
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
        int exitCode = runMasked(procStarter.quiet(false).cmds(argb).envs(launchEnv), launcher.getListener(), authorizationKey);
        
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
     * Runs the CLI with stdout and stderr in the build log, the given secret masked in both (the CLI could echo
     * it, e.g. in an error message).
     */
    private static int runMasked(Launcher.ProcStarter procStarter, TaskListener listener, Secret secret) throws IOException, InterruptedException {
        java.util.List<String> values = secret == null ? java.util.List.of() : java.util.List.of(secret.getPlainText());
        SecretMaskingOutputStream out = new SecretMaskingOutputStream(listener.getLogger(), values);
        SecretMaskingOutputStream err = new SecretMaskingOutputStream(listener.getLogger(), values);
        try {
            return procStarter.stdout(out).stderr(err).start().joinWithTimeout((long) CLIENT_TIMEOUT, TimeUnit.SECONDS, listener);
        } finally {
            out.flushLine();
            err.flushLine();
        }
    }

    /**
     * Writes secret content to {@code file} on the agent, owner-only (0600) on POSIX agents. Whatever is at the path
     * is removed first without following it, and the file is then created exclusively: an {@code environment.yaml}
     * symlink committed to the checked-out repository can neither redirect the secret elsewhere nor survive cleanup.
     */
    static void writeSecretFile(FilePath file, String content) throws IOException, InterruptedException {
        file.act(new WriteSecretFile(content));
    }

    /** Deletes {@code file} if present; a symlink is removed itself, never its target. */
    static void deleteNoFollow(FilePath file) throws IOException, InterruptedException {
        file.act(new DeleteNoFollow());
    }

    private static final class WriteSecretFile extends MasterToSlaveFileCallable<Void> {
        private static final long serialVersionUID = 1L;
        private final String content;

        WriteSecretFile(String content) {
            this.content = content;
        }

        @Override
        public Void invoke(File f, VirtualChannel channel) throws IOException {
            Path path = f.toPath();
            Files.deleteIfExists(path);
            if (FileSystems.getDefault().supportedFileAttributeViews().contains("posix")) {
                Files.createFile(path, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
            } else {
                Files.createFile(path);
            }
            try (OutputStream out = Files.newOutputStream(path, LinkOption.NOFOLLOW_LINKS, StandardOpenOption.WRITE,
                    StandardOpenOption.TRUNCATE_EXISTING)) {
                out.write(content.getBytes(StandardCharsets.UTF_8));
            }
            return null;
        }
    }

    private static final class DeleteNoFollow extends MasterToSlaveFileCallable<Void> {
        private static final long serialVersionUID = 1L;

        @Override
        public Void invoke(File f, VirtualChannel channel) throws IOException {
            Files.deleteIfExists(f.toPath());
            return null;
        }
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
            return runMasked(procStarter.quiet(false).cmds(argb).envs(launchEnv), launcher.getListener(), authorizationKey);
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

    /**
     * Removes the environment file and logs the CLI out. {@link #runLevoTestPlan} and {@link #runLevoRemoteTestRun}
     * call it themselves; a caller that fails after {@link #runLevoLogin} but before either of them must call it.
     */
    public static void afterRunCleanUp(@NonNull Run run, @NonNull Launcher launcher, @NonNull EnvVars launchEnv, String workdir, @Nullable String baseUrl, TaskListener listener) throws IOException, InterruptedException {
        // exists() follows symlinks, so a dangling one would be skipped; delete without following instead.
        deleteNoFollow(new FilePath(launcher.getChannel(), workdir).child(ENV_FILE_NAME));
        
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
