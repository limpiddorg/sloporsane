FROM ubuntu:24.04 AS build

RUN apt-get update && apt-get install -y --no-install-recommends \
    ca-certificates cmake g++-14 libcurl4-openssl-dev libpsl-dev libssl-dev libxml2-dev ninja-build \
    && rm -rf /var/lib/apt/lists/*

WORKDIR /src
COPY CMakeLists.txt ./
COPY src/ src/
RUN cmake -S . -B build-ai -G Ninja -DCMAKE_C_COMPILER=gcc-14 -DCMAKE_CXX_COMPILER=g++-14 \
    -DCMAKE_BUILD_TYPE=Release -DSOS_BUILD_TEXTUAL=OFF -DBUILD_TESTING=OFF \
    && cmake --build build-ai --target sosd --parallel 2

FROM ubuntu:24.04

RUN apt-get update && apt-get install -y --no-install-recommends \
    bash ca-certificates git libcurl4t64 libssl3t64 libstdc++6 libxml2 openssl ripgrep \
    && rm -rf /var/lib/apt/lists/* \
    && useradd --uid 10001 --user-group --create-home sos \
    && install -d -m 0700 -o sos -g sos /home/sos/.local /home/sos/.local/share /home/sos/.local/share/sos

COPY --from=build /src/build-ai/bin/sosd /usr/local/bin/sosd
COPY --from=build /src/build-ai/tree-sitter-notices.txt /usr/share/doc/sos/
ENV HOME=/home/sos
USER sos
WORKDIR /home/sos
ENTRYPOINT ["/usr/local/bin/sosd"]
CMD ["--remote-port", "8765"]
