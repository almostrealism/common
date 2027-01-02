# FlowTree agent worker — the image a host Server's docker/colima Node starts
# once per job. Its entrypoint runs one JobWorker, which reads the
# encoded job from standard input, runs it (Claude Code CLI and the rest of
# the development environment below), reports the result and exits. It never
# runs a FlowTree Server.
#
# Pre-build (from repo root):
#   mvn package -pl flowtree/runtime -am -DskipTests
#   mvn dependency:copy-dependencies -pl flowtree/runtime -DoutputDirectory=flowtree/runtime/target/dependency
#
# The image provides the same development environment as the project's
# development tools image
# plus pre-built FlowTree JARs and the worker entrypoint.

# JDK_MAJOR is the single source of truth for the Java major version in this
# image, mirroring the ARG JDK_MAJOR in the CI runner image (tools/ci/docker).
# It drives both the base runtime and the Maven stage below, so a JDK upgrade is
# this one build arg plus a rebuild. It is declared before the first FROM
# because only a global ARG can be used in a FROM line.
#
# The Maven image is named as its own stage because COPY --from does not expand
# variables: the build fails with "variable expansion is not supported for
# --from". A FROM line does expand them, so the stage carries the variable and
# the COPY below refers to the stage by name.
#
# The base images name their registry because podman, unlike docker, does not
# assume one for a short name.
ARG JDK_MAJOR=17
FROM docker.io/library/maven:3-eclipse-temurin-${JDK_MAJOR} AS maven

FROM docker.io/library/eclipse-temurin:${JDK_MAJOR}-jdk-jammy

ENV DEBIAN_FRONTEND=noninteractive

