# Staging deployment runbook (AWS EC2 + Cloudflare Tunnel)

**Architecture:** ADR 0022 — single AWS EC2 `t3.small` in `eu-north-1` running `cloudflared`,
Caddy, Next.js (`web`), Spring Boot (`backend`), and PostgreSQL 16 (`postgres`) via Docker Compose.
**Domain:** `https://togetherapp.devahmed.site` (routed through Cloudflare Tunnel to `http://caddy:80`).
**Payment mode:** Paystack **test keys** (`sk_test_…`). Third-party payouts stay disabled
(`PAYOUT_ENABLED=false`, `PAYOUTS_ENABLED=false`) while on Paystack's starter business tier.

---

## 1. EC2 instance & Security Group (`eu-north-1`)

- Instance type: `t3.small` (`linux/amd64`, 2 vCPU / 2 GB RAM), Ubuntu 24.04 LTS, 20 GB `gp3`
  encrypted root EBS volume.
- **No Elastic IP required** — `cloudflared` initiates an outbound tunnel to Cloudflare.
- **Security Group** (`sg-0caebd072a221ded9`, `tgthr-staging-sg`): **no inbound rules at all**.
  Administration and deploys go through AWS SSM Session Manager, which needs only outbound access.
  All web and webhook traffic arrives over the outbound Cloudflare Tunnel.

## 2. Create the Cloudflare Tunnel (one-time)

1. In **Cloudflare Zero Trust → Networks → Tunnels**, create a tunnel named `tgthr-staging`.
2. Copy the tunnel token into `/opt/tgthr/.env.staging` as `CLOUDFLARE_TUNNEL_TOKEN`.
3. Add a **Public Hostname** route:
   - Subdomain / Domain: `togetherapp.devahmed.site`
   - Service Type: `HTTP`
   - URL: `http://caddy:80`
   - *(Optional HTTP Host Header: `togetherapp.devahmed.site` — matches `http://{$STAGING_DOMAIN}` in `infra/Caddyfile`.)*

## 3. Bootstrap the EC2 host (one-time)

SSH into the instance (`ssh -i <key>.pem ubuntu@<ec2-public-ip>`) and install Docker:

```bash
sudo apt-get update
sudo apt-get install -y ca-certificates curl
sudo install -m 0755 -d /etc/apt/keyrings
sudo curl -fsSL https://download.docker.com/linux/ubuntu/gpg -o /etc/apt/keyrings/docker.asc
sudo chmod a+r /etc/apt/keyrings/docker.asc
echo "deb [arch=$(dpkg --print-architecture) signed-by=/etc/apt/keyrings/docker.asc] \
  https://download.docker.com/linux/ubuntu $(. /etc/os-release && echo "$VERSION_CODENAME") stable" \
  | sudo tee /etc/apt/sources.list.d/docker.list >/dev/null
sudo apt-get update
sudo apt-get install -y docker-ce docker-ce-cli containerd.io docker-compose-plugin
sudo usermod -aG docker "$USER"
```

Create `/opt/tgthr` and populate `/opt/tgthr/.env.staging` from `infra/.env.staging.example`:

```bash
sudo mkdir -p /opt/tgthr
sudo chown "$USER":"$USER" /opt/tgthr
chmod 600 /opt/tgthr/.env.staging
```

Generate secrets (never paste into chat or git):

```bash
openssl rand -base64 32   # PAYER_PHONE_KEY (save safely; never rotate without migration)
openssl rand -hex 24      # DATABASE_PASSWORD
```

## 4. Paystack Dashboard (Test Mode)

- Copy your **Test Secret Key** (`sk_test_…`) into `/opt/tgthr/.env.staging` as `PAYSTACK_SECRET_KEY`.
- Set **Test Webhook URL** to:
  `https://togetherapp.devahmed.site/v1/webhooks/momo`

No GitHub secrets or variables are needed. The domain is set in the workflow file.

## 5. Deploy

**Build and publish images:** run **Actions → Build Staging Images → Run workflow**. It pushes
`ghcr.io/<owner>/tgthr-backend:staging` and `ghcr.io/<owner>/tgthr-web:staging` (plus a commit-SHA tag).

**Roll out to EC2 over SSM** (from a machine with AWS CLI access in `eu-north-1`):

```bash
aws ssm send-command --region eu-north-1 --instance-ids i-04a7087f82104606b \
  --document-name AWS-RunShellScript \
  --parameters 'commands=["cd /opt/tgthr && docker compose --env-file .env.staging -f docker-compose.staging.yml pull backend web && docker compose --env-file .env.staging -f docker-compose.staging.yml up -d --remove-orphans"]'
```

The host must be able to pull the GHCR images. New GHCR packages are private by default, so either
make the two packages public (they contain no secrets; configuration comes from `.env.staging`) or
run `docker login ghcr.io` on the host once with a read-only token.

## 6. Daily PostgreSQL backups to S3

Attach an IAM instance profile with `s3:PutObject` to a private encrypted S3 bucket in `eu-north-1`,
install `awscli`, and add a daily cron job:

```bash
# /etc/cron.d/tgthr-pg-backup
0 3 * * * ubuntu cd /opt/tgthr && \
  docker compose --env-file .env.staging -f docker-compose.staging.yml exec -T postgres \
  pg_dump -U collections collections | gzip | \
  aws s3 cp - "s3://<bucket>/tgthr-staging-backups/collections-$(date +\%Y\%m\%d).sql.gz"
```

## 7. Post-deploy verification checklist

1. **TLS & Web**: `curl -fsSI https://togetherapp.devahmed.site/` returns `200` with HSTS and CSP headers.
2. **Backend health (on host)**:
   ```bash
   docker compose --env-file /opt/tgthr/.env.staging -f /opt/tgthr/docker-compose.staging.yml \
     exec backend curl -fsS http://127.0.0.1:8080/v1/actuator/health
   ```
   Expect `{"status":"UP"}`.
3. **Trusted client IP (`docs/runbooks/trusted-client-ip.md`)**:
   Confirm forged `x-forwarded-for` headers do not bypass per-IP rate limiting.
4. **Organizer sign-in & goal creation**:
   - With `ARKESEL_SANDBOX=true`, confirm OTP request succeeds (visible in Arkesel sandbox history).
   - Confirm creating a goal resolves a valid Ghanaian test MoMo number via `ACCOUNT_RESOLVER=paystack`.
   - Open the organizer goal page and verify the **Withdrawals coming soon** notice is displayed.
5. **Test contribution & webhook**:
   - Open `/g/<slug>`, submit a test contribution, complete Paystack test checkout, and verify the
     contribution moves to `CONFIRMED` via `https://togetherapp.devahmed.site/v1/webhooks/momo`.
