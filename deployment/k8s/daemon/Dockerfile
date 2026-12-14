FROM ubuntu:24.04 AS build
RUN apt-get update && apt-get install -y --no-install-recommends \
    ca-certificates cmake g++-14 libcurl4-openssl-dev libpsl-dev libssl-dev libxml2-dev ninja-build \
    && rm -rf /var/lib/apt/lists/*
WORKDIR /src
COPY CMakeLists.txt ./
COPY cmake/boost.cmake cmake/boost.cmake
COPY src/ src/
RUN cmake -S . -B build-ai -G Ninja -DCMAKE_C_COMPILER=gcc-14 -DCMAKE_CXX_COMPILER=g++-14 \
    -DCMAKE_BUILD_TYPE=Release -DSOS_BUILD_TEXTUAL=OFF -DBUILD_TESTING=OFF \
    && cmake --build build-ai --target sosd --parallel 2

FROM ubuntu:24.04
RUN apt-get update && apt-get install -y --no-install-recommends \
    bash ca-certificates git libcurl4t64 libssl3t64 libstdc++6 libxml2 python3-venv ripgrep \
    && rm -rf /var/lib/apt/lists/* \
    && useradd --uid 10001 --user-group --home-dir /data/home sos
COPY --from=build /src/build-ai/bin/sosd /usr/local/bin/sosd
COPY --from=build /src/build-ai/_deps/whisper-src/LICENSE /usr/local/share/licenses/whisper.cpp/LICENSE
COPY deployment/k8s/daemon/launch.py /usr/local/lib/sos/launch.py
ENV HOME=/data/home TMPDIR=/tmp PYTHONUNBUFFERED=1 PYTHONDONTWRITEBYTECODE=1
ENV PATH="${PATH}:${HOME}/.local/bin"
USER 10001:10001
ENTRYPOINT ["python3", "/usr/local/lib/sos/launch.py"]
