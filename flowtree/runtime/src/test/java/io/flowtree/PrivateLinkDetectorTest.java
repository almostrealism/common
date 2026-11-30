/*
 * Copyright 2026 Michael Murray
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package io.flowtree;

import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Tests the Java half of the private-link defense: {@link PrivateLinkDetector}
 * detection, normalisation, redaction, and the content-scan variant, plus the
 * {@link PrivateLinkIncident} record-and-alert reporting.
 *
 * <p>Every link literal is assembled from fragments at run time so this source
 * file carries no intact private link that a scanner (or reviewer) would flag.</p>
 */
public class PrivateLinkDetectorTest extends TestSuiteBase {

    /** The claude.ai host, assembled so this source carries no intact host literal. */
    private static final String HOST = "claude" + ".ai";

    /** A fake bare session id, long enough to match the detector. */
    private static final String SESSION = "session_" + "fakefakefake1234";

    /** A fake Claude Code session URL built from fragments. */
    private static final String CODE_URL = "https://" + HOST + "/code/" + SESSION;

    /** A Claude Code session URL is detected. */
    @Test(timeout = 30000)
    public void detectsCodeSessionUrl() {
        assertTrue(PrivateLinkDetector.containsPrivateLink("done " + CODE_URL));
    }

    /** A bare session id with no surrounding URL is detected. */
    @Test(timeout = 30000)
    public void detectsBareSessionId() {
        assertTrue(PrivateLinkDetector.containsPrivateLink("see " + SESSION));
    }

    /** A Claude-Session attribution trailer is detected. */
    @Test(timeout = 30000)
    public void detectsClaudeSessionTrailer() {
        assertTrue(PrivateLinkDetector.containsPrivateLink(
                "Claude" + "-Session" + ": " + CODE_URL));
    }

    /** A Co-Authored-By line crediting Claude is detected. */
    @Test(timeout = 30000)
    public void detectsCoauthoredByClaude() {
        assertTrue(PrivateLinkDetector.containsPrivateLink(
                "Co-Authored" + "-By: Claude <noreply@" + "anthropic.com>"));
    }

    /** Ordinary prose, including the word "session", is not flagged. */
    @Test(timeout = 30000)
    public void cleanTextIsNotFlagged() {
        assertFalse(PrivateLinkDetector.containsPrivateLink(
                "Fix the matmul kernel offset bug."));
        assertFalse(PrivateLinkDetector.containsPrivateLink(
                "The training session improved accuracy."));
    }

    /** A URL-encoded link is decoded and detected. */
    @Test(timeout = 30000)
    public void seesThroughUrlEncoding() {
        assertTrue(PrivateLinkDetector.containsPrivateLink(
                "https://" + HOST + "%2Fcode%2F" + SESSION));
    }

    /** An HTML-entity-encoded link is decoded and detected. */
    @Test(timeout = 30000)
    public void seesThroughHtmlEntities() {
        assertTrue(PrivateLinkDetector.containsPrivateLink(
                "https://" + HOST + "&#47;code&#47;" + SESSION));
    }

    /** A link broken up by zero-width characters is detected. */
    @Test(timeout = 30000)
    public void seesThroughZeroWidthCharacters() {
        String zw = "​";
        assertTrue(PrivateLinkDetector.containsPrivateLink(
                "https://" + HOST + "/co" + zw + "de/" + SESSION));
    }

    /** A link split across a line break is detected. */
    @Test(timeout = 30000)
    public void seesThroughLineWrap() {
        assertTrue(PrivateLinkDetector.containsPrivateLink(
                "https://" + HOST + "/code/\n" + SESSION));
    }

    /** Redaction hides the link while keeping the surrounding text. */
    @Test(timeout = 30000)
    public void redactionHidesTheLink() {
        String redacted = PrivateLinkDetector.redact("start " + CODE_URL + " end");
        assertFalse(redacted.contains(SESSION));
        assertTrue(redacted.contains(PrivateLinkDetector.REDACTION));
        assertTrue(redacted.contains("start"));
        assertTrue(redacted.contains("end"));
    }

    /**
     * A link whose path separators are JSON-escaped solidi, as a serialised
     * GitHub body carries them, is decoded and detected.
     */
    @Test(timeout = 30000)
    public void seesThroughJsonEscapedSolidus() {
        assertTrue(PrivateLinkDetector.containsPrivateLink(
                "https://" + HOST + "\\/code\\/" + SESSION));
    }

    /** A link with a {@code \\uXXXX} JSON code-point escape is decoded and detected. */
    @Test(timeout = 30000)
    public void seesThroughJsonUnicodeEscape() {
        assertTrue(PrivateLinkDetector.containsPrivateLink(
                "\\u0063" + "laude.ai" + "/code/" + SESSION));
    }