# ── System dependencies (matches the development tools image) ────────────────────
RUN apt-get update && apt-get install -y --no-install-recommends \
        # Build tools
        build-essential gcc g++ make cmake \
        # Python
        python3 python3-pip python3-venv \
        # Version control
        git openssh-client \
        # Utilities
        curl wget unzip vim nano tmux \
        # OpenCL (GPU acceleration)
        ocl-icd-opencl-dev opencl-headers clinfo \
        # AMD's OpenCL runtime fails to load without it
        libatomic1 \
        ca-certificates gnupg lsb-release \
        # Playwright browser dependencies
        libnss3 libnspr4 libatk1.0-0 libatk-bridge2.0-0 \
        libcups2 libdrm2 libdbus-1-3 libxkbcommon0 \
        libxcomposite1 libxdamage1 libxfixes3 libxrandr2 \
        libgbm1 libasound2 libpango-1.0-0 libcairo2 \
        libpangocairo-1.0-0 libatspi2.0-0 libx11-6 \
        libx11-xcb1 libxcb1 libxext6 libxcursor1 libxi6 \
        libxtst6 libglib2.0-0 libgtk-3-0 libgdk-pixbuf2.0-0 \
        libxshmfence1 libglu1-mesa libenchant-2-2 \
        libsecret-1-0 libhyphen0 libmanette-0.2-0 libflite1 \
        libgstreamer1.0-0 libgstreamer-plugins-base1.0-0 \
        libgstreamer-plugins-bad1.0-0 gstreamer1.0-libav \
        # Firefox-specific dependencies (Chromium has ARM64/macOS-host
        # Docker compatibility issues, so Firefox is the default browser).
        libdbus-glib-1-2 libxt6 \
    && rm -rf /var/lib/apt/lists/*

# ── OpenCL drivers ──────────────────────────────────────────────────
# The image ships no GPU driver: a driver has to match the host's kernel, so
# it comes from the host when a Node is given a device. These entries name it.
# AMD's library is named by its absolute path under the read-only /opt/rocm
# mount (nodes.<i>.mounts), for the reasons in tools/ci/rocm/README.md;
# NVIDIA's is put on the library path by the Container Device Interface. The
# loader skips an entry whose library is absent.
RUN mkdir -p /etc/OpenCL/vendors \
    && echo /opt/rocm/lib/opencl/libamdocl64.so > /etc/OpenCL/vendors/amdocl64.icd \
    && echo libnvidia-opencl.so.1 > /etc/OpenCL/vendors/nvidia.icd
ENV LD_LIBRARY_PATH="/opt/rocm/lib:/opt/rocm/lib/opencl"

# ── Maven ───────────────────────────────────────────────────────────
# Taken from the official Maven 3 image, not apt: jammy's apt package is
# Maven 3.6, which ignores MAVEN_ARGS and the split local repository that
# MavenInstallSpace uses to give each job its own space for installed
# artifacts. On 3.6 every job would again resolve whatever another branch's
# job installed last.
#
# Only Maven's own files are copied out of the maven stage declared at the top;
# nothing else from it enters the final image, and Maven runs on the base
# image's JDK. That stage's suffix moves with JDK_MAJOR purely for consistency,
# so the Dockerfile does not read as pinning two majors.
COPY --from=maven /usr/share/maven /usr/share/maven
RUN ln -s /usr/share/maven/bin/mvn /usr/bin/mvn

# ── Node.js 20 ─────────────────────────────────────────────────────
RUN curl -fsSL https://deb.nodesource.com/setup_20.x | bash - \
    && apt-get install -y --no-install-recommends nodejs \
    && rm -rf /var/lib/apt/lists/*

# ── Python MCP dependencies ─────────────────────────────────────────
COPY tools/mcp/requirements.txt /tmp/mcp-requirements.txt
RUN pip3 install --no-cache-dir -r /tmp/mcp-requirements.txt \
    && rm /tmp/mcp-requirements.txt

# ── Workspace (created as root before user switch) ──────────────────
RUN mkdir -p /workspace/project

# ── Non-root user ───────────────────────────────────────────────────
# The ids are fixed because a podman Node maps the host Server's account to
# them (PodmanCliContainerLauncher.WORKER_ID).
RUN groupadd -g 1000 agent \
    && useradd -m -u 1000 -g 1000 -s /bin/bash agent \
    && mkdir -p /home/agent/.claude /home/agent/.npm-global \
              /home/agent/.m2 /home/agent/.config/claude \
    && chown -R agent:agent /home/agent \
    && chown -R agent:agent /workspace \
    && usermod -aG sudo agent \
    && echo "agent ALL=(ALL) NOPASSWD:ALL" >> /etc/sudoers

USER agent
WORKDIR /home/agent

# ── npm global prefix (no root needed) ──────────────────────────────
RUN npm config set prefix /home/agent/.npm-global
ENV PATH="/home/agent/.npm-global/bin:${PATH}"

# ── Claude Code CLI ─────────────────────────────────────────────────
RUN npm install -g @anthropic-ai/claude-code

# ── opencode CLI ────────────────────────────────────────────────────
# Used by the OpencodeRunner (flowtree/agents) when a job phase routes to
# the "opencode" runner. The CLI itself is provider-agnostic; the local
# inference server lives outside the container and is reached via
# OPENCODE_PROVIDER_URL (default: http://localhost:8084/v1, the llama.cpp
# llama-server launched by tools/bin/llama.sh).
RUN npm install -g opencode-ai

# ── Playwright MCP + Firefox browser ────────────────────────────────
# Pre-install @playwright/mcp globally and download the Firefox browser
# binary into /home/agent/.cache/ms-playwright/ so agents can drive a
# headless browser without a cold `playwright install` on every run.
# Firefox (not Chromium) because Chromium has known compatibility
# issues on ARM64 Linux containers running on macOS hosts.
RUN npm install -g @playwright/mcp@latest \
    && npx --yes playwright@latest install firefox

# ── Shell environment ──────────────────────────────────────────────
RUN echo 'export PS1="\u@\h:\w$ "' >> ~/.bashrc && \
    echo 'alias ll="ls -alh"' >> ~/.bashrc && \
    echo 'alias pip=pip3' >> ~/.bashrc && \
    echo 'alias python=python3' >> ~/.bashrc && \
    echo 'export EDITOR=vim' >> ~/.bashrc && \
    echo 'export PATH="$HOME/.npm-global/bin:$PATH"' >> ~/.bashrc

# ── tmux config ────────────────────────────────────────────────────
RUN echo 'set -g mouse on' >> ~/.tmux.conf && \
    echo 'set -g history-limit 10000' >> ~/.tmux.conf && \
    echo 'set -g base-index 1' >> ~/.tmux.conf && \
    echo 'set -g default-terminal "screen-256color"' >> ~/.tmux.conf

# ── FlowTree JARs (pre-built on host) ──────────────────────────────
COPY --chown=agent:agent flowtree/runtime/target/ar-flowtree-runtime-*.jar /app/lib/
COPY --chown=agent:agent flowtree/runtime/target/dependency/*.jar  /app/lib/

# ── Entrypoint ──────────────────────────────────────────────────────
COPY --chown=agent:agent flowtree/runtime/agent/entrypoint.sh /app/entrypoint.sh
RUN chmod +x /app/entrypoint.sh

# Intentionally NO `VOLUME /workspace/project` — declaring a VOLUME
# would force Docker to create an anonymous volume at that path on
# every run, tripping the writable-volume guard in entrypoint.sh.
# Each container uses /workspace/project on its private overlay
# filesystem. See FLOWTREE_COLLISIONS.md.

ENTRYPOINT ["/app/entrypoint.sh"]
