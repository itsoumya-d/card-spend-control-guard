# Card Spend Control Guard

A dependency-light Java 17 card spend-control and double-entry minor-unit ledger engine with SHA-256 payload-bound idempotency, declarative country policy packs, a daily official-source rule watcher, and a 10,000-operation property invariant benchmark.

## Why

Card issuing and spend-control APIs face three recurring failure modes:

1. **Floating-point rounding drift**: storing balances as `double` causes sub-cent reconciliation drift; every posting here uses integer minor units (`long`) with checked arithmetic (`Math.addExact`) and guarantees `SUM(all accounts) == 0`.
2. **Idempotency key reuse bugs**: retrying an `X-Idempotence-Uuid` safely must return the exact cached decision only when the canonical SHA-256 payload matches, and reject altered parameters (`IdempotencyConflictException`) rather than mutating balances or executing twice.
3. **Hardcoded country rules**: jurisdiction caps and breach notification SLAs belong in declarative JSON packs (`packs/<country>/rules.json`), monitored daily against official sources with human approval before updates.

## Jurisdiction Rule Packs (Data)

| Pack | Currency | Default Stock Cap (minor) | Enhanced Cap (minor) | Annual Flow Cap (minor) | Breach Notify SLA | Source Lock IDs |
|---|---|---:|---:|---:|---:|---|
| `packs/sg/rules.json` | `SGD` | `500000` (SGD 5,000) | `2000000` (SGD 20,000) | `3000000` (SGD 30,000) | 3 days / 500 affected | `sg_pdpc_obligations`, `sg_pdpc_breach_report`, `iso_4217_minor_units` |
| `packs/default/rules.json` | `USD` | `1000000` (USD 10,000) | `2500000` (USD 25,000) | `5000000` (USD 50,000) | 30 days / 1,000 affected | `ietf_rfc9562_uuid`, `iso_4217_minor_units` |

## Benchmark & Guarded Scenarios

Run locally with OpenJDK 17 and Apache Maven 3.10:

```bash
mvn -B test
java -cp target/classes io.spendguard.BenchmarkRunner packs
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
