# Card Spend Control Guard

A dependency-light Java 17 card spend-control and double-entry minor-unit ledger engine with SHA-256 payload-bound idempotency, declarative country policy packs, a daily official-source rule watcher, and a 10,000-operation property invariant benchmark.

## Why

Card issuing and spend-control APIs face three recurring failure modes:

1. **Floating-point rounding drift**: storing balances as `double` causes sub-cent reconciliation drift; every posting here uses integer minor units (`long`) with checked arithmetic (`Math.addExact`) and guarantees `SUM(all accounts) == 0`.
2. **Idempotency key reuse bugs**: retrying an `X-Idempotence-Uuid` safely must return the exact cached decision only when the canonical SHA-256 payload matches, and reject altered parameters (`IdempotencyConflictException`) rather than mutating balances or executing twice.
3. **Hardcoded country rules**: jurisdiction caps and breach notification SLAs belong in declarative JSON packs (`packs/<country>/rules.json`), monitored daily against official sources with human approval before updates.

## Jurisdiction Rule Packs (Data)

Rules as of `2026-12-09`. Not legal or tax advice - check the official source.

| Pack | Currency | Default Stock Cap (minor) | Enhanced Stock / Flow Cap (minor) | Single Txn Cap (minor) | Small-Invoice Cap (minor) | Breach Notify SLA | Source Lock IDs |
|---|---|---:|---:|---:|---:|---:|---|
| `packs/de/rules.json` | `EUR` | `15000` (EUR 150) | `100000` / `1500000` (EUR 1,000 / 15,000) | `5000` (EUR 50) | `25000` (EUR 250) | 3 days / 72h (`§ 65 BDSG`) | `de_kwg_25i`, `de_gwg_10`, `de_bdsg_65`, `de_ustdv_33`, `iso_4217_minor_units` |
| `packs/gb/rules.json` | `GBP` | `15000` (GBP 150) | `15000` / `15000` (GBP 150) | `5000` (GBP 50) | `25000` (GBP 250) | 3 days / 72h (`ICO UK GDPR`) | `gb_mlr_guidance`, `gb_hmrc_notice_700_21`, `gb_ico_breach_report`, `iso_4217_minor_units` |
| `packs/in/rules.json` | `INR` | `1000000` (INR 10,000) | `20000000` / `20000000` (INR 2,00,000) | `500000` (INR 5,000) | — | 6 hours (`CERT-In 70B`) | `in_rbi_ppi_md`, `in_rbi_contactless_afa`, `in_cert_in_70b`, `iso_4217_minor_units` |
| `packs/nz/rules.json` | `NZD` | `99999` (< NZD 1,000) | `499999` / `999999` (< NZD 5,000 / 10,000) | `99999` (< NZD 1,000) | `20000` (NZD 200) | 3 days / 72h (`OPC NotifyUs`) | `nz_dia_svi_guidance`, `nz_dia_wire_ptr`, `nz_ird_tsi`, `nz_ird_record_keeping`, `nz_opc_notify_us`, `iso_4217_minor_units` |
| `packs/sg/rules.json` | `SGD` | `500000` (SGD 5,000) | `2000000` / `10000000` (SGD 20,000 / 100,000) | `500000` (SGD 5,000) | — | 3 days / 500 affected | `sg_pdpc_obligations`, `sg_pdpc_breach_report`, `iso_4217_minor_units` |
| `packs/default/rules.json` | `USD` | `1000000` (USD 10,000) | `2500000` / `12000000` (USD 25,000 / 120,000) | `250000` (USD 2,500) | — | 30 days / 1,000 affected | `ietf_rfc9562_uuid`, `iso_4217_minor_units` |

### Strict Country Selection, Germany, India, New Zealand & Singapore Coverage

