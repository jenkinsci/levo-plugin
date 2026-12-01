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

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;

import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.console.LineTransformationOutputStream;

/**
 * Replaces secret values with {@code ****} in process output before it reaches the build log, line by line.
 * A container may echo a secret it received through its environment (a debug log, an error message quoting a
 * header); argument masking does not cover that.
 *
 * <p>Call {@link #flushLine()} once the process has finished so a last line without a newline is written too.
 * {@link #close()} also closes the delegate, so do not close a stream that wraps the build log.
 */
public final class SecretMaskingOutputStream extends LineTransformationOutputStream.Delegating {
    public static final String MASK = "****";
    /** Shorter values are not masked: replacing every "1" or "ab" would make the log unreadable. */
    static final int MIN_LENGTH = 3;

    private final List<String> secrets;

    public SecretMaskingOutputStream(@NonNull OutputStream out, @NonNull Collection<String> secretValues) {
        super(out);
        List<String> list = new ArrayList<>();
        for (String v : secretValues) {
            if (v != null && v.trim().length() >= MIN_LENGTH && !list.contains(v)) {
                list.add(v);
            }
        }
        // Longest first, so a secret that contains another one is replaced as a whole.
        list.sort(Comparator.comparingInt(String::length).reversed());
        this.secrets = list;
    }

    @Override
    protected void eol(byte[] b, int len) throws IOException {
        if (secrets.isEmpty()) {
            out.write(b, 0, len);
            return;
        }
        String line = new String(b, 0, len, StandardCharsets.UTF_8);
        String masked = mask(line);
        if (masked.equals(line)) {
            out.write(b, 0, len);
        } else {
            out.write(masked.getBytes(StandardCharsets.UTF_8));
        }
    }

    @NonNull
    String mask(@NonNull String line) {
        String r = line;
        for (String s : secrets) {
            r = r.replace(s, MASK);
        }
        return r;
    }

    /** Writes a pending partial line (masked) and flushes, without closing the delegate. */
    public void flushLine() throws IOException {
        forceEol();
        out.flush();
    }
}
