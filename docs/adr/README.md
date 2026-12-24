# Architecture decision records

One decision per file, numbered, never edited once accepted (supersede instead). Start from `specs/_templates/adr.md`.

| ADR | Title | Status |
| --- | --- | --- |
| [0001](0001-modular-monolith.md) | One modular monolith | Accepted |
| [0002](0002-append-only-ledger.md) | Append-only double-entry ledger | Accepted |
| [0003](0003-pwa-first-with-nextjs.md) | PWA first with Next.js, native app later | Accepted |
| [0004](0004-database-enforced-idempotency.md) | Idempotency enforced by the database | Accepted |
| [0005](0005-payout-safeguards.md) | Payout safeguards: hold window and optional second approver | Accepted |
| [0006](0006-paystack-payment-partner.md) | Paystack as payment partner | Superseded in part by 0007 |
| [0007](0007-platform-service-fee.md) | Platform service fee | Accepted |
| [0008](0008-web-performance-budget.md) | Web performance budget | Accepted |
| [0009](0009-sms-otp-provider.md) | SMS OTP provider through an adapter | Accepted |
| [0010](0010-opaque-sessions.md) | Opaque server-side sessions | Accepted |
| [0011](0011-currency-aware-money.md) | Currency-aware Money type | Accepted |
| [0012](0012-settlement-tracking.md) | Settlement tracking architecture | Accepted |
| [0013](0013-refund-and-loss-allocation.md) | Refund and loss allocation policy | Superseded in part by 0018 |
| [0014](0014-directional-settlement-and-goal-owned-eligibility.md) | Directional settlement and goal-owned eligibility | Accepted |
| [0015](0015-legacy-financial-column-names.md) | Legacy financial column names for the MVP | Rejected |
| [0016](0016-payout-approval-and-fee-policy.md) | Payout approval, fee and execution policy | Accepted |
| [0017](0017-operator-identity-and-mfa.md) | Operator identity and MFA | Accepted |
| [0018](0018-refund-shortfall-and-loss-allocation.md) | Refund shortfall and loss-allocation shape | Accepted |
| [0019](0019-platform-revenue-account.md) | Dedicated platform-revenue account | Accepted |
| [0020](0020-refund-verification-window.md) | Refund verification must outlast the provider's refund window | Accepted |
| [0021](0021-non-negative-goal-pool.md) | A negative goal pool is unrepresentable in the database | Accepted |
| [0022](0022-ec2-staging-deployment.md) | Single EC2 VPS with Docker Compose and Caddy for staging | Accepted |
