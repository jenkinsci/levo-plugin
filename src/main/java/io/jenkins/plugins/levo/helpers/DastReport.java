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

import java.io.StringWriter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import javax.xml.stream.XMLOutputFactory;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamWriter;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import net.sf.json.JSONArray;
import net.sf.json.JSONException;
import net.sf.json.JSONObject;

/**
 * A Levo DAST report as written by {@code shadownet scan --output json} (agent mode) or
 * {@code shadownet remote-scan --output-file} (Levo-hosted mode). Both share this shape:
 * <pre>{"scan_id": "...", "target_url": "...", "findings": {"total": N, "by_severity": {"critical": n, ...}},
 *  "findings_details": [{"name", "severity", "category", "url", "method", "parameter", "cwe_id", ...}]}</pre>
 */
public final class DastReport {
    /** Lowest to highest. */
    public static final List<String> SEVERITIES = List.of("info", "low", "medium", "high", "critical");
    public static final String NONE = "none";
    static final int MAX_TEXT = 4096;

    private final String scanId;
    private final String targetUrl;
    private final String status;
    private final int total;
    private final Map<String, Integer> bySeverity;
    private final List<Finding> findings;

    /** The parts of a finding that end up in JUnit. */
    public static final class Finding {
        final String name;
        final String severity;
        final String category;
        final String url;
        final String method;
        final String parameter;
        final String cweId;
        final String description;
        final String remediation;
        final String evidence;

        Finding(JSONObject o) {
            name = str(o, "name", "Unnamed finding");
            severity = classifySeverity(str(o, "severity", ""));
            category = str(o, "category", "general");
            url = str(o, "url", "");
            method = str(o, "method", "");
            parameter = str(o, "parameter", "");
            cweId = str(o, "cwe_id", "");
            description = str(o, "description", "");
            remediation = str(o, "remediation", "");
            evidence = str(o, "evidence", "");
        }
    }

    private DastReport(String scanId, String targetUrl, String status, int total, Map<String, Integer> bySeverity, List<Finding> findings) {
        this.scanId = scanId;
        this.targetUrl = targetUrl;
        this.status = status;
        this.total = total;
        this.bySeverity = bySeverity;
        this.findings = findings;
    }

    /**
     * Fail-closed: severity counts are the per-severity maximum of the summary ({@code findings.by_severity}) and
     * the details ({@code findings_details}), and an unknown or missing severity counts as critical.
     *
     * @throws IllegalArgumentException when the text is not a Levo DAST report: not a JSON object, or a JSON object
     *         with neither {@code scan_id} nor {@code findings}/{@code findings_details} (e.g. a SARIF report or an
     *         error document)
     */
    @NonNull
    public static DastReport parse(@NonNull String json) {
        JSONObject root;
        try {
            root = JSONObject.fromObject(json);
        } catch (JSONException | ClassCastException e) {
            throw new IllegalArgumentException("Levo DAST report is not valid JSON: " + e.getMessage(), e);
        }
        if (root == null || root.isNullObject()) {
            throw new IllegalArgumentException("Levo DAST report is empty");
        }
        String rawScanId = root.optString("scan_id", "");
        boolean hasScanId = !rawScanId.isEmpty() && !"null".equals(rawScanId);
        boolean hasFindings = root.opt("findings") instanceof JSONObject && !root.getJSONObject("findings").isNullObject();
        boolean hasDetails = root.opt("findings_details") instanceof JSONArray;
        if (!hasScanId && !hasFindings && !hasDetails) {
            String hint = root.has("runs") || root.has("$schema") ? " (looks like SARIF)" : "";
            throw new IllegalArgumentException("not a Levo DAST scan report" + hint
                    + ": it has neither scan_id nor findings");
        }
        Map<String, Integer> summaryCounts = zeroCounts();
        int total = 0;
        JSONObject summary = hasFindings ? root.getJSONObject("findings") : null;
        if (summary != null) {
            JSONObject by = summary.optJSONObject("by_severity");
            if (by != null && !by.isNullObject()) {
                for (Object key : by.keySet()) {
                    summaryCounts.merge(classifySeverity(String.valueOf(key)),
                            Math.max(0, by.optInt(String.valueOf(key), 0)), Integer::sum);
                }
            }
            total = summary.optInt("total", 0);
        }
        List<Finding> findings = new ArrayList<>();
        JSONArray details = root.optJSONArray("findings_details");
        if (details != null) {
            for (int i = 0; i < details.size(); i++) {
                Object o = details.get(i);
                if (o instanceof JSONObject) {
                    findings.add(new Finding((JSONObject) o));
                }
            }
        }
        Map<String, Integer> detailCounts = zeroCounts();
        for (Finding f : findings) {
            detailCounts.merge(f.severity, 1, Integer::sum);
        }
        // The summary and the details can disagree (e.g. a truncated details list, or a summary that drops a
        // severity it does not know): take the larger count per severity so the gate never under-counts.
        Map<String, Integer> counts = zeroCounts();
        for (String sev : SEVERITIES) {
            counts.put(sev, Math.max(summaryCounts.get(sev), detailCounts.get(sev)));
        }
        int counted = counts.values().stream().mapToInt(Integer::intValue).sum();
        if (total < counted) {
            total = counted;
        }
        String scanId = hasScanId ? rawScanId : "";
        String rawStatus = root.optString("status", "");
        String status = "null".equals(rawStatus) ? "" : rawStatus.trim().toLowerCase(Locale.ROOT);
        return new DastReport(scanId, root.optString("target_url", ""), status, total,
                Collections.unmodifiableMap(counts), Collections.unmodifiableList(findings));
    }

