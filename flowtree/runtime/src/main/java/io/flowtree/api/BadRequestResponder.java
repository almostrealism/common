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

package io.flowtree.api;

import fi.iki.elonen.NanoHTTPD;
import fi.iki.elonen.NanoHTTPD.Response;
import io.flowtree.JsonFieldExtractor;
import io.flowtree.github.GitHubProxyHandler;

/**
 * Builds the response every FlowTree API handler returns for a request it rejects:
 * HTTP {@code 400} with an {@code application/json} body of the form
 * {@code {"ok":false,"error":"<message>"}}, the message JSON-escaped.
 *
 * <p>It is the {@link GitHubProxyHandler.ErrorResponder} the API endpoint hands to
 * its handlers, in the same way {@link RequestBodyReader} is the
 * {@link GitHubProxyHandler.BodyReader} it hands to them, so a handler takes the
 * object that builds its rejections rather than a callback into the endpoint.</p>
 *
 * @see FlowTreeApiEndpoint
 */
public class BadRequestResponder implements GitHubProxyHandler.ErrorResponder {

    /**
     * Builds the {@code 400} rejection carrying the given message.
     *
     * @param message the human-readable reason the request was rejected
     * @return the {@code ok:false} response
     */
    @Override
    public Response respond(String message) {
        return error(Response.Status.BAD_REQUEST, message);
    }

    /**
     * Builds the same {@code {"ok":false,"error":"<message>"}} answer at another
     * status, for a handler that ends a request with something other than a
     * {@code 400} (a {@code 404}, or a {@code 503} when a dependency could not
     * be reached), so every such answer is rendered here.
     *
     * @param status  the HTTP status
     * @param message the human-readable reason the request was not served
     * @return the {@code ok:false} response
     */
    public static Response error(Response.Status status, String message) {
        return NanoHTTPD.newFixedLengthResponse(status, "application/json",
                "{\"ok\":false,\"error\":\"" + JsonFieldExtractor.escapeJson(message) + "\"}");
    }
}
