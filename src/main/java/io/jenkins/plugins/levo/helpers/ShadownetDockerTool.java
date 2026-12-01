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

package io.jenkins.plugins.levo.helpers;

import java.io.File;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import org.jenkinsci.plugins.docker.commons.tools.DockerTool;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.AbortException;
import hudson.EnvVars;
import hudson.FilePath;
import hudson.Launcher;
import hudson.model.Computer;
import hudson.model.Node;
import hudson.model.Run;
import hudson.model.TaskListener;
import hudson.remoting.VirtualChannel;
import hudson.slaves.WorkspaceList;
import hudson.util.ArgumentListBuilder;
import jenkins.MasterToSlaveFileCallable;

/**
 * Runs the Levo DAST CLI ({@code levoai/levoai-shadownet}) in Docker on the build agent: either
 * {@code shadownet scan} (the scanner runs here) or {@code shadownet remote-scan} (the scan runs on Levo Cloud or an
 * on-prem DAST runner, and this only waits for it). Both write the same report.
 *
 * <p>Secrets never appear on a command line: they are put in the docker client's environment and forwarded with
 * {@code -e NAME} (no value), so they show up neither in the build log nor in {@code ps} on the agent.
 */
public final class ShadownetDockerTool {
    public static final String IMAGE = "levoai/levoai-shadownet";
    public static final String DEFAULT_TAG = "stable";
    public static final String REPORTS_DIR = "levo-dast-reports";
    public static final String REPORT_FILE = "scan-report.json";
    public static final String JUNIT_FILE = "junit.xml";
    static final String CONTAINER_HOME = "/tmp/levo-home";
    static final String CONTAINER_REPORTS = "/app/reports";
    static final String CONTAINER_CONFIG = "/app/levo-dast.yml";
    static final int PULL_TIMEOUT_S = 900;
    static final int LOGIN_TIMEOUT_S = 180;
    static final int STOP_GRACE_S = 20;
    /** Extra time on top of the scan's own --timeout (whole-scan budget) for login, upload and the stop grace. */
    public static final int SCAN_WAIT_GRACE_S = 600;
    /** Extra time on top of the remote scan's --timeout and --queue-timeout. */
    public static final int REMOTE_WAIT_GRACE_S = 300;
    /** remote-scan cancels the scan in Levo on SIGTERM (within 45 s), so docker stop waits longer than for a local scan. */
    public static final int REMOTE_STOP_GRACE_S = 60;
    /** {@code shadownet remote-scan} exit codes (levoai/shadownet#475). 1 = fail-severity reached (unused: the plugin gates itself). */
    public static final int REMOTE_EXIT_GATE = 1;
    /** Scan failed, was cancelled, timed out or was not picked up by a runner. */
    public static final int REMOTE_EXIT_SCAN_FAILED = 2;
    /** Usage, authentication, profile or configuration error. */
    public static final int REMOTE_EXIT_USAGE = 3;

    /** Environment variable names the scanner reads; only these are ever forwarded into the container. */
    public static final List<String> FORWARDED_ENV = List.of(
            "LEVOAI_AUTH_KEY", "LEVOAI_ORG_ID", "LEVOAI_BASE_URL", "LEVOAI_SATELLITE_URL",
            "LEVOAI_USERNAME", "LEVOAI_PASSWORD", "LEVOAI_TOKEN", "OPENAI_API_KEY", "ANTHROPIC_API_KEY",
            "LEVOAI_LLM_API_KEY");

    private ShadownetDockerTool() {
    }

    /** Folders on the agent for one step invocation, and the random id that names its folder and containers. */
    public static final class Dirs {
        public final FilePath home;
        public final FilePath reports;
        /** Unique per step invocation: parallel steps, and builds of other jobs, never share a folder or container. */
        public final String id;

        Dirs(FilePath home, FilePath reports, String id) {
            this.home = home;
            this.reports = reports;
            this.id = id;
        }
    }

    /** Options of one scan, already validated and env-expanded. */
    public static final class ScanOptions {
        public String targetUrl;
        public String scanName;
        public String scanDepth;
        public int timeoutSeconds;
        public String authStrategy;
        public String loginUrl;
        public String llmProvider;
        public boolean hasConfigFile;
        public String extraArgs;
    }