    @NonNull
    public String getScanId() {
        return scanId;
    }

    @NonNull
    public String getTargetUrl() {
        return targetUrl;
    }

    /** The scan's {@code status}, lower case; empty when the report has none. */
    @NonNull
    public String getStatus() {
        return status;
    }

    /** The scan ran to the end: {@code completed}, or no status at all (reports that predate the field). */
    public boolean isCompleted() {
        return status.isEmpty() || "completed".equals(status);
    }

    /** The scan stopped at its own time budget: its findings are real but incomplete. */
    public boolean isTimedOut() {
        return "timeout".equals(status);
    }

    public int getTotal() {
        return total;
    }

    public int count(String severity) {
        Integer c = bySeverity.get(normalizeSeverity(severity));
        return c == null ? 0 : c;
    }

    @NonNull
    public List<Finding> getFindings() {
        return findings;
    }

    /** Number of findings whose severity is at or above {@code failSeverity}; 0 for "none". */
    public int countAtOrAbove(@CheckForNull String failSeverity) {
        int threshold = rank(failSeverity);
        if (threshold < 0) {
            return 0;
        }
        int hits = 0;
        for (int i = threshold; i < SEVERITIES.size(); i++) {
            hits += count(SEVERITIES.get(i));
        }
        return hits;
    }

    /** Index into {@link #SEVERITIES}, or -1 for none/unknown. */
    public static int rank(@CheckForNull String severity) {
        if (severity == null) {
            return -1;
        }
        return SEVERITIES.indexOf(normalizeSeverity(severity));
    }

    private static Map<String, Integer> zeroCounts() {
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (String s : SEVERITIES) {
            counts.put(s, 0);
        }
        return counts;
    }

    /** Severity of a reported finding; anything unknown (or missing) counts as critical so the gate fails closed. */
    static String classifySeverity(String raw) {
        String s = normalizeSeverity(raw);
        return SEVERITIES.contains(s) ? s : "critical";
    }

    static String normalizeSeverity(String raw) {
        String s = raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
        if (s.startsWith("severity_")) {
            s = s.substring("severity_".length());
        }
        switch (s) {
            case "informational":
            case "information":
            case "none_severity":
                return "info";
            case "moderate":
                return "medium";
            default:
                return s;
        }
    }

    /**
     * JUnit XML: one test case per finding (failing when at or above the threshold). When the report has no
     * per-finding details (Levo-hosted mode), one test case per severity that has findings.
     */
    @NonNull
    public String junitXml(@CheckForNull String failSeverity, @CheckForNull String uiLink) {
        int threshold = rank(failSeverity);
        String target = targetUrl.isEmpty() ? "target" : targetUrl;
        try {
            StringWriter out = new StringWriter();
            XMLStreamWriter w = XMLOutputFactory.newFactory().createXMLStreamWriter(out);
            w.writeStartDocument("UTF-8", "1.0");
            w.writeCharacters("\n");
            List<String[]> cases = new ArrayList<>(); // classname, name, severity, failureText, systemOut
            if (!findings.isEmpty()) {
                for (Finding f : findings) {
                    String name = f.name + " - " + (f.method.isEmpty() ? "" : f.method + " ") + f.url
                            + (f.parameter.isEmpty() ? "" : " [" + f.parameter + "]");
                    StringBuilder text = new StringBuilder();
                    if (!f.cweId.isEmpty()) {
                        text.append("CWE: ").append(f.cweId).append('\n');
                    }
                    text.append(f.description);
                    if (!f.remediation.isEmpty()) {
                        text.append("\n\nRemediation: ").append(f.remediation);
                    }
                    if (uiLink != null) {
                        text.append("\nLevo: ").append(uiLink);
                    }
                    cases.add(new String[] {"levo.dast." + f.severity + "." + sanitizeClass(f.category),
                            name, f.severity, truncate(text.toString()), truncate(f.evidence)});
                }
            } else {
                for (int i = SEVERITIES.size() - 1; i >= 0; i--) {
                    String sev = SEVERITIES.get(i);
                    int n = count(sev);
                    if (n > 0) {
                        String text = n + " " + sev + " finding(s)" + (uiLink != null ? " - details: " + uiLink : "");
                        cases.add(new String[] {"levo.dast." + sev, n + " " + sev + " finding(s)", sev, text, ""});
                    }
                }
            }
            int failures = 0;
            for (String[] c : cases) {
                if (threshold >= 0 && rank(c[2]) >= threshold) {
                    failures++;
                }
            }
            w.writeStartElement("testsuite");
            w.writeAttribute("name", "Levo DAST - " + target);
            w.writeAttribute("tests", String.valueOf(Math.max(cases.size(), 1)));
            w.writeAttribute("failures", String.valueOf(failures));
            w.writeAttribute("errors", "0");
            w.writeAttribute("skipped", "0");
            w.writeCharacters("\n");
            if (cases.isEmpty()) {
                w.writeStartElement("testcase");
                w.writeAttribute("classname", "levo.dast");
                w.writeAttribute("name", "No findings");
                w.writeEndElement();
                w.writeCharacters("\n");
            }
            for (String[] c : cases) {
                w.writeStartElement("testcase");
                w.writeAttribute("classname", c[0]);
                w.writeAttribute("name", clean(c[1]));
                boolean failing = threshold >= 0 && rank(c[2]) >= threshold;
                if (failing) {
                    w.writeStartElement("failure");
                    w.writeAttribute("type", c[2]);
                    w.writeAttribute("message", clean(c[1]));
                    writeCData(w, c[3]);
                    w.writeEndElement();
                } else if (!c[3].isEmpty()) {
                    w.writeStartElement("system-err");
                    writeCData(w, "[" + c[2] + "] " + c[3]);
                    w.writeEndElement();
                }
                if (!c[4].isEmpty()) {
                    w.writeStartElement("system-out");
                    writeCData(w, c[4]);
                    w.writeEndElement();
                }
                w.writeEndElement();
                w.writeCharacters("\n");
            }
            w.writeEndElement();
            w.writeEndDocument();
            w.close();
            return out.toString() + "\n";
        } catch (XMLStreamException e) {
            throw new IllegalStateException("Could not write JUnit XML", e);
        }
    }

