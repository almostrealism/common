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

import io.flowtree.git.GitOperations;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.function.Consumer;

/**
 * Enforcement rule that prevents {@code <dependency>} changes in Maven
 * {@code pom.xml} files. Active when {@link CodingAgentJob#isEnforceMavenDependencies()}
 * is {@code true}.
 *
 * <p>Only {@code <dependency>} element additions, removals, or modifications
 * are flagged. Changes to other {@code pom.xml} content (plugin configuration,
 * properties, etc.) are not affected.</p>
 *
 * <p>A job whose target branch is a build-structure branch
 * ({@link FileStagingConfig#isStructureBranch(String)}) is never in violation:
 * changing the dependency structure is the declared subject of that branch.</p>
 *
 * @author Michael Murray
 * @see MavenDependencyProtectionRule#buildCorrectionPromptText(String)
 * @see EnforcementRule
 */
class MavenDependencyProtectionRule implements EnforcementRule {

    @Override
    public String getName() { return "no-maven-dependency-changes"; }

    @Override
    public boolean isViolated(CodingAgentJob job) {
        if (FileStagingConfig.isStructureBranch(job.getTargetBranch())) {
            return false;
        }
        String baseBranch = normalizeBaseBranch(job.getBaseBranch());
        return hasDependencyDiff(job.getWorkingDirectory(), baseBranch, job::warn);
    }

    /**
     * Returns {@code true} when {@code git diff} of {@code origin/<baseBranch>}
     * against the working directory shows any {@code <dependency>} additions,
     * removals, or modifications across any {@code pom.xml} file.
     *
     * <p>Failures (non-zero exit, IO errors) are reported via {@code warn} and
     * treated as violations so the rule fails closed.</p>
     *
     * @param workDir    the working directory; {@code null} uses the JVM cwd
     * @param baseBranch the base branch to diff against
     * @param warn       sink for warning lines
     * @return {@code true} when a dependency change is detected (or the diff failed)
     */
    static boolean hasDependencyDiff(String workDir, String baseBranch, Consumer<String> warn) {
        try {
            // Large unified context: ensures opening <dependency> tags appear in
            // the hunk even when the change is deep inside a long block.
            ProcessBuilder pb = new ProcessBuilder(
                    GitOperations.resolveGitCommand(),
                    "diff", "--unified=50", "origin/" + baseBranch, "--", "**/pom.xml", "pom.xml");
            if (workDir != null) pb.directory(new File(workDir));
            pb.redirectErrorStream(true);
            GitOperations.augmentPath(pb);
            Process p = pb.start();
            String diff = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            int exitCode = p.waitFor();
            if (exitCode != 0) {
                warn.accept("Maven dependency check: git diff exited with code "
                        + exitCode + " — treating as violation (fail closed)");
                return true;
            }
            boolean inDependencyBlock = false;
            for (String line : diff.split("\n")) {
                if (line.startsWith("+++") || line.startsWith("---") || line.startsWith("@@")) continue;
                String content = line.length() > 0 ? line.substring(1).trim() : "";
                boolean opensBlock = content.contains("<dependency>") || content.contains("<dependency ");
                boolean closesBlock = content.contains("</dependency>");
                if (opensBlock) inDependencyBlock = true;
                if ((line.startsWith("+") || line.startsWith("-")) && (inDependencyBlock || opensBlock)) {
                    return true;
                }
                if (closesBlock) inDependencyBlock = false;
            }
        } catch (IOException e) {
            warn.accept("Maven dependency check: failed to diff pom.xml files: " + e.getMessage());
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            warn.accept("Maven dependency check: failed to diff pom.xml files: " + e.getMessage());
            return true;
        }
        return false;
    }

    @Override
    public String buildCorrectionPrompt(CodingAgentJob job) {
        return buildCorrectionPromptText(normalizeBaseBranch(job.getBaseBranch()));
    }

    /**
     * Normalizes the configured base branch name.
     *
     * @param baseBranch the configured base branch, possibly {@code null} or blank
     * @return the trimmed branch name, or {@code "master"} when blank
     */
    static String normalizeBaseBranch(String baseBranch) {
        if (baseBranch == null) {
            return "master";
        }

        String normalized = baseBranch.trim();
        return normalized.isEmpty() ? "master" : normalized;
    }

    /**
     * Builds the correction prompt for Maven dependency violations.
     *
     * @param baseBranch the base branch to diff against (e.g. {@code "master"})
     * @return the full prompt string
     */
    static String buildCorrectionPromptText(String baseBranch) {
        StringBuilder sb = new StringBuilder();
        sb.append("MAVEN DEPENDENCY PROTECTION RULE VIOLATION\n\n");
        sb.append("Your changes to one or more pom.xml files add, remove, or modify ");
        sb.append("<dependency> entries. Maven module dependencies are externally ");
        sb.append("controlled and MUST NOT be modified by agents on this branch; ");
        sb.append("they change only on a branch named structure/..., chosen before ");
        sb.append("the work starts.\n\n");
        sb.append("MANDATORY ACTION: Revert all <dependency> changes in any pom.xml files.\n\n");
        sb.append("Steps to identify and fix the violation:\n");
        sb.append("1. Run: git diff origin/").append(baseBranch)
          .append(" -- '**/pom.xml' 'pom.xml'\n");
        sb.append("   to see exactly what <dependency> lines you added or removed.\n");
        sb.append("2. Use the Edit tool to surgically remove any added <dependency> ");
        sb.append("blocks and restore any removed ones.\n\n");
        sb.append("IMPORTANT — do NOT use git restore, git checkout --, or git reset ");
        sb.append("to revert pom.xml files. Those commands discard ALL your changes ");
        sb.append("to the file, not just the dependency modifications. Use the Edit ");
        sb.append("tool to remove only the <dependency> changes.\n\n");
        sb.append("You MAY keep all non-dependency changes to pom.xml files ");
        sb.append("(plugin configuration, properties, build settings, etc.). ");
        sb.append("Only <dependency> additions, removals, and modifications must be undone.\n\n");
        sb.append("EXPLAIN THE UNDERLYING NEED\n");
        sb.append("After reverting the <dependency> changes, include in your completion ");
        sb.append("notes:\n");
        sb.append("  (a) What goal drove the dependency change — what code consolidation, ");
        sb.append("import, or new feature required the new dependency?\n");
        sb.append("  (b) Whether the same goal can be expressed without adding the ");
        sb.append("dependency. If an alternative exists (e.g., the needed type is already ");
        sb.append("reachable through a transitive dependency or a different abstraction), ");
        sb.append("describe it briefly.\n");
        sb.append("  (c) If no dependency-free path is apparent, say so explicitly. This ");
        sb.append("flags the area for human review rather than silently discarding the ");
        sb.append("underlying design need in the commit history.");
        return sb.toString();
    }
}