- `CountryPolicy.loadStrict("NZ", Path.of("packs"))` (alongside `DE`, `GB`, `IN`, and `SG`) requires an exact matching jurisdiction file and throws `IllegalArgumentException` for blank or unknown country codes (no silent default fallback).
- New Zealand (`NZ`) declarative rules (`packs/nz/rules.json`) and fixed evals (`evals/nz_scenarios.json`) verify DIA AML/CFT Reg 15 stored-value exemption thresholds (`< NZD 1,000` = `99,999` cents max cash-redeemable SVI, `< NZD 5,000` = `499,999` cents max non-cash SVI, `< NZD 10,000` = `999,999` cents consecutive 12-month reload), DIA PTR triggers (`NZD 1,000` IFT-PTR international wire transfer, `NZD 10,000` LCT-PTR cash), IRD GST Taxable Supply Information thresholds (`NZD 200` / `20,000` cents simplified supply, `NZD 1,000` buyer identifier, `28`-day supply deadline, `7`-year retention), OPC Privacy Act 2020 `72`-hour serious-harm breach reporting, and ISO 4217 `NZD` (`554`, exponent `2`): `0 / 6` NZ `RuleSpec`s (`0 / 12` NZ eval cases) before -> `6 / 6` NZ `RuleSpec`s and `12 / 12` NZ eval cases passing after (`java -cp target/classes io.spendguard.BenchmarkRunner packs evals/nz_scenarios.json`).
- United Kingdom (`GB`) declarative rules (`packs/gb/rules.json`) and fixed evals (`evals/gb_scenarios.json`) verify MLR 2017 Reg 38 (amended 30.6.2026 by SI 2026/621) simplified e-money limits (`GBP 150` / `15,000` pence max stored and monthly cap; `GBP 50` / `5,000` pence remote/cash redemption cap), HMRC VAT Notice 700/21 Sec 4.4 (`GBP 250` / `25,000` pence simplified VAT invoice cap, `6`-year VAT record retention), ICO UK GDPR `72`-hour breach reporting, and ISO 4217 `GBP` (`826`, exponent `2`): `0 / 4` GB `RuleSpec`s (`0 / 12` GB eval cases) before -> `4 / 4` GB `RuleSpec`s and `12 / 12` GB eval cases passing after (`java -cp target/classes io.spendguard.BenchmarkRunner packs evals/gb_scenarios.json`).
- Singapore (`SG`) declarative provenance rules and fixed evals (`evals/sg_scenarios.json`) verify Payment Services Regulations 2019 Reg 18(1) & 18(2) enhanced personal e-money caps (`SGD 20,000` / `2,000,000` cents stock and `SGD 100,000` / `10,000,000` cents 12-month flow; default `SGD 5,000` / `SGD 30,000`), PDPC `3`-calendar-day & `500`-individual breach triggers, and ISO 4217 `SGD` (`702`, exponent `2`): `0 / 4` SG `RuleSpec`s (`0 / 12` SG eval cases) before -> `4 / 4` SG `RuleSpec`s and `12 / 12` SG eval cases passing after (`java -cp target/classes io.spendguard.BenchmarkRunner packs evals/sg_scenarios.json`).
- Germany (`DE`) tests in `CardSpendGuardTest` verify KWG § 25i simplified e-money limits, GwG § 10 CDD thresholds, BDSG § 65 breach notification SLA, UStDV § 33 simplified invoice cap, and ISO 4217 EUR minor units (`0 / 5` before -> `5 / 5` passing after).
- India (`IN`) tests verify RBI Master Direction Small PPI (`INR 10,000` = `1,000,000` paise stock / `INR 1,20,000` FY load) and Full-KYC PPI (`INR 2,00,000` = `20,000,000` paise), RBI contactless PoS AFA threshold (`INR 5,000` = `500,000` paise), CERT-In 70B `6`h incident SLA & `180`-day log retention, and strict unit/schema pack validation (`0 / 5` malformed packs refused before -> `5 / 5` refused after via `mvn -B test`).

### Not covered yet