    /**
     * A zero-width character introduced by decoding (percent-encoded inside the
     * path) is removed after the decode pass, so the split link is detected.
     */
    @Test(timeout = 30000)
    public void seesThroughZeroWidthRevealedByDecoding() {
        assertTrue(PrivateLinkDetector.containsPrivateLink(
                "https://" + HOST + "/co%E2%80%8Bde/" + SESSION));
    }

    /**
     * Ordinary prose where a literal {@code session_} precedes a word is not
     * flagged: the bare-id pattern is not matched against the whitespace-collapsed
     * variant, so joining it to the next word cannot fabricate a session id.
     */
    @Test(timeout = 30000)
    public void collapsedVariantDoesNotFabricateBareSessionId() {
        assertFalse(PrivateLinkDetector.containsPrivateLink(
                "The session_ identifier is documented here."));
    }

    /**
     * Redaction of a URL split by whitespace inside its path — detected only on
     * the collapsed variant — redacts wholesale, leaving no recoverable fragment.
     */
    @Test(timeout = 30000)
    public void redactionHidesAWhitespaceSplitLink() {
        String redacted = PrivateLinkDetector.redact(
                "see https://" + HOST + "/co\nde/" + SESSION + " for the trace");
        assertFalse(redacted.contains(SESSION));
        assertFalse(redacted.contains(HOST + "/code"));
        assertTrue(redacted.contains(PrivateLinkDetector.REDACTION));
    }

    /** Content scanning ignores a quoted attribution word but catches a real link. */
    @Test(timeout = 30000)
    public void scanFileContentIgnoresAttributionWordsButCatchesLinks() {
        assertTrue(PrivateLinkDetector.scanFileContent(
                "This file documents the Co-Authored" + "-By Claude policy.").isEmpty());
        assertFalse(PrivateLinkDetector.scanFileContent("link: " + CODE_URL).isEmpty());
    }

    /**
     * A URL rule that matches only the host and application segment still
     * redacts the share suffix that follows it.
     */
    @Test(timeout = 30000)
    public void redactionRemovesTheShareSuffix() {
        String redacted = PrivateLinkDetector.redact(
                "see https://" + HOST + "/share/" + "abc123def456" + " now");
        assertFalse(redacted.contains("abc123def456"));
        assertEquals("see https://" + PrivateLinkDetector.REDACTION + " now", redacted);
    }

    /** A hyphenated session suffix after the code segment is redacted with it. */
    @Test(timeout = 30000)
    public void redactionRemovesAHyphenatedSessionSuffix() {
        String redacted = PrivateLinkDetector.redact(
                "https://" + HOST + "/code/session-" + "abcdef123456" + " trailing");
        assertFalse(redacted.contains("abcdef123456"));
        assertFalse(redacted.contains("session-"));
        assertTrue(redacted.endsWith(" trailing"));
    }

    /** Clean text is returned from redaction unchanged. */
    @Test(timeout = 30000)
    public void redactionLeavesCleanTextUnchanged() {
        assertEquals("plain words", PrivateLinkDetector.redact("plain words"));
    }

    /** A clean file scans clean and a file carrying a link is caught. */
    @Test(timeout = 30000)
    public void scanFilePathDetectsALink() throws Exception {
        Path clean = Files.createTempFile("private-link-clean", ".txt");
        Path leaking = Files.createTempFile("private-link-leak", ".txt");
        try {
            Files.writeString(clean, "nothing to see here\n");
            Files.writeString(leaking, "notes\nlink: " + CODE_URL + "\n");
            assertTrue(PrivateLinkDetector.scanFileContent(clean).isEmpty());
            assertTrue(PrivateLinkDetector.scanFileContent(leaking)
                    .contains("claude_code_session_path"));
        } finally {
            Files.deleteIfExists(clean);
            Files.deleteIfExists(leaking);
        }
    }

    /**
     * A link that straddles the boundary between two scan windows is caught,
     * because the tail of one window is carried into the next.
     */
    @Test(timeout = 30000)
    public void scanFilePathCatchesALinkAcrossAWindowBoundary() throws Exception {
        Path file = Files.createTempFile("private-link-window", ".txt");
        try {
            String padding = "x".repeat(PrivateLinkDetector.SCAN_WINDOW_CHARS - 10);
            Files.writeString(file, padding + " " + CODE_URL + " end\n");
            assertTrue(PrivateLinkDetector.scanFileContent(file)
                    .contains("claude_code_session_path"));
        } finally {
            Files.deleteIfExists(file);
        }
    }