    /** Box printed at the end of the step. */
    @NonNull
    public String summaryTable(@CheckForNull String uiLink, @CheckForNull String failSeverity, @NonNull String outcome) {
        String line = "─".repeat(62);
        StringBuilder b = new StringBuilder();
        b.append('┌').append(line).append('\n');
        b.append("│ Levo DAST scan - ").append(targetUrl.isEmpty() ? "(target unknown)" : targetUrl).append('\n');
        b.append('├').append(line).append('\n');
        b.append(String.format(Locale.ROOT, "│ %-15s %s%n", "Scan ID", scanId.isEmpty() ? "unknown" : scanId));
        if (uiLink != null) {
            b.append(String.format(Locale.ROOT, "│ %-15s %s%n", "View in Levo", uiLink));
        }
        b.append(String.format(Locale.ROOT, "│ %-15s %d%n", "Total", total));
        b.append(String.format(Locale.ROOT, "│ Critical %d | High %d | Medium %d | Low %d | Info %d%n",
                count("critical"), count("high"), count("medium"), count("low"), count("info")));
        String gate = rank(failSeverity) < 0
                ? "fail on severity: none (findings never fail the build)"
                : "fail on >= " + normalizeSeverity(failSeverity) + " -> " + countAtOrAbove(failSeverity) + " finding(s)";
        b.append(String.format(Locale.ROOT, "│ %-15s %s%n", "Gate", gate));
        b.append(String.format(Locale.ROOT, "│ %-15s %s%n", "Result", outcome));
        b.append('└').append(line).append('\n');
        return b.toString();
    }

    private static void writeCData(XMLStreamWriter w, String text) throws XMLStreamException {
        String safe = clean(text);
        // A CDATA section cannot contain "]]>": split it across two sections.
        String[] parts = safe.split("]]>", -1);
        for (int i = 0; i < parts.length; i++) {
            String part = (i > 0 ? ">" : "") + parts[i] + (i < parts.length - 1 ? "]]" : "");
            w.writeCData(part);
        }
    }

    /** Remove characters that are illegal in XML 1.0. */
    static String clean(String s) {
        if (s == null) {
            return "";
        }
        StringBuilder b = new StringBuilder(s.length());
        s.codePoints().forEach(cp -> {
            if (cp == 0x9 || cp == 0xA || cp == 0xD || (cp >= 0x20 && cp <= 0xD7FF)
                    || (cp >= 0xE000 && cp <= 0xFFFD) || (cp >= 0x10000 && cp <= 0x10FFFF)) {
                b.appendCodePoint(cp);
            }
        });
        return b.toString();
    }

    private static String sanitizeClass(String s) {
        String r = s.replaceAll("[^A-Za-z0-9_]+", "_");
        return r.isEmpty() ? "general" : r;
    }

    private static String truncate(String s) {
        return s.length() <= MAX_TEXT ? s : s.substring(0, MAX_TEXT) + "... (truncated)";
    }

    private static String str(JSONObject o, String key, String dflt) {
        Object v = o.opt(key);
        if (v == null || v instanceof net.sf.json.JSONNull) {
            return dflt;
        }
        if (v instanceof JSONArray) {
            JSONArray a = (JSONArray) v;
            List<String> parts = new ArrayList<>();
            for (int i = 0; i < a.size(); i++) {
                parts.add(String.valueOf(a.get(i)));
            }
            return String.join(", ", parts);
        }
        String s = String.valueOf(v);
        return s.isEmpty() ? dflt : s;
    }
}
