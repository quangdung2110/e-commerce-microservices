FROM golang:1.26.11-bookworm AS build
ADD --checksum=sha256:29db22500374169a43951c7cef09daf19e7291ea5ba00ac10f321371b0a35b32 https://codeload.github.com/minio/mc/tar.gz/refs/tags/RELEASE.2025-08-13T08-35-41Z /tmp/mc.tar.gz
RUN mkdir /src && tar -xzf /tmp/mc.tar.gz -C /src --strip-components=1
WORKDIR /src
RUN --mount=type=cache,target=/go/pkg/mod --mount=type=cache,target=/root/.cache/go-build \
    go get github.com/klauspost/compress@v1.18.7 github.com/tidwall/gjson@v1.19.0 \
        golang.org/x/crypto@v0.58.0 golang.org/x/net@v0.62.0 golang.org/x/text@v0.43.0 \
    && CGO_ENABLED=0 go build -mod=mod -trimpath -o /out/mc .

FROM alpine:3.23
COPY --from=build /out/mc /usr/bin/mc
COPY --from=build /src/LICENSE /licenses/
ENTRYPOINT ["/usr/bin/mc"]
