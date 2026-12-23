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

import fi.iki.elonen.NanoHTTPD.IHTTPSession;
import io.flowtree.github.GitHubProxyHandler;

/**
 * A {@link GitHubProxyHandler.BodyReader} that answers every read with the same body, so a test
 * drives a handler without a live HTTP session.
 */
class FixedBodyReader implements GitHubProxyHandler.BodyReader {

    /** The body every read returns; may be {@code null}. */
    private final String body;

    /**
     * Creates a reader that returns {@code body}.
     *
     * @param body the request body every read returns, or {@code null} for none
     */
    FixedBodyReader(String body) {
        this.body = body;
    }

    /**
     * Returns the fixed body, whatever the session.
     *
     * @param session the session, which is not consulted
     * @return the fixed body
     */
    @Override
    public String read(IHTTPSession session) {
        return body;
    }
}
