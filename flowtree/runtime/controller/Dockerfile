# JDK_MAJOR is the single source of truth for the Java major version in this
# image, mirroring the ARG JDK_MAJOR in the CI runner image (tools/ci/docker) and
# the agent image, so a JDK upgrade is this one build arg plus a rebuild. It is
# declared before FROM because it is used in the base-image reference.
ARG JDK_MAJOR=17
FROM eclipse-temurin:${JDK_MAJOR}-jre-jammy

WORKDIR /app

RUN apt-get update && apt-get install -y --no-install-recommends curl \
    && rm -rf /var/lib/apt/lists/*

# Copy pre-built JARs from host build
# Requires: mvn package -pl flowtree/runtime -am -DskipTests
#           mvn dependency:copy-dependencies -pl flowtree/runtime -DoutputDirectory=flowtree/runtime/target/dependency
COPY flowtree/runtime/target/ar-flowtree-runtime-*.jar /app/lib/
COPY flowtree/runtime/target/dependency/*.jar /app/lib/

# Bundle MCP tool source files that the controller distributes to agent
# containers via the pushed-tools mechanism. Currently this is just
# ar-secrets — a small stdio MCP server that ClaudeCodeJob downloads into
# each agent's filesystem so workspace-secret rendering happens in the
# agent's namespace rather than ar-manager's.
#
# IMPORTANT: FlowTreeController.registerPushedTools resolves the source
# via configDir → FLOWTREE_APP_DIR (defaults to /app). With WORKDIR /app
# above, the file MUST land at /app/tools/mcp/secrets/server.py.  If you
# move it, FlowTreeController refuses to start (by design — silent
# misconfiguration here used to produce empty pushed-tool configs and
# agents that could not access workspace secrets at all).
COPY tools/mcp/secrets/ /app/tools/mcp/secrets/

# Bundle CI's agent-prompt templates and builders. The `/flowtree review`
# Slack command (and any other StandardJob) renders its prompt by running the
# same builder CI runs, so the templates stay the single source of truth.
# CiPromptScript.defaultDirectory finds them at /app/tools/ci/prompts.
COPY tools/ci/prompts/ /app/tools/ci/prompts/

# Working directory for config files (workstreams.yaml, notification tokens, etc.)
# Mount /Users/Shared/flowtree/controller here at runtime
WORKDIR /config

# HTTP API port
EXPOSE 7780
# FlowTree agent connection port
EXPOSE 7766

HEALTHCHECK --interval=30s --timeout=5s --start-period=30s --retries=3 \
    CMD curl -sf http://localhost:7780/api/health || exit 1

ENTRYPOINT ["java", "--enable-native-access=ALL-UNNAMED", "-cp", "/app/lib/*", "io.flowtree.controller.FlowTreeController", \
    "--config", "/config/workstreams.yaml"]
