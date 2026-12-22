/*
 * Copyright 2026 Michael Murray
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package io.flowtree.api;

import fi.iki.elonen.NanoHTTPD;
import fi.iki.elonen.NanoHTTPD.Response;
import io.flowtree.JsonFieldExtractor;

/**
 * JSON fragments and responses shared by every handler in this package, so
 * the JSON shape produced by one endpoint is identical to the next.
 */
final class JsonResponses {

    /** Not instantiable; every member is static. */
    private JsonResponses() {
    }

    /**
     * Builds the {@code 500} response returned when an operation mutated
     * workstream config in memory but the YAML write failed. Centralised so
     * endpoints can report a non-durable write identically — never as success —
     * honouring the rule that an operation should not confirm completion
     * before the workstreams file is written.
     *
     * @param operation a short label for the attempted operation (e.g. {@code "Archive"})
     * @return an {@code ok:false} 500 response describing the failed persist
     */
    static Response persistFailureResponse(String operation) {
        return NanoHTTPD.newFixedLengthResponse(Response.Status.INTERNAL_ERROR,
                "application/json",
                "{\"ok\":false,\"error\":" + escapeJsonValue(operation
                    + " applied in memory but the workstreams config could not be written to"
                    + " disk; the change is not durable and would be lost on restart. Retry.")
                + "}");
    }

    /**
     * Escapes a string as a JSON string value (with surrounding quotes). The
     * escaping itself is {@link JsonFieldExtractor#escapeJson(String)}.
     *
     * @param s the string to escape
     * @return the JSON-escaped quoted string
     */
    static String escapeJsonValue(String s) {
        return "\"" + JsonFieldExtractor.escapeJson(s) + "\"";
    }
}
