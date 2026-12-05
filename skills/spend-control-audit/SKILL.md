# Spend Control Rule Pack Audit Skill

Use this skill to verify a jurisdiction's card spend-control limits and ledger invariants against its declarative rule pack without editing code.

## Steps

1. Inspect `packs/<country>/rules.json` (falls back to `packs/default/rules.json`).
2. Run Maven tests and the 10,000-operation property benchmark:
   ```bash
   mvn -B test
   mvn -B -q compile test-compile
   java -cp target/classes io.spendguard.BenchmarkRunner packs
   ```
3. Run the official-source drift check (read-only; never auto-edits rules):
   ```bash
   python3 scripts/watch.py --lock sources.lock.json
   ```
4. Verify `ledger_residual=0` and `guarded=12/12`. If any official source hash changed in `scripts/watch.py`, open an issue or PR for human review before updating `packs/<country>/rules.json`.