- Singapore IRAS GST simplified tax-invoice SGD threshold (official `iras.gov.sg` page timed out during verification, so `smallInvoiceCapMinor` remains `0` in `packs/sg/rules.json`).
- MAS Circular conditions for upgrading a personal e-wallet from `SGD 5,000 / 30,000` to `SGD 20,000 / 100,000` anti-scam controls (`mas.gov.sg` in maintenance mode when checked).
- India RBI recurring card e-mandate AFA exemption limit modifications and UPI Lite / UPI wallet channel caps, and Digital Personal Data Protection Act (DPDP) penalty slabs not read verbatim in official circular PDFs.
- RBI PPI monthly vs per-transaction outward cross-border cap enforcement as a separate transaction channel (`in_rbi_ppi_limits` documents `1,000,000` / `5,000,000` paise values only).

- `§ 10 Abs. 6a GwG` cash-payment counterparty thresholds (`EUR 10,000` physical cash / high-value goods) and `§ 147 AO` multi-year fiscal archive retention schedules (`8` / `10` years).
- German VAT line-item rate validation (`§ 12 UStG` `19%` standard / `7%` reduced rates) and energy-market BDEW/GPKE settlement deadline timers.
- State-level data protection supervisory authority routing beyond federal `§ 65 BDSG` (private entities report under EU GDPR Art. 33 to their Land supervisory authority).
- UK FCA/PSR Strong Customer Authentication contactless tap limits (individual/cumulative) and full-CDD electronic money institution balance caps beyond MLR 2017 Reg 38 simplified thresholds (`£150` / `£50`), and HMRC VAT registration/de-registration turnover bands beyond simplified VAT invoices.
- New Zealand Retail Payment System Act 2022 interchange/surcharging caps, DIA Identity Verification Code of Practice 2026 (IVCOP) non-face-to-face verification steps, and FMA client-money trust rules (not read from primary regulator pages in this pack).

## Benchmark & Guarded Scenarios

Run locally with OpenJDK 17 and Apache Maven 3.10:

```bash
mvn -B test
java -cp target/classes io.spendguard.BenchmarkRunner packs
java -cp target/classes io.spendguard.BenchmarkRunner packs evals/sg_scenarios.json
java -cp target/classes io.spendguard.BenchmarkRunner packs evals/gb_scenarios.json
java -cp target/classes io.spendguard.BenchmarkRunner packs evals/nz_scenarios.json
python3 -m unittest discover -s tests -p "test_*.py" -v
```

| Metric | Baseline (unguarded) | Card Spend Control Guard |
|---|---:|---:|
| Guarded adversarial controls passed | 0 / 12 | **12 / 12** |
| Randomized authorize / capture / replay operations | — | **10,000 ops** |
| Double-entry system sum residual (`SUM(balances)`) | Non-zero on duplicate replay | **0 minor units** |
| Measured wall time (`BenchmarkRunner` on Java 17) | — | **107 ms** |
| Reused idempotency key with tampered amount | Silent overwrite / double post | Rejected (`IdempotencyConflictException`) |

## Verify-and-Watch Loop

- Daily scheduled workflow (`.github/workflows/watch.yml`) runs `python3 scripts/watch.py --lock sources.lock.json` at `06:00 UTC`.
- Rule packs (`packs/<country>/rules.json`) are never edited automatically: any official source digest change opens a human-review issue for engineer approval before editing rules.
- Reusable agent instructions live in [`skills/spend-control-audit/SKILL.md`](skills/spend-control-audit/SKILL.md).

## How it stays current

- **What is watched**: Every regulatory and ISO URL pinned in `sources.lock.json` (SG PDPC, DE KWG/GwG/BDSG/UStDV, IN RBI/CERT-In, GB HMRC/ICO/MLR, NZ DIA/IRD/OPC, ISO 4217, RFC 9562). `scripts/watch.py` strips HTML markup, hashes normalized text, writes dated diffs (`watch/<country>/<YYYY-MM-DD>.json`) and updates `watch/latest.json` only when text changes.
- **When it runs & resilience**: `.github/workflows/watch.yml` runs daily at `06:00 UTC` (`schedule`) and on `workflow_dispatch`; transient HTTP/TLS/timeout failures are recorded in `$GITHUB_STEP_SUMMARY` and retried tomorrow with exit code `0` so monitoring never turns CI red.
- **Runtime freshness warning & human approval**: `RuleFreshnessChecker` (`Asia/Singapore` or explicit timezone, defaulting to `ZoneId.systemDefault()`) compares pack `checkedOn` metadata against `watch/latest.json` at runtime and warns when stale; `packs/<country>/rules.json` is never modified automatically until a human reviews and approves the `Source changed` issue.

