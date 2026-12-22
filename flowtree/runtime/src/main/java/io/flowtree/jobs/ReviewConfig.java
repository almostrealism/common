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

import java.util.function.BiConsumer;

/**
 * The review phase of a {@link CodingAgentJob}: whether the second-pass {@link ReviewRule} runs and
 * how many passes it may take, and which of the reviews that ride on it are active — the
 * object-oriented design review ({@link ObjectOrientedDesignRule}) and the adversarial HPC design
 * review ({@link HpcDesignReviewRule}). Every switch is on by default, and the two design reviews
 * take effect only while review itself is enabled.
 *
 * <p>{@link CodingAgentJob} and {@link CodingAgentJobFactory} both expose this configuration by
 * delegating to an instance of this class; see {@link WireConfig} for how the two serialize it.
 * {@link #applySetting(String, String)} is the decode direction for both and assigns without
 * publishing.</p>
 *
 * @see EnforcementRunner#buildActiveRules()
 */
class ReviewConfig extends WireConfig {

    /** Wire key of the review switch. */
    private static final String REVIEW_KEY = "reviewEnabled";

    /** Wire key of the review pass cap. */
    private static final String MAX_PASSES_KEY = "maxReviewPasses";

    /** Wire key of the object-oriented design review switch. */
    private static final String OBJECT_ORIENTED_KEY = "objectOrientedReviewEnabled";

    /** Wire key of the HPC design review switch. */
    private static final String HPC_DESIGN_KEY = "hpcDesignReviewEnabled";

    /** Whether the second-pass review session runs after primary work. */
    private boolean reviewEnabled = true;

    /** Per-job cap on review passes, passed to {@link ReviewRule}. */
    private int maxReviewPasses = ReviewRule.DEFAULT_MAX_PASSES;

    /** Whether {@link ObjectOrientedDesignRule} runs while review is enabled. */
    private boolean objectOrientedReviewEnabled = true;

    /** Whether {@link HpcDesignReviewRule} runs while review is enabled. */
    private boolean hpcDesignReviewEnabled = true;

    /** Constructs a configuration whose state is not published as properties. */
    ReviewConfig() {
        this(null);
    }

    /**
     * Constructs a configuration that publishes its wire properties as they change.
     *
     * @param propertySink receives {@code (key, value)} for each wire property a mutation changed,
     *                     or {@code null} for none
     */
    ReviewConfig(BiConsumer<String, String> propertySink) {
        super(propertySink);
    }

    /**
     * Returns whether the second-pass review runs.
     *
     * @return {@code true} unless switched off
     */
    boolean isReviewEnabled() { return reviewEnabled; }

    /**
     * Sets whether the second-pass review runs.
     *
     * @param enabled {@code false} to skip the review phase, and with it the design reviews
     */
    void setReviewEnabled(boolean enabled) {
        this.reviewEnabled = enabled;
        publish(REVIEW_KEY, String.valueOf(enabled));
    }

    /**
     * Returns the per-job cap on review passes.
     *
     * @return the cap; defaults to {@link ReviewRule#DEFAULT_MAX_PASSES}
     */
    int getMaxReviewPasses() { return maxReviewPasses; }

    /**
     * Sets the per-job cap on review passes.
     *
     * @param maxReviewPasses the cap; must be positive
     * @throws IllegalArgumentException if the value is not positive
     */
    void setMaxReviewPasses(int maxReviewPasses) {
        if (maxReviewPasses <= 0) {
            throw new IllegalArgumentException("maxReviewPasses must be positive, got: " + maxReviewPasses);
        }
        this.maxReviewPasses = maxReviewPasses;
        publish(MAX_PASSES_KEY, String.valueOf(maxReviewPasses));
    }

    /**
     * Returns whether the object-oriented design review runs, while review is enabled.
     *
     * @return {@code true} unless switched off
     */
    boolean isObjectOrientedReviewEnabled() { return objectOrientedReviewEnabled; }

    /**
     * Sets whether the object-oriented design review runs, while review is enabled.
     *
     * @param enabled {@code false} to switch it off
     */
    void setObjectOrientedReviewEnabled(boolean enabled) {
        this.objectOrientedReviewEnabled = enabled;
        publish(OBJECT_ORIENTED_KEY, String.valueOf(enabled));
    }

    /**
     * Returns whether the adversarial HPC design review runs, while review is enabled.
     *
     * @return {@code true} unless switched off
     */
    boolean isHpcDesignReviewEnabled() { return hpcDesignReviewEnabled; }

    /**
     * Sets whether the adversarial HPC design review runs, while review is enabled.
     *
     * @param enabled {@code false} to switch it off
     */
    void setHpcDesignReviewEnabled(boolean enabled) {
        this.hpcDesignReviewEnabled = enabled;
        publish(HPC_DESIGN_KEY, String.valueOf(enabled));
    }

    /**
     * Copies this configuration onto {@code target}.
     *
     * @param target the configuration to populate, typically a new job's
     */
    void applyTo(ReviewConfig target) {
        target.setReviewEnabled(reviewEnabled);
        target.setMaxReviewPasses(maxReviewPasses);
        target.setObjectOrientedReviewEnabled(objectOrientedReviewEnabled);
        target.setHpcDesignReviewEnabled(hpcDesignReviewEnabled);
    }

    /**
     * Hands this configuration's wire properties to {@code sink}. Each switch is on by default and is
     * sent only when off, so a job that switched one off survives the wire instead of decoding to the
     * default; the pass cap is sent only when it differs from its default.
     *
     * @param sink receives {@code (key, value)} for each wire property
     */
    @Override
    protected void writeWireProperties(BiConsumer<String, String> sink) {
        sink.accept(REVIEW_KEY, reviewEnabled ? null : "false");
        sink.accept(MAX_PASSES_KEY, maxReviewPasses != ReviewRule.DEFAULT_MAX_PASSES
                ? String.valueOf(maxReviewPasses) : null);
        sink.accept(OBJECT_ORIENTED_KEY, objectOrientedReviewEnabled ? null : "false");
        sink.accept(HPC_DESIGN_KEY, hpcDesignReviewEnabled ? null : "false");
    }

    /**
     * Applies one wire-format key/value pair, assigning without publishing. An absent, invalid or
     * non-positive pass cap restores the default.
     *
     * @param key   the wire-format key (without the leading {@code ::})
     * @param value the raw wire value
     * @return {@code true} if {@code key} belongs to this configuration and was consumed
     */
    boolean applySetting(String key, String value) {
        switch (key) {
            case REVIEW_KEY:
                this.reviewEnabled = Boolean.parseBoolean(value);
                return true;
            case MAX_PASSES_KEY:
                this.maxReviewPasses = parsePositiveOrDefault(value, ReviewRule.DEFAULT_MAX_PASSES);
                return true;
            case OBJECT_ORIENTED_KEY:
                this.objectOrientedReviewEnabled = Boolean.parseBoolean(value);
                return true;
            case HPC_DESIGN_KEY:
                this.hpcDesignReviewEnabled = Boolean.parseBoolean(value);
                return true;
            default:
                return false;
        }
    }
}