    /** Options of one {@code shadownet remote-scan}, already validated and env-expanded. */
    public static final class RemoteScanOptions {
        public String targetUrl;
        public boolean hasConfigFile;
        public String authStrategy;
        public String loginUrl;
        public String scanDepth;
        /** The scan's own budget; 0 leaves the CLI default. */
        public int scanTimeoutSeconds;
        public String scanName;
        public String runOn;
        public String runnerGroup;
        /** How long remote-scan waits for the scan to finish. */
        public int timeoutSeconds;
        /** How long remote-scan waits for a runner to pick the scan up. */
        public int queueTimeoutSeconds;
    }

    @NonNull
    public static Dirs prepareDirs(@NonNull FilePath workspace, @NonNull Run<?, ?> run) throws IOException, InterruptedException {
        FilePath tmp = WorkspaceList.tempDir(workspace);
        if (tmp == null) {
            throw new AbortException("Cannot create a temporary folder next to the workspace " + workspace.getRemote());
        }
        String id = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        FilePath home = tmp.child("levo-dast-" + run.getNumber() + "-" + id);
        home.deleteRecursive();
        home.child(".config").child("configstore").mkdirs();
        home.child(".shadownet").mkdirs();
        FilePath reports = workspace.child(REPORTS_DIR);
        // A levo-dast-reports symlink committed to the repository would make deleteContents() empty its target and
        // send the reports there: remove the link itself, never following it.
        reports.act(new RemoveIfSymlink());
        // Never evaluate a report left over from a previous build.
        if (reports.exists()) {
            reports.deleteContents();
        }
        reports.mkdirs();
        return new Dirs(home, reports, id);
    }

    private static final class RemoveIfSymlink extends MasterToSlaveFileCallable<Void> {
        private static final long serialVersionUID = 1L;

        @Override
        public Void invoke(File f, VirtualChannel channel) throws IOException {
            Path path = f.toPath();
            if (Files.isSymbolicLink(path)) {
                Files.delete(path);
            }
            return null;
        }
    }

    /**
     * Container name: valid for Docker, at most 63 chars. The job name is only for humans reading {@code docker ps}
     * (it is sanitized and may be cut); {@code id} is what makes the name unique.
     */
    @NonNull
    public static String containerName(@NonNull Run<?, ?> run, @NonNull String purpose, @NonNull String id) {
        String job = run.getParent().getFullName().replaceAll("[^a-zA-Z0-9_.-]", "-");
        String suffix = "-" + purpose + "-" + run.getNumber() + "-" + id;
        String base = "levo-dast-" + job;
        int max = 63 - suffix.length();
        if (base.length() > max) {
            base = base.substring(0, max);
        }
        return (base + suffix).replaceAll("-{2,}", "-");
    }

    private static final java.util.regex.Pattern TAG_RE = java.util.regex.Pattern.compile("[A-Za-z0-9_][A-Za-z0-9_.-]{0,127}");
    private static final java.util.regex.Pattern DIGEST_RE = java.util.regex.Pattern.compile("sha256:[a-f0-9]{64}");

    /** A Docker tag (e.g. {@code 1.4.164}) or a content digest ({@code sha256:<64 hex>}) for pinning; blank = default. */
    public static boolean isValidImageTag(@CheckForNull String tag) {
        if (LevoUrls.isBlank(tag)) {
            return true;
        }
        String t = tag.trim();
        return TAG_RE.matcher(t).matches() || DIGEST_RE.matcher(t).matches();
    }

    /** {@code image:tag}, or {@code image@sha256:...} when {@code tag} is a digest. */
    @NonNull
    public static String image(@CheckForNull String tag) {
        if (LevoUrls.isBlank(tag)) {
            return IMAGE + ":" + DEFAULT_TAG;
        }
        String t = tag.trim();
        if (!isValidImageTag(t)) {
            throw new IllegalArgumentException("Invalid image tag: " + t);
        }
        return IMAGE + (t.startsWith("sha256:") ? "@" : ":") + t;
    }

