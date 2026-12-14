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

package io.flowtree.jobs;

import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

import static org.junit.Assert.assertEquals;

/**
 * Pins the wire-value parsing {@link WireConfig} offers its subclasses: which
 * values are accepted and which fall back to the caller's default.
 */
public class WireConfigTest extends TestSuiteBase {

    /** A positive value is accepted; zero, negatives, junk and absence fall back. */
    @Test(timeout = 10000)
    public void parsePositiveOrDefault() {
        assertEquals(1, WireConfig.parsePositiveOrDefault("1", 9));
        assertEquals(42, WireConfig.parsePositiveOrDefault("42", 9));
        assertEquals(9, WireConfig.parsePositiveOrDefault("0", 9));
        assertEquals(9, WireConfig.parsePositiveOrDefault("-3", 9));
        assertEquals(9, WireConfig.parsePositiveOrDefault("3.5", 9));
        assertEquals(9, WireConfig.parsePositiveOrDefault("", 9));
        assertEquals(9, WireConfig.parsePositiveOrDefault(null, 9));
    }

    /** The minimum itself is accepted, one below it is not. */
    @Test(timeout = 10000)
    public void parseAtLeastOrDefaultBoundary() {
        assertEquals(0, WireConfig.parseAtLeastOrDefault("0", 0, 5));
        assertEquals(5, WireConfig.parseAtLeastOrDefault("-1", 0, 5));
        assertEquals(10, WireConfig.parseAtLeastOrDefault("10", 10, 5));
        assertEquals(5, WireConfig.parseAtLeastOrDefault("9", 10, 5));
        assertEquals(5, WireConfig.parseAtLeastOrDefault("99999999999", 0, 5));
        assertEquals(5, WireConfig.parseAtLeastOrDefault(" 3", 0, 5));
    }
}
