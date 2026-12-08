# syntax=docker/dockerfile:1

FROM golang:1.26.11-alpine AS builder

WORKDIR /app

RUN apk add --no-cache ca-certificates

COPY observability /observability
COPY services/gateway-auth/go.mod services/gateway-auth/go.sum ./
RUN go mod download

COPY services/gateway-auth/ .

RUN --mount=type=cache,target=/root/.cache/go-build CGO_ENABLED=0 GOOS=linux go build -p 2 -trimpath -ldflags '-w -s' -o gateway-auth ./cmd/server

FROM alpine:3.23
RUN apk add --no-cache --upgrade 'busybox>=1.37.0-r31' 'busybox-binsh>=1.37.0-r31' 'ssl_client>=1.37.0-r31' \
    'libcrypto3>=3.5.10-r0' 'libssl3>=3.5.10-r0'

RUN apk --no-cache add ca-certificates tzdata wget

WORKDIR /app

COPY --from=builder /app/gateway-auth .
COPY --from=builder /app/configs ./configs

RUN adduser -D -g '' appuser
USER appuser

# Chỉ Traefik gọi cổng này; không bao giờ publish ra ngoài.
EXPOSE 8080

HEALTHCHECK --interval=15s --timeout=3s --start-period=5s --retries=3 \
    CMD wget --no-verbose --tries=1 -O /dev/null http://localhost:8080/health/live || exit 1

ENTRYPOINT ["./gateway-auth"]
CMD ["-config", "./configs/application.yaml"]