    /** {@code docker run} prefix shared by login and scan. */
    @NonNull
    public static ArgumentListBuilder dockerRun(@NonNull String docker, @NonNull String homePath, @NonNull String reportsPath,
                                         @CheckForNull String uidGid, @NonNull String containerName,
                                         @CheckForNull String configFilePath, @NonNull Iterable<String> envNames) {
        for (String path : new String[] {homePath, reportsPath, configFilePath}) {
            // "-v host:container:mode" cannot express a host path with ':'.
            if (path != null && path.contains(":")) {
                throw new IllegalArgumentException("Docker cannot mount a path containing ':': " + path);
            }
        }
        ArgumentListBuilder a = new ArgumentListBuilder(docker, "run", "--rm", "--name", containerName);
        if (uidGid != null) {
            a.add("--user", uidGid);
        }
        // Chromium needs more than Docker's 64 MB default /dev/shm.
        a.add("--shm-size=2g");
        a.add("-e", "HOME=" + CONTAINER_HOME);
        a.add("-v", homePath + ":" + CONTAINER_HOME + ":rw");
        a.add("-v", reportsPath + ":" + CONTAINER_REPORTS + ":rw");
        if (configFilePath != null) {
            a.add("-v", configFilePath + ":" + CONTAINER_CONFIG + ":ro");
        }
        a.add("-e", "PYTHONUNBUFFERED=1");
        for (String name : envNames) {
            a.add("-e", name);
        }
        return a;
    }

    /** Arguments after the image for {@code shadownet login}. */
    public static void addLoginArgs(@NonNull ArgumentListBuilder a, @CheckForNull String envId, @CheckForNull String envName) {
        a.add("login");
        if (!LevoUrls.isBlank(envId)) {
            a.add("--env-id", envId.trim());
        } else if (!LevoUrls.isBlank(envName)) {
            a.add("--env-name", envName.trim());
        }
    }

    /**
     * Arguments after the image for {@code shadownet scan}. Deliberately no {@code --fail-on} (its exit code 1 is
     * indistinguishable from a crash; the plugin decides from the report) and no {@code --send-issues} (findings
     * are uploaded automatically once login resolved an environment).
     */
    public static void addScanArgs(@NonNull ArgumentListBuilder a, @NonNull ScanOptions o) {
        a.add("scan", o.targetUrl);
        if (o.hasConfigFile) {
            a.add("--config", CONTAINER_CONFIG);
        }
        a.add("--non-interactive");
        a.add("--output", "json");
        a.add("--output-file", CONTAINER_REPORTS + "/" + REPORT_FILE);
        a.add("--scan-depth", LevoUrls.isBlank(o.scanDepth) ? "smart" : o.scanDepth);
        if (o.timeoutSeconds > 0) {
            a.add("--timeout", String.valueOf(o.timeoutSeconds));
        }
        if (!LevoUrls.isBlank(o.scanName)) {
            a.add("--name", o.scanName);
        }
        if (!LevoUrls.isBlank(o.authStrategy) && !"none".equals(o.authStrategy)) {
            a.add("--auth", o.authStrategy);
        }
        if (!LevoUrls.isBlank(o.loginUrl)) {
            a.add("--login-url", o.loginUrl);
        }
        if (!LevoUrls.isBlank(o.llmProvider)) {
            a.add("--llm-provider", o.llmProvider);
        }
        if (!LevoUrls.isBlank(o.extraArgs)) {
            a.addTokenized(o.extraArgs);
        }
    }

    /**
     * Arguments after the image for {@code shadownet remote-scan}. Always {@code --fail-severity none}: the plugin
     * evaluates the report itself, so exit 1 never means "findings".
     */
    public static void addRemoteScanArgs(@NonNull ArgumentListBuilder a, @NonNull RemoteScanOptions o) {
        a.add("remote-scan", "--target-url", o.targetUrl);
        if (o.hasConfigFile) {
            a.add("--config", CONTAINER_CONFIG);
        }
        a.add("--non-interactive");
        if (!LevoUrls.isBlank(o.authStrategy)) {
            a.add("--auth-strategy", o.authStrategy.trim());
        }
        if (!LevoUrls.isBlank(o.loginUrl)) {
            a.add("--login-url", o.loginUrl);
        }
        a.add("--scan-depth", LevoUrls.isBlank(o.scanDepth) ? "smart" : o.scanDepth);
        if (o.scanTimeoutSeconds > 0) {
            a.add("--scan-timeout", String.valueOf(o.scanTimeoutSeconds));
        }
        if (!LevoUrls.isBlank(o.scanName)) {
            a.add("--scan-name", o.scanName);
        }
        boolean onPrem = "on-prem".equals(o.runOn);
        a.add("--run-on", onPrem ? "on-prem" : "cloud");
        if (onPrem && !LevoUrls.isBlank(o.runnerGroup)) {
            a.add("--runner-group", o.runnerGroup);
        }
        a.add("--timeout", String.valueOf(o.timeoutSeconds));
        a.add("--queue-timeout", String.valueOf(o.queueTimeoutSeconds));
        a.add("--fail-severity", "none");
        a.add("--output-file", CONTAINER_REPORTS + "/" + REPORT_FILE);
    }

