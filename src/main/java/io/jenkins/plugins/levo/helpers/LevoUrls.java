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

import java.net.URI;
import java.util.Locale;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;

/**
 * Derives the other Levo hosts of a region from the API base URL stored on the Levo credential.
 * Levo regions follow {@code api.<region-domain>}, {@code app.<region-domain>} and {@code satellite.<region-domain>}.
 */
public final class LevoUrls {
    public static final String DEFAULT_API_URL = "https://api.levo.ai";
    public static final String DEFAULT_APP_URL = "https://app.levo.ai";
    public static final String DEFAULT_SATELLITE_URL = "https://satellite.levo.ai";

    private LevoUrls() {
    }

    @NonNull
    public static String apiUrl(@CheckForNull String baseUrl) {
        return isBlank(baseUrl) ? DEFAULT_API_URL : stripTrailingSlash(baseUrl.trim());
    }

    /** Satellite URL for the region of {@code baseUrl}, unless an explicit override is given. */
    @NonNull
    public static String satelliteFor(@CheckForNull String baseUrl, @CheckForNull String override) {
        if (!isBlank(override)) {
            return stripTrailingSlash(override.trim());
        }
        String sibling = sibling(baseUrl, "satellite");
        return sibling != null ? sibling : DEFAULT_SATELLITE_URL;
    }

    /** Levo web app URL for the region of {@code baseUrl}. */
    @NonNull
    public static String appFor(@CheckForNull String baseUrl) {
        String sibling = sibling(baseUrl, "app");
        return sibling != null ? sibling : DEFAULT_APP_URL;
    }

    /** Link to a DAST scan in the Levo UI, or null when the scan id is unknown. */
    @CheckForNull
    public static String scanLink(@CheckForNull String baseUrl, @CheckForNull String scanId) {
        if (isBlank(scanId) || "unknown".equalsIgnoreCase(scanId.trim()) || "null".equals(scanId.trim())) {
            return null;
        }
        return appFor(baseUrl) + "/scans/dast/" + scanId.trim() + "/summary";
    }

    /** Whether the base URL follows the api.&lt;domain&gt; convention, so derived hosts can be trusted. */
    public static boolean isConventionalApiHost(@CheckForNull String baseUrl) {
        return sibling(baseUrl, "app") != null;
    }

    @CheckForNull
    private static String sibling(@CheckForNull String baseUrl, String prefix) {
        if (isBlank(baseUrl)) {
            return null;
        }
        try {
            URI uri = URI.create(baseUrl.trim());
            String host = uri.getHost();
            if (host == null || !host.toLowerCase(Locale.ROOT).startsWith("api.")) {
                return null;
            }
            String scheme = uri.getScheme() == null ? "https" : uri.getScheme();
            String port = uri.getPort() > 0 ? ":" + uri.getPort() : "";
            return scheme + "://" + prefix + "." + host.substring("api.".length()) + port;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static String stripTrailingSlash(String url) {
        String result = url;
        while (result.endsWith("/")) {
            result = result.substring(0, result.length() - 1);
        }
        return result;
    }

    public static boolean isBlank(@CheckForNull String value) {
        return value == null || value.trim().isEmpty();
    }
}
