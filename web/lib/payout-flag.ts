/**
 * Determines whether organizer payout requests are enabled in the web UI.
 *
 * Defaults to `true` so local dev and E2E suites keep working without extra env vars;
 * set `PAYOUTS_ENABLED=false` (matching `PAYOUT_ENABLED=false` on the backend) in
 * environments where automated third-party payouts are unavailable.
 */
export function isPayoutsEnabled(
  env: Record<string, string | undefined> = process.env,
): boolean {
  const raw = env.PAYOUTS_ENABLED?.trim().toLowerCase();
  if (raw === "false" || raw === "0") {
    return false;
  }
  return true;
}

export const PAYOUTS_DISABLED_NOTICE = {
  title: "Withdrawals coming soon",
  body: "Automated mobile-money payouts are temporarily paused while third-party transfers are being enabled. Collected funds remain tracked in your goal balance and are settled manually.",
} as const;