    /** Names of the given variables that have a non-empty value, in forwarding order. */
    @NonNull
    public static List<String> presentNames(@NonNull Map<String, String> secrets) {
        List<String> names = new ArrayList<>();
        for (String name : FORWARDED_ENV) {
            String v = secrets.get(name);
            if (v != null && !v.isEmpty()) {
                names.add(name);
            }
        }
        return names;
    }

    /** {@link #dockerRun} for a build: docker executable from the context, folders from {@code dirs}. */
    @NonNull
    public static ArgumentListBuilder dockerRun(@NonNull Context c, @NonNull Dirs dirs, @CheckForNull String uidGid,
                                                @NonNull String containerName, @CheckForNull String configFilePath,
                                                @NonNull Iterable<String> envNames) {
        return dockerRun(c.docker, dirs.home.getRemote(), dirs.reports.getRemote(), uidGid, containerName,
                configFilePath, envNames);
    }

    // ------------------------------------------------------------------------------------------------------------
    // Execution

    /** Context for running docker on the build's agent. */
    public static final class Context {
        final Run<?, ?> run;
        final Launcher launcher;
        final TaskListener listener;
        final EnvVars procEnv;
        final String docker;
        /** Values to mask in container output. */
        final List<String> secretValues = new ArrayList<>();

        public Context(@NonNull Run<?, ?> run, @NonNull FilePath workspace, @NonNull Launcher launcher,
                       @NonNull TaskListener listener, @NonNull EnvVars buildEnv, @NonNull Map<String, String> secrets,
                       @CheckForNull String dockerToolName) throws IOException, InterruptedException {
            this.run = run;
            this.launcher = launcher;
            this.listener = listener;
            this.procEnv = new EnvVars(buildEnv);
            // Drop any same-named variables from the build environment, then add ours: only values the user
            // configured on this step are forwarded.
            for (String name : FORWARDED_ENV) {
                this.procEnv.remove(name);
            }
            for (Map.Entry<String, String> e : secrets.entrySet()) {
                if (e.getValue() != null && !e.getValue().isEmpty()) {
                    this.procEnv.put(e.getKey(), e.getValue());
                    if (!NOT_SECRET.contains(e.getKey())) {
                        this.secretValues.add(e.getValue());
                    }
                }
            }
            this.docker = dockerExecutable(workspace, launcher, buildEnv, dockerToolName);
        }

        /** The build log, with every secret value replaced by {@code ****}. */
        SecretMaskingOutputStream maskedLog() {
            return new SecretMaskingOutputStream(listener.getLogger(), secretValues);
        }
    }

    /** Forwarded variables that are configuration, not secrets (masking them would only garble the log). */
    static final List<String> NOT_SECRET = List.of("LEVOAI_ORG_ID", "LEVOAI_BASE_URL", "LEVOAI_SATELLITE_URL", "LEVOAI_USERNAME");

    private static String dockerExecutable(FilePath workspace, Launcher launcher, EnvVars env, @CheckForNull String toolName)
            throws IOException, InterruptedException {
        // The node that runs this step is the one that owns the workspace (inside node('x') {} in Pipeline, too);
        // Run.getExecutor() would be the controller's flyweight executor there.
        Node node = Optional.ofNullable(workspace.toComputer()).map(Computer::getNode).orElse(null);
        return DockerTool.getExecutable(toolName, node, launcher.getListener(), env);
    }

    /** uid:gid of the agent user on Linux (so files written into the workspace are owned by it), else null. */
    @CheckForNull
    public static String linuxUidGid(@NonNull Launcher launcher, @NonNull EnvVars env) throws IOException, InterruptedException {
        String os = run(launcher, env, new ArgumentListBuilder("uname", "-s"));
        if (os == null || !os.trim().toLowerCase(Locale.ROOT).startsWith("linux")) {
            return null;
        }
        String uid = run(launcher, env, new ArgumentListBuilder("id", "-u"));
        String gid = run(launcher, env, new ArgumentListBuilder("id", "-g"));
        if (LevoUrls.isBlank(uid) || LevoUrls.isBlank(gid)) {
            return null;
        }
        return uid.trim() + ":" + gid.trim();
    }

