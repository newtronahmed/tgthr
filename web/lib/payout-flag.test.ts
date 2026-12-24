import assert from "node:assert/strict";
import test from "node:test";
import { criterion } from "./criterion.ts";
import { isPayoutsEnabled, PAYOUTS_DISABLED_NOTICE } from "./payout-flag.ts";

criterion("AC-PAYOUT-028");

test("payouts are disabled when PAYOUTS_ENABLED is explicitly false", () => {
  assert.equal(isPayoutsEnabled({ PAYOUTS_ENABLED: "false" }), false);
  assert.equal(isPayoutsEnabled({ PAYOUTS_ENABLED: "FALSE" }), false);
  assert.equal(isPayoutsEnabled({ PAYOUTS_ENABLED: " false " }), false);
  assert.equal(isPayoutsEnabled({ PAYOUTS_ENABLED: "0" }), false);
});

test("payouts default to enabled when PAYOUTS_ENABLED is unset or true", () => {
  assert.equal(isPayoutsEnabled({}), true);
  assert.equal(isPayoutsEnabled({ PAYOUTS_ENABLED: "" }), true);
  assert.equal(isPayoutsEnabled({ PAYOUTS_ENABLED: "true" }), true);
});

test("disabled notice communicates coming-soon and manual settlement clearly", () => {
  assert.match(PAYOUTS_DISABLED_NOTICE.title, /coming soon/i);
  assert.match(PAYOUTS_DISABLED_NOTICE.body, /manual/i);
});
