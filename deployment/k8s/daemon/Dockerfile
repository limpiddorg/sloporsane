FROM ubuntu:24.04 AS build
RUN apt-get update && apt-get install -y --no-install-recommends \
    ca-certificates cmake g++-14 libcurl4-openssl-dev libpsl-dev libssl-dev libxml2-dev ninja-build \
    pkg-config libpng-dev libxcb-xtest0-dev libxcb-xfixes0-dev libxkbcommon-dev \
    && rm -rf /var/lib/apt/lists/*
WORKDIR /src
COPY CMakeLists.txt ./
COPY cmake/boost.cmake cmake/boost.cmake
COPY src/agent-runtime/ src/agent-runtime/
COPY src/daemon/ src/daemon/
COPY src/desktop-mcp/ src/desktop-mcp/
ARG BUILD_JOBS=2
RUN cmake -S . -B build-ai -G Ninja -DCMAKE_C_COMPILER=gcc-14 -DCMAKE_CXX_COMPILER=g++-14 \
    -DCMAKE_BUILD_TYPE=Release -DSOS_BUILD_TEXTUAL=OFF -DSOS_BUILD_DESKTOP_MCP=ON -DBUILD_TESTING=OFF \
    && cmake --build build-ai --target sosd --parallel "$BUILD_JOBS"

# Release builds export this stage early and supply it as a named build context.
FROM scratch AS daemon-binary
COPY --from=build /src/build-ai/bin/sosd /src/build-ai/bin/sos-desktop-mcp /src/build-ai/bin/sos-desktop.sh /
COPY --from=build /src/build-ai/tree-sitter-notices.txt /

FROM ubuntu:24.04
RUN apt-get update && apt-get install -y --no-install-recommends \
    openssh-client python3 \
    && rm -rf /var/lib/apt/lists/* \
    && useradd --uid 10001 --user-group --home-dir /data/home sos
COPY --from=daemon-binary --chmod=755 /sosd /sos-desktop-mcp /sos-desktop.sh /usr/local/bin/
COPY --from=daemon-binary /tree-sitter-notices.txt /usr/share/doc/sos/
COPY deployment/k8s/daemon/bridge.py deployment/k8s/daemon/launch.py /usr/local/lib/sos/
ENV HOME=/data/home TMPDIR=/tmp PYTHONUNBUFFERED=1 PYTHONDONTWRITEBYTECODE=1
ENV PATH="${PATH}:${HOME}/.local/bin"
USER 10001:10001
ENTRYPOINT ["python3", "/usr/local/lib/sos/bridge.py"]