    @CheckForNull
    private static String run(Launcher launcher, EnvVars env, ArgumentListBuilder cmd) throws IOException, InterruptedException {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        int code = launcher.launch().cmds(cmd).envs(env).stdout(out).quiet(true).start()
                .joinWithTimeout(60, TimeUnit.SECONDS, launcher.getListener());
        return code == 0 ? out.toString(java.nio.charset.StandardCharsets.UTF_8.name()) : null;
    }

    public static void pull(@NonNull Context c, @NonNull String image) throws IOException, InterruptedException {
        PrintStream log = c.listener.getLogger();
        log.println("[Levo DAST] Pulling " + image + " (the first pull is ~3 GB) ...");
        SecretMaskingOutputStream out = c.maskedLog();
        int code;
        try {
            code = c.launcher.launch().cmds(new ArgumentListBuilder(c.docker, "pull", image)).envs(c.procEnv)
                    .stdout(out).quiet(true).start().joinWithTimeout(PULL_TIMEOUT_S, TimeUnit.SECONDS, c.listener);
        } finally {
            out.flushLine();
        }
        if (code != 0) {
            throw new AbortException("[Levo DAST] Could not pull " + image + " (exit " + code
                    + "). Check that the agent can reach Docker Hub (or pre-pull/mirror the image).");
        }
    }

    /**
     * Runs a container to completion. Stops it when the build is aborted or the wait times out (killing the docker
     * client alone would leave the scanner running against the target).
     *
     * @return exit code; {@link Integer#MIN_VALUE} when the wait timed out
     */
    public static int runContainer(@NonNull Context c, @NonNull ArgumentListBuilder args, @NonNull String containerName,
                                   long timeoutSeconds) throws IOException, InterruptedException {
        return runContainer(c, args, containerName, timeoutSeconds, STOP_GRACE_S);
    }

    /** As {@link #runContainer(Context, ArgumentListBuilder, String, long)} with a custom {@code docker stop} grace. */
    public static int runContainer(@NonNull Context c, @NonNull ArgumentListBuilder args, @NonNull String containerName,
                                   long timeoutSeconds, int stopGraceSeconds) throws IOException, InterruptedException {
        long start = System.nanoTime();
        SecretMaskingOutputStream out = c.maskedLog();
        try {
            // Secrets are forwarded by name only, so masked arguments are not needed; the output may still echo
            // a secret value from the container's environment, so it is masked.
            int code = c.launcher.launch().cmds(args).envs(c.procEnv).stdout(out).quiet(false).start()
                    .joinWithTimeout(timeoutSeconds, TimeUnit.SECONDS, c.listener);
            long elapsed = TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - start);
            if (elapsed >= timeoutSeconds) {
                c.listener.getLogger().println("[Levo DAST] Gave up waiting after " + elapsed + "s; stopping the scanner.");
                return Integer.MIN_VALUE;
            }
            return code;
        } catch (InterruptedException e) {
            // The finally block stops it (once).
            c.listener.getLogger().println("[Levo DAST] Build aborted; stopping container " + containerName);
            throw e;
        } finally {
            stopQuietly(c, containerName, stopGraceSeconds);
            out.flushLine();
        }
    }

    /** {@code docker stop}; the container is started with --rm so it is removed afterwards. Never throws. */
    static void stopQuietly(@NonNull Context c, @NonNull String containerName, int graceSeconds) {
        try {
            ArgumentListBuilder a = new ArgumentListBuilder(c.docker, "stop", "-t", String.valueOf(graceSeconds), containerName);
            // Use a fresh launcher call; quiet because "No such container" is the normal case.
            c.launcher.launch().cmds(a).envs(c.procEnv).stdout(new java.io.ByteArrayOutputStream()).quiet(true).start()
                    .joinWithTimeout(graceSeconds + 30L, TimeUnit.SECONDS, c.listener);
        } catch (IOException | InterruptedException | RuntimeException e) {
            c.listener.getLogger().println("[Levo DAST] Note: could not stop " + containerName + ": " + e.getMessage());
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /** Ordered map helper so callers can build the secrets map fluently. */
    @NonNull
    public static Map<String, String> secrets() {
        return new LinkedHashMap<>();
    }
}
