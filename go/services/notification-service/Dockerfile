# syntax=docker/dockerfile:1

FROM golang:1.26.11-alpine AS builder

WORKDIR /app

RUN apk add --no-cache ca-certificates

COPY observability /observability
COPY services/notification-service/go.mod services/notification-service/go.sum ./
RUN go mod download

COPY services/notification-service/ .

# One binary, many roles (docs/notification/13-development.md §1). Templates
# and the catalog are embedded, so the image carries no template files.
RUN --mount=type=cache,target=/root/.cache/go-build CGO_ENABLED=0 GOOS=linux go build -p 2 -trimpath -ldflags '-w -s' -o notification-service ./cmd/server \
 && CGO_ENABLED=0 GOOS=linux go build -p 2 -trimpath -ldflags '-w -s' -o notifctl ./cmd/notifctl

FROM alpine:3.23
RUN apk add --no-cache --upgrade 'busybox>=1.37.0-r31' 'busybox-binsh>=1.37.0-r31' 'ssl_client>=1.37.0-r31' \
    'libcrypto3>=3.5.10-r0' 'libssl3>=3.5.10-r0'

RUN apk --no-cache add ca-certificates tzdata wget

WORKDIR /app

COPY --from=builder /app/notification-service /app/notifctl ./
COPY --from=builder /app/configs ./configs

RUN adduser -D -g '' appuser
USER appuser

# 8080 serves the inbox API behind the gateway; 8081 is the cluster-internal
# listener (status, ops, /metrics, health) and must never be published.
EXPOSE 8080 8081

HEALTHCHECK --interval=30s --timeout=3s --start-period=15s --retries=3 \
    CMD wget --no-verbose --tries=1 -O /dev/null http://localhost:8081/livez || exit 1

ENTRYPOINT ["./notification-service"]
CMD ["-config", "./configs/application.yaml"]