```bash
python3 -m unittest -v tests/test_watch.py && mvn -q test -Dtest=RuleFreshnessCheckerTest
```

### Limits

- `tests/test_watch.py` verifies HTML diffing, dated watch output, and fail-safe exit code `0` against an offline saved HTML fixture rather than polling live government endpoints in CI.

## Integration with entity-embed-eval

- Together, `entity-embed-eval` and `card-spend-control-guard` score financial/spend entities with calibrated embeddings and gate settlement on double-entry zero-sum card ledger checks via `BenchmarkRunner` (`baseline=5/12 -> gated=12/12`, `rows_in = 7 out + 5 rejected`).
- Run end-to-end from a sibling `entity-embed-eval` checkout: `python3 integrations/card-spend-control-guard/example.py --guard-dir=/path/to/card-spend-control-guard`
- Adapter, fixtures, and 6 integration tests live in `entity-embed-eval` under `integrations/card-spend-control-guard/`.

## Experimentation Rollout & Auto-Rollback Guard

After this, backend engineers can deterministically bucket regional experiment cohorts in Java and trigger `PROMOTE`, `HOLD`, or `AUTO_ROLLBACK` SLA verdicts from one API call or verification command.

`src/main/java/io/spendguard/ExperimentRolloutEngine.java` hashes `(experimentKey, userId)` using `IdempotencyStore.sha256Hex` in integer basis points (`0..10,000`), enforces country predicates and override allowlists, isolates failing telemetry probes (`failFast` -> `ExperimentDependencyException`), and halts rollouts automatically when error rate or p95 latency breaches thresholds.

Measured on the 12-case rollout benchmark (`mvn -B test -Dtest=ExperimentRolloutTest`, `6/6` tests passing):
- Baseline (unconditional rollout): **4 / 12 (0.3333)**.
- Guarded (`ExperimentRolloutEngine`): **12 / 12 (1.0)** (`java -cp target/classes io.spendguard.BenchmarkRunner packs` and `mvn -B test`).

### Limits
- Evaluates deterministic per-request assignment and batch `RolloutMetricsSnapshot` telemetry in memory rather than running a persistent configuration distribution daemon or distributed metrics aggregator.

## Settlement Capacity Planning & Estimation

After this, backend teams can estimate worker shard counts, retry burst throughput, and balanced minor-unit reserve allocations against strict `CountryPolicy` single-transaction caps with `mvn -B test -Dtest=SettlementCapacityPlannerTest`.

`SettlementCapacityPlanner` (`src/main/java/io/spendguard/SettlementCapacityPlanner.java`) uses integer ceiling throughput math, basis-point retry headroom (`retryHeadroomBps`), N+1 HA spare shards, idempotent reserve posting via `DoubleEntryLedger` + `IdempotencyStore` (`SUM == 0`), and explicit `DependencyUnavailableException` failures on unhealthy or timed-out telemetry probes.

```bash
mvn -B test -Dtest=SettlementCapacityPlannerTest
```

Measured on the 12-case capacity planning benchmark and 100-plan property invariant (`SettlementCapacityPlannerTest`):
- Baseline (unbuffered `peak / workerThroughput`): **0 / 12 (0.0000)** safe plans without saturation headroom.
- Guarded (`SettlementCapacityPlanner`): **12 / 12 (1.0000)** safe plans (`100` random minor-unit reserves + `100` replays = `100` postings, `netSystemSum == 0`).

### Limits
- Models single-window synchronous shard capacity and escrow reserve allocations in minor units rather than dynamic autoscaling feedback loops or live Kubernetes cluster scheduling.