    /** A file that is not valid UTF-8 is still scanned, leniently. */
    @Test(timeout = 30000)
    public void scanFilePathScansInvalidUtf8() throws Exception {
        Path file = Files.createTempFile("private-link-latin1", ".bin");
        try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            bytes.write(0xC3);
            bytes.write(0x28);
            bytes.write(("x " + CODE_URL).getBytes(StandardCharsets.US_ASCII));
            Files.write(file, bytes.toByteArray());
            assertFalse(PrivateLinkDetector.scanFileContent(file).isEmpty());
        } finally {
            Files.deleteIfExists(file);
        }
    }

    /**
     * The detector's own source and this test's source scan clean, so the
     * staged-file guard does not refuse to commit the code that implements it.
     */
    @Test(timeout = 30000)
    public void detectorSourcesDoNotTripTheContentScan() throws Exception {
        Path detector = Path.of("..", "base", "src", "main", "java", "io", "flowtree",
                "PrivateLinkDetector.java");
        Path test = Path.of("src", "test", "java", "io", "flowtree",
                "PrivateLinkDetectorTest.java");
        assertTrue(Files.isRegularFile(detector));
        assertTrue(Files.isRegularFile(test));
        assertEquals(List.of(), PrivateLinkDetector.scanFileContent(detector));
        assertEquals(List.of(), PrivateLinkDetector.scanFileContent(test));
    }

    /**
     * A bare session id must carry a digit, so an ordinary name such as
     * {@code session_identifier} — eight-plus letters with no digit — is not
     * flagged, while a real session id (which always carries digits) still is.
     */
    @Test(timeout = 30000)
    public void bareSessionIdRequiresADigit() {
        assertFalse(PrivateLinkDetector.containsPrivateLink("see session_identifier here"));
        assertFalse(PrivateLinkDetector.containsPrivateLink("the session_management module"));
        assertTrue(PrivateLinkDetector.containsPrivateLink("see " + SESSION));
    }

    /**
     * A link split by a named zero-width HTML entity is decoded and detected,
     * the same as Python's {@code html.unescape} would, so the Java proxy guard
     * is not bypassed by named-entity obfuscation.
     */
    @Test(timeout = 30000)
    public void seesThroughNamedZeroWidthEntity() {
        assertTrue(PrivateLinkDetector.containsPrivateLink(
                "https://" + HOST + "/co&ZeroWidthSpace;de/" + SESSION));
    }

    /**
     * A wide-encoded (UTF-16) file carrying an ASCII link is scanned: the NUL
     * bytes interleaved with the link's characters are dropped before matching,
     * so a merge-carried wide file (which skips the binary guardrail) cannot
     * hide a link.
     */
    @Test(timeout = 30000)
    public void scanFilePathReadsAUtf16EncodedFile() throws Exception {
        Path file = Files.createTempFile("private-link-utf16", ".txt");
        try {
            Files.write(file, ("notes: " + CODE_URL + "\n").getBytes(StandardCharsets.UTF_16));
            assertTrue(PrivateLinkDetector.scanFileContent(file)
                    .contains("claude_code_session_path"));
        } finally {
            Files.deleteIfExists(file);
        }
    }

    /** The block message states the points the owner requires. */
    @Test(timeout = 30000)
    public void blockMessageStatesTheRequiredPoints() {
        String message = PrivateLinkDetector.blockMessage().toLowerCase();
        assertTrue(message.contains("harmful"));
        assertTrue(message.contains("public repositor"));
        assertTrue(message.contains("malice"));
        assertTrue(message.contains("reported"));
        assertTrue(message.contains("remove"));
    }

    /** A recorded incident is durable, queryable, redacted, and alerts the owner. */
    @Test(timeout = 30000)
    public void incidentIsRecordedRedactedAndAlerted() throws Exception {
        Path tmp = Files.createTempFile("private-link-incident", ".jsonl");
        Files.deleteIfExists(tmp);
        String previous = System.getProperty("ar.privateLinkIncidentLog");
        AtomicReference<String> alerted = new AtomicReference<>();
        System.setProperty("ar.privateLinkIncidentLog", tmp.toString());
        PrivateLinkIncident.installAlertSink(alerted::set);
        try {
            List<String> matched = PrivateLinkDetector.scan(CODE_URL);
            new PrivateLinkIncident("controller_github_proxy", "POST /repos/o/r/pulls", matched)
                    .record();

            List<PrivateLinkIncident> recent = PrivateLinkIncident.recent(10);
            assertFalse(recent.isEmpty());
            assertEquals("controller_github_proxy", recent.get(0).route());
            assertEquals("POST /repos/o/r/pulls", recent.get(0).target());

            String stored = Files.readString(tmp);
            assertFalse("the incident log must never contain the raw link",
                    stored.contains(SESSION));
            assertTrue(alerted.get() != null && alerted.get().contains("Blocked"));
            assertFalse(alerted.get().contains(SESSION));
        } finally {
            PrivateLinkIncident.installAlertSink(null);
            if (previous == null) {
                System.clearProperty("ar.privateLinkIncidentLog");
            } else {
                System.setProperty("ar.privateLinkIncidentLog", previous);
            }
            Files.deleteIfExists(tmp);
        }
    }
}
