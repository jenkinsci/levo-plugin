package io.jenkins.plugins.levo.helpers;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

import org.junit.jupiter.api.Test;

class SecretMaskingOutputStreamTest {

    private static String run(String input, String... secrets) throws Exception {
        ByteArrayOutputStream sink = new ByteArrayOutputStream();
        SecretMaskingOutputStream m = new SecretMaskingOutputStream(sink, Arrays.asList(secrets));
        m.write(input.getBytes(StandardCharsets.UTF_8));
        m.flushLine();
        return sink.toString(StandardCharsets.UTF_8);
    }

    @Test
    void masksEveryOccurrenceAcrossLinesAndThePartialLastLine() throws Exception {
        assertEquals("a **** b ****\nc ****\nend ****",
                run("a s3cret b s3cret\nc s3cret\nend s3cret", "s3cret"));
    }

    @Test
    void longestSecretFirstAndShortValuesIgnored() throws Exception {
        assertEquals("x **** y\n", run("x abcdef y\n", "abc", "abcdef"));
        assertEquals("id 1 ok\n", run("id 1 ok\n", "1", "", null));
    }
}