## Cross-Border Payment Gateway Resilience & Security Handshake

After this, payment backend engineers can enforce constant-time HMAC-SHA256 handshakes, timestamp replay windows, corridor circuit breaking (`CLOSED -> OPEN -> HALF_OPEN`), SHA-256 payload-bound idempotency, and double-entry zero-sum accounting in one Java call via `mvn -B test -Dtest=CrossBorderGatewayTest`.

Measured on the 12-case gateway benchmark (`CrossBorderGatewayTest`, `6/6` tests passing):
- Baseline (unvalidated pass-through): **4 / 12 (`0.3333`)**.
- Guarded (`CrossBorderGatewayOrchestrator`): **12 / 12 (`1.0000`)** (`50` unique + `50` replayed settlements = `50` postings, `netSystemSum == 0`).

### Limits
- Executes bank transport callbacks synchronously in memory (`Function<GatewayRequest, TransportStatus>`) without an external Redis/MySQL persistence backing store or mTLS socket client.

## Operational Solution Impact & Telemetry Ledger

After this, platform engineers can evaluate deployed solution metrics with explicit units, basis-point improvement deltas, and idempotent zero-sum ROI postings via `mvn -B test -Dtest=OperationalImpactTrackerTest`.

`OperationalImpactTracker` (`src/main/java/io/spendguard/OperationalImpactTracker.java`) requires explicit `MetricUnit` (`MS`, `BPS`, `MINOR_CENTS`, `COUNT`, `SECONDS`) on both baseline and observed readings, rejects cross-unit or negative/malformed inputs with `IllegalArgumentException`, raises `ImpactDependencyException` when a telemetry supplier fails, and posts verified savings idempotently into `DoubleEntryLedger` (`netSystemSum() == 0`).

```bash
mvn -B test -Dtest=OperationalImpactTrackerTest
java -cp target/classes io.spendguard.OperationalImpactTracker
```

Measured across the 12 malformed/unit-less bad-input probes (`evaluateInputValidationSuite`):
- Unguarded baseline: **0 / 12** wrong or unit-less inputs refused.
- `OperationalImpactTracker`: **12 / 12** bad inputs refused (`6 / 6` JUnit tests passing, `netSystemSum == 0`).

### Limits
- Evaluates point-in-time before/after scalar metrics and synchronized minor-unit postings in memory; streaming time-series aggregation and statistical hypothesis testing remain external.

## Cross-Border FX Conversion & Dual-Currency Settlement

After this, cross-border backend engineers can settle minor-unit FX conversions across two `CountryPolicy` currencies with integer micro-rates (`ratePpm`), TTL/fee checks, SHA-256 idempotency, and zero-sum dual-currency postings using `mvn -B test -Dtest=FxConversionSettlementTest`.

`FxConversionSettlementEngine` (`src/main/java/io/spendguard/FxConversionSettlementEngine.java`) computes fee and destination minor units via `BigInteger` (no `double` arithmetic, no overflow), enforces strict per-country `singleTxnCapMinor` caps on both legs, fails fast with `FxQuoteProviderException` when the quote feed fails or returns `null`, and posts balanced clearing legs (`investor -> fx_clearing`, `fx_fee_revenue`, `fx_clearing -> investor`) inside `DoubleEntryLedger`.

```bash
mvn -B test -Dtest=FxConversionSettlementTest
java -cp target/classes io.spendguard.FxConversionSettlementEngine
```

Measured across the 12-case adversarial control suite (`evaluateControlSuite`):
- Unguarded baseline: **0 / 12** invalid, expired, over-cap, or failed-provider requests blocked.
- `FxConversionSettlementEngine`: **12 / 12** blocked (`7 / 7` JUnit tests passing; `100` random `GB -> US` conversions hold `SUM == 0` per currency).

### Limits
- Executes quote fetches synchronously in memory against a caller-supplied function rather than maintaining persistent settlement queues or live FX market connectivity.

## Verify-and-Repair Loop (`rubric.json`)

