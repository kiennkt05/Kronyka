# Checks for the two-instance deployment (B04/B05)

External scripts that run against `compose.scale.yaml` (see
`docs/phase2/02-reliability/DEPLOYMENT-SCALE.md`). They need bash, curl, Docker and Python 3; k6 runs in the
pinned `grafana/k6:1.6.1` container on the deployment's network. On Windows use Git Bash.

The B05 scripts write accounts, auctions and an audit trigger (`b05_terminal_write`) into the
deployment's database. Run them only on a disposable deployment and remove it afterwards with
`docker compose -p kronyka-scale down -v`.

```bash
# Start (secrets required; benchmark profile optional)
export JWT_SECRET='<32+ characters>' POSTGRES_PASSWORD='<password>' KRONYKA_GATEWAY_PORT=18080
export KRONYKA_AUCTION_SETTLEMENT_BATCH_SIZE=500 KRONYKA_AUCTION_SETTLEMENT_FIXED_DELAY_MS=500   # for settlement-crash.sh
docker compose -f compose.yaml -f compose.scale.yaml -p kronyka-scale up -d --build --wait

bash deploy/scale-test/failover-check.sh                 # B04 smoke: spread, stop/kill one instance, recovery
bash deploy/scale-test/dutch-buyers.sh 1000 3            # 1000 buyers, one Dutch auction, 3 trials
RATE=300 bash deploy/scale-test/failover-load.sh app kill  # k6 load while one instance is killed and restarted
bash deploy/scale-test/settlement-crash.sh 3000 app      # kill a settlement worker during a 3000-auction backlog
```

| Script | Checks | Pass condition |
|---|---|---|
| `failover-check.sh` | single client: load spread, outage, recovery | other instance serves, restarted one serves again |
| `dutch-buyers.sh [buyers] [trials]` | many buyers at once through the gateway | per trial one 200, all others 409; stored SOLD, winner and price of the 200 response, version 1, one committed SOLD write |
| `failover-load.sh [service] [kill\|stop]` | constant request rate (`RATE`, default 100/s) while an instance goes down and comes back | the other instance serves during the outage and the restarted one serves again; error rate, goodput, P95/P99 and recovery times are reported, not judged |
| `settlement-crash.sh [auctions] [service]` | SIGKILL of an instance inside a settlement transaction while both drain due auctions | every auction settled by exactly one committed write with the expected winner and price, none left due |

Every script also reports database lock waits (sampled every 100 ms) and deadlocks. Raw output goes to
`deploy/scale-test/out/` (not tracked). `b05_report.py` turns the k6 output into the reports.
