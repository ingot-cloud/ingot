FROM --platform=$BUILDPLATFORM golang:1.27.5-alpine@sha256:116c17d8c68fa18fe4d06e6701246279c4640780f2b45d91282fa33b3bc8e3b1 AS builder
ENV GOTOOLCHAIN=local
WORKDIR /src
COPY age/go.mod age/go.sum ./
RUN go mod download && go mod verify
COPY age/main.go ./
ARG TARGETARCH
RUN CGO_ENABLED=0 GOOS=linux GOARCH=$TARGETARCH go build -mod=readonly -trimpath -o /out/ingot-age .
FROM alpine:3.22@sha256:49340b346798875b5592e5d420241f2f9cfba5f47e62ebb1446a1b34734e898f
RUN apk add --no-cache python3 py3-yaml openssl mariadb-client ca-certificates && \
    rm -rf /usr/lib/python*/test /usr/lib/python*/site-packages/*/tests
RUN apk add --no-cache py3-pymysql py3-bcrypt py3-cryptography
COPY --from=builder /out/ingot-age /usr/local/bin/ingot-age
COPY verify.py nacos_client.py instance.py materials.py components.py database.py change_plan.py maintenance.py ledger.py /opt/ingot/
RUN chmod 0755 /opt/ingot && chmod 0644 /opt/ingot/*.py
ENTRYPOINT ["python3", "-B", "/opt/ingot/verify.py"]