`VerifyAndRepairEngine` scores spend-decision records `0..100` against `rubric.json`, applies only deterministic mechanical repairs (up to `maxRounds = 3`), appends one JSONL audit line per round, and escalates non-mechanical faults (such as a non-zero double-entry ledger residual) without mutating them.

| Check ID | Weight | Mechanical | Rule |
|---|---:|---|---|
| `currency_iso_format` | 20 | Yes | Trimmed uppercase 3-letter ISO-4217 currency code |
| `reason_code_format` | 20 | Yes | Trimmed uppercase ASCII `SNAKE_CASE` |
| `event_id_present` | 20 | Yes | Non-blank ID (deterministically derived via SHA-256 prefix if blank) |
| `retry_after_bounds` | 20 | Yes | Clamped to `[0, 300]` seconds |
| `ledger_balanced` | 20 | No | `ledgerResidualMinor == 0` (escalated for human review; never auto-repaired) |

```bash
mvn -B test -Dtest=VerifyAndRepairTest
java -cp target/classes io.spendguard.VerifyAndRepairEngine rubric.json target/verify_repair_ledger.jsonl
```

Measured before -> after:
- Mechanical fixture (`card-101`): **`20/100` -> `100/100`** (`1` round, `passed=true`, `6/6` JUnit tests passing).
- Non-mechanical fault (`ledgerResidualMinor=-50`): **`80/100` -> `80/100`** (left untouched, `humanEscalations=[ledger_balanced]`).

## Cross-Platform Mobile Release Readiness Gate

After this, mobile release engineers can validate iOS App Store and Google Play submissions across semver format, monotonic build numbers, crash-free bps (`>= 9950`), cold-start latency (`<= 2500 ms`), frame-jank bps (`<= 200` frames over 16 ms), platform signing, and store-declaration completeness with `mvn -B test -Dtest=MobileReleaseReadinessTest`.

`MobileReleaseReadinessGate` (`src/main/java/io/spendguard/MobileReleaseReadinessGate.java`) reuses `IdempotencyStore.sha256Hex` for deterministic decision fingerprints and wraps failing `telemetryProbe` callbacks in `ReleaseProbeException` with secret redaction.

```bash
mvn -B test -Dtest=MobileReleaseReadinessTest
java -cp target/classes io.spendguard.MobileReleaseReadinessGate
```

Measured across the 12-case release suite (`8` unsafe, `4` valid): unguarded baseline blocks **`0 / 8`** -> `MobileReleaseReadinessGate` blocks **`8 / 8`** and approves **`4 / 4`** (`6 / 6` JUnit tests passing).

### Limits
- Evaluates release candidate metadata and synchronous `telemetryProbe` callbacks locally without calling App Store Connect, Google Play Console, or live crash-reporting APIs.

## Product & Market API Guard

After this, backend engineers can gate API requests across multiple product lines and strict `CountryPolicy` markets with per-tenant fixed-window rate limits, daily minor-unit volume caps, scope checks, payload-bound idempotency, and zero-sum `DoubleEntryLedger` postings using `mvn -B test -Dtest=ProductMarketApiGuardTest`.

`ProductMarketApiGuard` (`src/main/java/io/spendguard/ProductMarketApiGuard.java`) fails closed on unregistered/disabled markets, unauthorized scopes, currency mismatches, cap breaches, and failing/null compliance probes (`ApiGuardDependencyException`, leaving ledger and quotas untouched).

```bash
mvn -B test -Dtest=ProductMarketApiGuardTest
java -cp target/classes io.spendguard.ProductMarketApiGuard packs
```

Measured on the 12-case API control suite (`evaluateControlSuite`): baseline unguarded blocks **`0 / 12`** -> `ProductMarketApiGuard` blocks **`12 / 12`** (`6 / 6` JUnit tests passing; `100` random `IN`/`GB` requests + `100` replays hold `netSystemSum == 0`).

### Limits
- Tracks rate windows, daily UTC volume counters, and compliance callbacks in memory without a distributed Redis/PostgreSQL store or HTTP server wrapper.
