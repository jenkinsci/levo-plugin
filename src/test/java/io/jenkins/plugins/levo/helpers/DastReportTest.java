package io.jenkins.plugins.levo.helpers;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

import javax.xml.parsers.DocumentBuilderFactory;

import org.junit.jupiter.api.Test;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

class DastReportTest {

    static String fixture(String name) throws IOException {
        try (InputStream in = DastReportTest.class.getResourceAsStream("/io/jenkins/plugins/levo/" + name)) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    @Test
    void statusIsParsed() {
        assertTrue(DastReport.parse("{\"scan_id\":\"s\",\"status\":\"completed\"}").isCompleted());
        assertTrue(DastReport.parse("{\"scan_id\":\"s\"}").isCompleted(), "no status: predates the field");
        DastReport timeout = DastReport.parse("{\"scan_id\":\"s\",\"status\":\"TIMEOUT\"}");
        assertTrue(timeout.isTimedOut());
        assertEquals("timeout", timeout.getStatus());
        DastReport failed = DastReport.parse("{\"scan_id\":\"s\",\"status\":\"failed\"}");
        assertTrue(!failed.isCompleted() && !failed.isTimedOut());
    }

    @Test
    void parsesShadownetReport() throws Exception {
        DastReport r = DastReport.parse(fixture("report-mixed.json"));
        assertEquals("7f1c2a9e-0000-4000-8000-000000000001", r.getScanId());
        assertEquals(4, r.getTotal());
        assertEquals(1, r.count("critical"));
        assertEquals(2, r.count("high"));
        assertEquals(0, r.count("medium"));
        assertEquals(1, r.count("info"));
        assertEquals(4, r.getFindings().size());
    }

    @Test
    void gateMatrix() throws Exception {
        DastReport r = DastReport.parse(fixture("report-mixed.json"));
        assertEquals(1, r.countAtOrAbove("critical"));
        assertEquals(3, r.countAtOrAbove("high"));
        assertEquals(3, r.countAtOrAbove("medium"));
        assertEquals(3, r.countAtOrAbove("low"));
        assertEquals(0, r.countAtOrAbove("none"));
        assertEquals(0, r.countAtOrAbove(null));
        DastReport clean = DastReport.parse(fixture("report-clean.json"));
        assertEquals(0, clean.countAtOrAbove("low"));
    }

    @Test
    void scanIdAloneIsAReport() {
        DastReport r = DastReport.parse("{\"scan_id\": \"s-1\", \"target_url\": \"https://t\"}");
        assertEquals("s-1", r.getScanId());
        assertEquals(0, r.getTotal());
    }

    @Test
    void rejectsJsonThatIsNotAScanReport() {
        // Fail closed: these used to parse as a clean report and PASS the gate.
        assertThrows(IllegalArgumentException.class, () -> DastReport.parse("{\"scan_id\": null, \"target_url\": \"https://t\"}"));
        assertThrows(IllegalArgumentException.class, () -> DastReport.parse("{\"error\": \"unauthorized\"}"));
        assertThrows(IllegalArgumentException.class, () -> DastReport.parse("{}"));
        IllegalArgumentException sarif = assertThrows(IllegalArgumentException.class, () -> DastReport.parse(
                "{\"$schema\": \"https://json.schemastore.org/sarif-2.1.0.json\", \"version\": \"2.1.0\", \"runs\": []}"));
        assertTrue(sarif.getMessage().contains("SARIF"), sarif.getMessage());
    }

    @Test
    void summaryAndDetailsDisagreeTakesTheMaxPerSeverity() {
        // Summary says no critical, the details have one; the details say no medium, the summary has two.
        DastReport r = DastReport.parse("{\"scan_id\": \"s\", \"findings\": {\"total\": 2, \"by_severity\": "
                + "{\"critical\": 0, \"medium\": 2}}, \"findings_details\": [{\"name\": \"a\", \"severity\": \"critical\"}]}");
        assertEquals(1, r.count("critical"));
        assertEquals(2, r.count("medium"));
        assertEquals(3, r.getTotal());
        assertEquals(1, r.countAtOrAbove("critical"));
    }

    @Test
    void unknownSeverityCountsAsCritical() {
        DastReport r = DastReport.parse("{\"scan_id\": \"s\", \"findings_details\": [{\"name\": \"a\", \"severity\": \"urgent\"}, "
                + "{\"name\": \"b\"}]}");
        assertEquals(2, r.count("critical"), "unknown and missing severities fail closed");
        DastReport summaryOnly = DastReport.parse("{\"findings\": {\"by_severity\": {\"blocker\": 2, \"low\": 1}}}");
        assertEquals(2, summaryOnly.count("critical"));
        assertEquals(2, summaryOnly.countAtOrAbove("critical"));
    }

    @Test
    void derivesCountsFromDetailsWhenSummaryMissing() {
        DastReport r = DastReport.parse("{\"findings_details\": [{\"name\": \"a\", \"severity\": \"HIGH\"}, {\"name\": \"b\", \"severity\": \"informational\"}]}");
        assertEquals(2, r.getTotal());
        assertEquals(1, r.count("high"));
        assertEquals(1, r.count("info"));
    }

    @Test
    void platformSeverityKeysAreNormalised() {
        DastReport r = DastReport.parse("{\"findings\": {\"total\": 3, \"by_severity\": {\"CRITICAL\": 1, \"SEVERITY_HIGH\": 1, \"INFORMATIONAL\": 1}}}");
        assertEquals(1, r.count("critical"));
        assertEquals(1, r.count("high"));
        assertEquals(1, r.count("info"));
    }

    @Test
    void rejectsNonJson() {
        assertThrows(IllegalArgumentException.class, () -> DastReport.parse("not json"));
        assertThrows(IllegalArgumentException.class, () -> DastReport.parse("[1,2]"));
    }

    @Test
    void junitPerFinding() throws Exception {
        DastReport r = DastReport.parse(fixture("report-mixed.json"));
        Document d = parseXml(r.junitXml("high", "https://app.levo.ai/scans/dast/x/summary"));
        Element suite = d.getDocumentElement();
        assertEquals("4", suite.getAttribute("tests"));
        assertEquals("3", suite.getAttribute("failures"));
        NodeList failures = d.getElementsByTagName("failure");
        assertEquals(3, failures.getLength());
        String all = d.getDocumentElement().getTextContent();
        // The evidence contains "]]>" and a control character; both must survive / be dropped safely.
        assertTrue(all.contains("payload ]]> end"), all);
        assertTrue(all.contains("Levo: https://app.levo.ai/scans/dast/x/summary"));
    }

    @Test
    void junitNoneNeverFails() throws Exception {
        DastReport r = DastReport.parse(fixture("report-mixed.json"));
        Document d = parseXml(r.junitXml("none", null));
        assertEquals("0", d.getDocumentElement().getAttribute("failures"));
        assertEquals(0, d.getElementsByTagName("failure").getLength());
    }

    @Test
    void junitEmptyReportHasOnePassingCase() throws Exception {
        DastReport r = DastReport.parse(fixture("report-clean.json"));
        Document d = parseXml(r.junitXml("low", null));
        assertEquals("1", d.getDocumentElement().getAttribute("tests"));
        assertEquals("No findings", ((Element) d.getElementsByTagName("testcase").item(0)).getAttribute("name"));
    }

    @Test
    void junitWithoutDetailsGroupsBySeverity() throws Exception {
        DastReport r = DastReport.parse("{\"scan_id\": \"s\", \"findings\": {\"total\": 5, \"by_severity\": {\"critical\": 0, \"high\": 2, \"medium\": 3, \"low\": 0, \"info\": 0}}, \"findings_details\": []}");
        Document d = parseXml(r.junitXml("high", "https://link"));
        assertEquals("2", d.getDocumentElement().getAttribute("tests"));
        assertEquals("1", d.getDocumentElement().getAttribute("failures"));
    }

    @Test
    void summaryTable() throws Exception {
        DastReport r = DastReport.parse(fixture("report-mixed.json"));
        String t = r.summaryTable("https://app/x", "high", "FAILURE");
        assertTrue(t.contains("Critical 1 | High 2 | Medium 0 | Low 0 | Info 1"), t);
        assertTrue(t.contains("fail on >= high -> 3 finding(s)"), t);
        assertTrue(t.contains("https://app/x"), t);
        assertTrue(r.summaryTable(null, "none", "PASS").contains("never fail"));
    }

    private static Document parseXml(String xml) throws Exception {
        DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
        f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        return f.newDocumentBuilder().parse(new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)));
    }
}
