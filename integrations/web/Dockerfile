FROM node:24-bookworm-slim AS frontend
RUN apt-get update && apt-get install -y --no-install-recommends python3 \
    && rm -rf /var/lib/apt/lists/*
WORKDIR /src
COPY integrations/web/frontend/package*.json integrations/web/frontend/tasks.mjs integrations/web/frontend/
RUN node integrations/web/frontend/tasks.mjs install
COPY integrations/web/frontend/ integrations/web/frontend/
COPY integrations/web/src/sos_web/design_tokens.py integrations/web/src/sos_web/design_tokens.py
COPY integrations/tui/src/sos_tui/visual_tokens.py integrations/tui/src/sos_tui/visual_tokens.py
ARG SOS_VERSION=dev
ENV SOS_VERSION=${SOS_VERSION}
RUN node integrations/web/frontend/tasks.mjs build

FROM debian:bookworm-slim AS native
RUN apt-get update && apt-get install -y --no-install-recommends \
    ca-certificates cmake g++ libssl-dev ninja-build \
    && rm -rf /var/lib/apt/lists/*
WORKDIR /src
COPY CMakeLists.txt ./
COPY cmake/boost.cmake cmake/boost.cmake
COPY src/web/ src/web/
COPY src/agent-runtime/common/path_resolution.* src/agent-runtime/common/
ARG BUILD_JOBS=2
RUN cmake -S . -B build-ai -G Ninja -DSOS_WEB_ONLY=ON -DCMAKE_BUILD_TYPE=Release \
    && cmake --build build-ai --target sos-web-native --parallel "$BUILD_JOBS" \
    && strip build-ai/bin/sos-web-native

FROM debian:bookworm-slim
RUN apt-get update && apt-get install -y --no-install-recommends ca-certificates libssl3 libstdc++6 \
    && rm -rf /var/lib/apt/lists/*
COPY --from=native /src/build-ai/bin/sos-web-native /usr/local/bin/sos-web-native
COPY --from=frontend /src/build-ai/web-dist/ /app/assets/
USER 65532:65532
EXPOSE 8000
ENTRYPOINT ["/usr/local/bin/sos-web-native"]
CMD ["serve", "--config", "/run/sos-web/config.json"]
