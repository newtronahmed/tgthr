# ADR 0022: Single EC2 VPS with Docker Compose and Caddy for staging

- Status: Accepted
- Date: 2026-12-24
- Deciders: Ahmed Zubairu
- Constitution articles touched: V, VII, VIII, IX

## Context

We need a staging environment on AWS to run Paystack test-mode collections, organizer sign-in
(Arkesel sandbox), and public WhatsApp-browser checks before any production launch.

Constraints and current facts:

- The backend is a single Spring Boot 3 (Java 21) modular monolith backed only by PostgreSQL 16
  with Flyway migrations; Redis is not used by the application.
- The web app is a Next.js 16 server-rendered BFF that proxies requests to the backend and relies on
  a trusted `x-real-ip` edge header (`docs/runbooks/trusted-client-ip.md`) for per-IP rate limiting.
- Paystack third-party transfers are blocked on the starter business tier
  (`docs/runbooks/paystack-transfer-spike.md`), so staging runs with `PAYOUT_ENABLED=false` and
  `PAYOUT_EXECUTION_ENABLED=false`, and the organizer UI displays a withdrawals-coming-soon notice.
- Staging must stay low-cost, simple to operate (Article VII), and keep secrets out of git
  (Article VIII).

## Decision

We will deploy staging on a single AWS EC2 instance (`t3.small`, Ubuntu 24.04 LTS, 2 vCPU / 2 GB
RAM, in `eu-north-1`) running Docker Compose with five containers:

1. **cloudflared** (Cloudflare Tunnel) exposing `togetherapp.devahmed.site` over HTTPS with no
   inbound public HTTP/HTTPS ports and no Elastic IP required.
2. **Caddy** on the private Docker network only (plain HTTP behind `cloudflared`), routing `/*` to
   `web:3000` and `/v1/webhooks/momo` to `backend:8080`, and overwriting `x-real-ip` with
   `{http.request.header.CF-Connecting-IP}` while stripping client-supplied `x-forwarded-for`.
3. **web** (Next.js standalone container) on the private Docker network.
4. **backend** (Spring Boot JRE 21 container) on the private Docker network with an explicit JVM
   heap cap (`-XX:MaxRAMPercentage=60.0`).
5. **postgres** (PostgreSQL 16 container) on the private Docker network backed by an EBS-hosted
   Docker volume and scheduled daily `pg_dump` backups to S3.

Images are built in GitHub Actions, published to GitHub Container Registry (GHCR), and deployed to
EC2 over SSH via a manually triggered workflow. Secrets live only in `/opt/tgthr/.env.staging`
(`chmod 600`) on the host.

## Consequences

**Good**

- Lowest possible AWS cost and operational footprint for staging (one host, zero managed NAT/ALB
  charges).
- Automatic HTTPS certificate issuance and renewal via Caddy with no Cron/Certbot scripts.
- Direct edge control over `x-real-ip` satisfies the trusted client IP contract without extra
  CloudFront or sidecar hops.
- Containerized artifacts (`backend/Dockerfile`, `web/Dockerfile`) are portable to ECS Fargate +
  RDS when graduating to production.

**Costs and risks**

- Single-node SPOF and brief restart downtime during container rollouts; acceptable for staging,
  not for live money production.
- PostgreSQL on the same host shares disk and memory with the JVM; mitigated by container memory
  limits, JVM heap capping, and daily S3 backups. Production should supersede this ADR with managed
  Multi-AZ RDS and redundant compute.

## Alternatives considered

| Option | Why not |
| --- | --- |
| ECS Fargate + ALB + RDS PostgreSQL | Higher fixed monthly cost (ALB + NAT/VPC + RDS) and ALB does not set `x-real-ip` natively; better suited for production than initial staging |
| Nginx + Certbot on EC2 | More moving parts for TLS renewal compared to Caddy's built-in ACME support |
| Managed PaaS (Railway / Render) | Owner prefers AWS infrastructure |
