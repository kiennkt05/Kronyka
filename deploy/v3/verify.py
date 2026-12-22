"""Local acceptance checks on a disposable V2 database and two real application processes."""
import argparse
from collections import Counter
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timezone, timedelta
import hashlib
import json
import secrets
import time
from uuid import UUID

from lab import APPS, Lab, require, write_json
from measure import phase, queries, sample

A, B = APPS
ROOT = "/api/auctions"
EVENTS = ("AUCTION_CREATED", "AUCTION_CANCELLED", "DUTCH_PURCHASED",
          "BID_COMMITTED", "BID_REVEALED", "VICKREY_SETTLED")


def check(lab, path, *args, status=200, code=1000, **kwargs):
    actual, payload, _ = lab.http(path, *args, **kwargs)
    require((actual, payload.get("code")) == (status, code),
            f"{path}: expected {status}/{code}, got {actual}/{payload.get('code')}")
    return payload.get("result")


def save(lab, name, evidence):
    print(name, evidence, flush=True)
    lab.report[name] = evidence
    write_json(lab.folder / "verification.json", lab.report)


def endpoint(auction):
    return ROOT + "/" + str(UUID(auction))


def detail_key(lab, auction):
    return lab.env["V3_NAMESPACE"] + ":terminal-detail:v1:" + auction


def price_key(lab, auction):
    return lab.env["V3_NAMESPACE"] + ":dutch-price-params:v1:" + auction


def oracle(lab, auction, status, node=A):
    result = check(lab, endpoint(auction), node=node)
    row = lab.sql(f"SELECT status, winner_id, final_price, version FROM auction WHERE id='{UUID(auction)}'")
    require(result["status"] == status and row == "|".join(
        "" if result.get(k) is None else str(result[k]) for k in ("status", "winner_id", "final_price", "version")
    ), f"PostgreSQL mismatch for {auction} ({status})")
    if status in ("SOLD", "SETTLED", "CANCELLED"):
        require(lab.sql(f"SELECT count(*) FROM terminal_audit WHERE id='{UUID(auction)}'") == "1",
                "Expected one committed terminal transition")
    return result


def metrics(lab, node, keys):
    command = ['header = "Authorization: Bearer ' + lab.token + '"', 'write-out = "\\n%{http_code}\\n"']
    command.extend('url = "http://127.0.0.1:9091/actuator/metrics/' + key + '"' for key in keys)
    raw = lab.dc("exec", "-T", node, "curl", "-m", "5", "-sS", "-K", "-", stdin="\n".join(command) + "\n")
    lines = raw.splitlines()
    values = {}
    for key in keys:
        line = lines.pop(0)
        if line == "404" or line == "":
            if not line:
                require(lines.pop(0) == "404", "Unexpected metric status")
            values[key] = 0
        else:
            require(lines.pop(0) == "200", "Metric access denied")
            values[key] = json.loads(line)["measurements"][0]["value"]
    return values


def b06(lab):
    names = ["kronyka.cache.committed?tag=change:" + event for event in EVENTS]
    values = [metrics(lab, app, names) for app in APPS]
    return {event: sum(v[key] for v in values) for event, key in zip(EVENTS, names)}


def create_vickrey(lab, commit, reveal, node=B):
    now = datetime.now(timezone.utc)
    result = check(lab, ROOT, "POST", {
        "title": "V3 lifecycle", "reserve_price": 50000, "start_time": now.isoformat(),
        "commit_end_time": (now + timedelta(seconds=commit)).isoformat(),
        "reveal_end_time": (now + timedelta(seconds=reveal)).isoformat()
    }, lab.token, node=node, status=201)
    return result["auction_id"], now.timestamp()


def wait_settled(lab, auction, deadline, node):
    time.sleep(max(0, deadline - time.time()))
    while time.time() < deadline + 25:
        state = check(lab, endpoint(auction), node=node)
        if state["status"] == "SETTLED":
            return round(time.time() - deadline, 3)
        require(state["status"] == "EXPIRED", "Bad state after the reveal deadline")
        time.sleep(.4)
    raise TimeoutError("Missing settlement")


def cold_hot(lab):
    path = endpoint(lab.ids[0]) + "/price"
    require(lab.redis("EXISTS", price_key(lab, lab.ids[0])) == "0", "Expected cold key")
    before = queries(lab)
    price = check(lab, path, node=A)
    cold = queries(lab) - before
    require(cold >= 1 and price["current_price"] == 100000, "Cold database read")
    ttl = int(lab.redis("TTL", price_key(lab, lab.ids[0])))
    require(530 <= ttl <= 600, "Incorrect terms TTL")
    require(check(lab, path, node=B) == price, "Replica B cannot read terms")
    before = queries(lab)
    with ThreadPoolExecutor(12) as pool:
        values = list(pool.map(lambda _: check(lab, path), range(80)))
    hot = queries(lab) - before
    require(all(v == price for v in values), "Incorrect hot price")
    hits = sum(metrics(lab, app, ["kronyka.dutch.price.cache?tag=event:hit"]).popitem()[1] for app in APPS)
    require(hits == 81, "Hot prices must be hits on both replicas")
    key = price_key(lab, lab.ids[1])
    require(lab.redis("EXISTS", key) == "0", "Expected second cold key")
    with ThreadPoolExecutor(20) as pool:
        values = list(pool.map(lambda _: check(lab, endpoint(lab.ids[1]) + "/price"), range(40)))
    require(all(v["current_price"] == 100000 for v in values), "Cold stampede")
    loads = sum(metrics(lab, app, ["kronyka.dutch.price.cache?tag=event:db_load"]).popitem()[1] for app in APPS)
    require(2 <= loads <= 3, "Expected at most one cold load per process")
    save(lab, "cache", dict(coldSelects=cold, ttl=ttl, hits=hits, hotSelects=hot,
                            concurrentColdReads=40, concurrentLoads=loads - 1))


def lifecycle(lab):
    buyer = lab.login(1, A)
    bidder = check(lab, "/api/auth/me", token=buyer, node=B)["user_id"]
    sold, cancelled = lab.ids[:2]
    oracle(lab, sold, "ACTIVE")
    require(not lab.redis("GET", detail_key(lab, sold)), "Mutable value in cache")
    check(lab, endpoint(sold) + "/buy-dutch", "POST", token=buyer, node=B)
    result = oracle(lab, sold, "SOLD")
    require(result["winner_id"] == bidder and result["final_price"] == 100000, "Wrong buyer")
    require(oracle(lab, sold, "SOLD", B) == result, "Cached sale mismatch")
    snapshot = lab.redis("GET", detail_key(lab, sold))
    require(snapshot, "Missing SOLD cache")
    check(lab, endpoint(sold) + "/buy-dutch", "POST", token=lab.login(2), node=B, status=409, code=2012)
    require(lab.redis("GET", detail_key(lab, sold)) == snapshot, "Rejected buy evicted a committed sale")
    oracle(lab, cancelled, "ACTIVE")
    check(lab, endpoint(cancelled), "DELETE", token=buyer)
    oracle(lab, cancelled, "CANCELLED")
    for auction in (sold, cancelled):
        require(check(lab, endpoint(auction) + "/price", node=A)["current_price"] == 100000,
                "Terminal Dutch price contract changed")
    auction, start = create_vickrey(lab, 10, 18)
    path = endpoint(auction)
    first = check(lab, path, node=A)
    require(first["status"] == "COMMIT" and first["total_commitments"] == 0, "Initial count")
    salt = secrets.token_hex(16)
    for amount in (70000, 75000):
        digest = hashlib.sha256(f"{amount}_{salt}".encode()).hexdigest()
        check(lab, path + "/commit", "POST", {"blind_hash": digest, "lockup_deposit": 80000},
              buyer, node=B, status=201)
        require(check(lab, path, node=A)["total_commitments"] == 1, "Recommit changed count")
    require(lab.redis("EXISTS", detail_key(lab, auction)) == "0", "Cached live auction")
    time.sleep(max(0, start + 10.2 - time.time()))
    require(check(lab, path, node=A)["status"] == "REVEAL", "Missing reveal transition")
    check(lab, path + "/reveal", "POST", {"actual_bid": 75000, "secret_salt": "incorrect"},
          buyer, node=B, status=400, code=2003)
    check(lab, path + "/reveal", "POST", {"actual_bid": 75000, "secret_salt": salt}, buyer, node=B)
    lag = wait_settled(lab, auction, start + 18, A)
    settled = oracle(lab, auction, "SETTLED")
    require(settled["winner_id"] == bidder and settled["final_price"] == 50000, "Wrong settlement")
    require(oracle(lab, auction, "SETTLED", B) == settled, "Cached settlement mismatch")
    snapshot = lab.redis("GET", detail_key(lab, auction))
    require(snapshot and not any(x in snapshot for x in (salt, digest, "actual_bid", "commitments"))
            and 75000 not in json.loads(snapshot).values(),
            "Sensitive or mutable bid data cached")
    events = b06(lab)
    require(events == dict(zip(EVENTS, (1, 1, 1, 2, 1, 1))), "Unexpected B06 totals " + str(events))
    save(lab, "lifecycle", dict(committed=events, wrongReveal=400, conflict=409, reservePaid=50000,
                                settlementObservedAfterSeconds=lag, confirmedByPostgres=True))


def restart(lab, service):
    started = time.monotonic()
    lab.dc("start", service)
    for _ in range(25):
        if lab.redis("PING", service=service) == "PONG":
            return started
        time.sleep(.2)
    raise TimeoutError(service)


def automatic_restart(lab):
    # Exit the Redis process directly. An operator's Compose stop intentionally suppresses restart.
    def run_id(service):
        info = lab.redis("INFO", "server", service=service)
        return next((line for line in info.splitlines() if line.startswith("run_id:")), None)

    evidence = {}
    auction = lab.ids[3]
    path = endpoint(auction) + "/price"
    for service in ("redis", "admission-redis"):
        check(lab, path)
        previous = run_id(service)
        require(previous, "Missing Redis process ID")
        start = time.monotonic()
        # Run the client in the other container so Docker does not kill it with the server.
        client = "admission-redis" if service == "redis" else "redis"
        lab.redis("-h", service, "SHUTDOWN", "NOSAVE", service=client)
        while time.monotonic() - start < 25:
            time.sleep(.25)
            try:
                current = run_id(service)
            except RuntimeError:
                continue  # Compose exec can race the container restart.
            if not current or previous == current:
                continue
            status, body, _ = lab.http(path)
            if service == "admission-redis" and (status, body.get("code")) == (503, 1011):
                continue
            require(status == 200 and body["result"]["current_price"] == 100000, "Incorrect recovered price")
            if service == "redis" and lab.redis("EXISTS", price_key(lab, auction)) != "1":
                continue
            if service == "admission-redis":
                pattern = "{" + lab.env["V3_NAMESPACE"] + ":admission:v1}:anonymous:*"
                require(lab.redis("--scan", "--pattern", pattern, service=service), "No new quota state")
            evidence[service] = dict(processChanged=True, seconds=round(time.monotonic() - start, 3),
                                     price=body["result"]["current_price"])
            break
        else:
            raise TimeoutError(f"{service} did not recover automatically")
    save(lab, "automaticRestart", evidence)


def redis_outage(lab):
    path = endpoint(lab.ids[2])
    buyer = lab.login(3, B)
    check(lab, path + "/price", node=A)
    lag = {}
    for action in ("pause", "stop"):
        if action == "pause":
            lab.dc("pause", "redis")
        else:
            lab.dc("stop", "-t", "2", "redis")
        try:
            start = time.monotonic()
            with ThreadPoolExecutor(12) as pool:
                results = list(pool.map(lambda _: lab.http(path + "/price"), range(24)))
            lag[action] = round(time.monotonic() - start, 3)
            for status, body, _ in results:
                require(status == 200 and body["result"]["current_price"] == 100000,
                        f"Fallback failed during {action}: HTTP {status}, code {body.get('code')}")
            oracle(lab, lab.ids[0], "SOLD")
            if action == "stop":
                check(lab, path + "/buy-dutch", "POST", token=buyer, node=B)
                oracle(lab, lab.ids[2], "SOLD")
                failures = sample(lab, B)["kronyka.auction.change.publish.failures"]["COUNT"]
                require(failures == 1, "Failed B06 delivery must be counted")
        finally:
            if action == "pause":
                lab.dc("unpause", "redis")
            else:
                start = restart(lab, "redis")
        for _ in range(12):
            check(lab, path + "/price", node=B)
            if lab.redis("EXISTS", price_key(lab, lab.ids[2])) == "1":
                break
        else:
            raise TimeoutError("Cache was not repopulated")
    recovered = round(time.monotonic() - start, 3)
    oracle(lab, lab.ids[2], "SOLD")
    snapshots = [sample(lab, node) for node in APPS]
    fallback = sum(s["kronyka.dutch.price.cache?tag=event:fallback_db_load"]["COUNT"] for s in snapshots)
    require(fallback > 0, "Expected database fallback")
    save(lab, "cacheOutage", dict(batchSeconds=lag, recoverySeconds=recovered, readSuccess=48,
                                  committedDespitePublishFailure=failures, fallbackLoads=fallback,
                                  poolTimeouts=[s["hikaricp.connections.timeout"]["COUNT"] for s in snapshots]))


def admission(lab):
    path = endpoint(lab.ids[3]) + "/price"
    docs = lab.http("/v3/api-docs")[1]["paths"]
    for route, method in (("/api/auth/login", "post"), ("/api/auctions/{id}", "get"),
                          ("/api/auctions/{id}/buy-dutch", "post")):
        responses = docs[route][method]["responses"]
        require("Retry-After" in responses["429"]["headers"] and "1011" in responses["503"]["description"],
                "OpenAPI admission contract missing")
    require("2014" in docs["/api/auctions/{id}"]["get"]["responses"]["503"]["description"], "Detail limit")
    check(lab, path, token="malformed", status=401, code=1004)
    counts = {}
    for label, burst, refill, token, size in (("anonymous", 30, 15, None, 90), ("user", 60, 30, lab.token, 160)):
        start = time.monotonic()
        with ThreadPoolExecutor(12) as pool:
            results = list(pool.map(lambda i: lab.http(path, token=token, headers={
                "X-Forwarded-For": f"192.0.2.{i+1}", "X-Real-IP": f"198.51.100.{i+1}"}), range(size)))
        elapsed = time.monotonic() - start
        peers = Counter()
        for status, payload, headers in results:
            peer = headers.get("X-Kronyka-Upstream", "")
            require(peer and "," not in peer, "Unexpected retry during quota test")
            peers[peer] += 1
            if status == 429:
                require(payload["code"] == 1010 and int(headers["Retry-After"]) >= 1, "Invalid rejection")
            else:
                require(status == 200 and payload["result"]["current_price"] == 100000, f"Bad price {status}")
        ok = sum(status == 200 for status, _, _ in results)
        require(len(peers) == 2 and 0 < ok < size and ok <= burst + int(elapsed * refill) + 1,
                f"Quota not shared for {label}: {ok} in {elapsed:.3f}s across {len(peers)} peers")
        counts[label] = dict(ok=ok, limited=size-ok, peers=sorted(peers.values()), seconds=round(elapsed, 3))
        if not token:
            pattern = "{" + lab.env["V3_NAMESPACE"] + ":admission:v1}:anonymous:*"
            keys = lab.redis("--scan", "--pattern", pattern, service="admission-redis").splitlines()
            proxy = lab.env.get("V3_PROXY_IP", "172.29.246.10")
            require(len(keys) == 1 and not keys[0].endswith(hashlib.sha256(proxy.encode()).hexdigest()),
                    "Trusted proxy binding or IP normalization failed")
    time.sleep(1)
    check(lab, path)
    lab.dc("stop", "-t", "2", "admission-redis")
    try:
        for method, route, token in (("GET", path, None), ("POST", endpoint(lab.ids[3]) + "/buy-dutch", lab.token)):
            status, body, headers = lab.http(route, method, token=token)
            require(status == 503 and body["code"] == 1011 and "Retry-After" not in headers
                    and "," not in headers["X-Kronyka-Upstream"], "Admission outage contract")
        require(lab.http("/gateway-health")[0] == 200, "Gateway unavailable")
        for node in APPS:
            lab.dc("exec", "-T", node, "curl", "-fsS", "http://127.0.0.1:9091/actuator/health/readiness")
        # A deliberate outage must fail k6 and retain enough information to explain every refusal.
        probe = phase(lab, "admission-outage", 2, 2, 2, stopped_service="admission-redis")
        details = probe["diagnostics"]
        require(probe["exit"] == 99 and probe["unexpected"] == probe["unexpected_5xx"] > 0
                and sum(entry["count"] for entry in details) == probe["unexpected"]
                and {entry["scenario"] for entry in details} ==
                    {"warmLogin", "warmReads", "logins", "reads", "recovery"}
                and {entry["endpoint"] for entry in details} == {"price", "detail", "list", "login"}
                and {entry["replica"] for entry in details} == {"node_a", "node_b"}
                and all((entry["status"], entry["code"]) == ("503", "1011") for entry in details),
                "Incomplete k6 outage diagnostics")
        save(lab, "expectedFailedProbe", dict(exit=probe["exit"], failures=probe["unexpected"], details=details))
    finally:
        started = restart(lab, "admission-redis")
    for _ in range(20):
        if lab.http(path)[0] == 200:
            break
        time.sleep(.2)
    else:
        raise TimeoutError("Admission recovery")
    counts.update(outageCode=1011, recoverySeconds=round(time.monotonic()-started, 3))
    oracle(lab, lab.ids[3], "ACTIVE")
    save(lab, "admission", counts)


def failover(lab):
    path = endpoint(lab.ids[3]) + "/price"
    for stopped, survivor in ((A, B), (B, A)):
        lab.dc("stop", "-t", "3", stopped)
        start = time.monotonic()
        statuses = Counter()
        try:
            auction, created = create_vickrey(lab, 3, 6, survivor)
            for _ in range(48):
                status, body, _ = lab.http(path)
                statuses[status] += 1
                if status == 200:
                    require(body["result"]["current_price"] == 100000, "Incorrect surviving response")
                time.sleep(.1)
            lag = wait_settled(lab, auction, created + 6, survivor)
            result = oracle(lab, auction, "SETTLED", survivor)
            require(result.get("winner_id") is None and result.get("final_price") is None, "No-bid result")
            health = sample(lab, survivor)
        finally:
            restarting = time.monotonic()
            lab.dc("start", stopped)
        peers = set()
        target = lab.dc("exec", "-T", stopped, "hostname", "-i").split()[0]
        while time.monotonic() - restarting < 70:
            status, body, headers = lab.http(path)
            statuses[status] += 1
            if status == 200:
                require(body["result"]["current_price"] == 100000, "Incorrect recovery response")
                peers.add(headers.get("X-Kronyka-Upstream", "").split(", ")[-1])
                if len(peers) == 2 and target + ":8080" in peers:
                    break
            time.sleep(.2)
        else:
            raise TimeoutError("No traffic returned to " + stopped)
        resumed = round(time.monotonic() - restarting, 3)
        require(oracle(lab, auction, "SETTLED", stopped) == result, "Restarted node state")
        save(lab, "stopped-" + stopped, dict(survivalSeconds=round(restarting - start, 3),
                                               http=dict(statuses), recoverySeconds=resumed,
                                               settlementObservedAfterSeconds=lag,
                                               poolTimeouts=health["hikaricp.connections.timeout"]["COUNT"]))
        require(set(statuses) == {200}, "Gateway error during failover")


def purchase_race(lab, mode):
    now = datetime.now(timezone.utc)
    created = check(lab, ROOT + "/dutch", "POST", {
        "title": "Two-process purchase", "start_price": 70000, "floor_price": 70000,
        "step_decrement": 100, "step_interval_seconds": 60,
        "start_time": now.isoformat(), "end_time": (now + timedelta(hours=1)).isoformat()
    }, lab.token, status=201)
    auction = created["auction_id"]
    path = endpoint(auction)
    tokens = [lab.login(i) for i in (1, 2, 3)]
    users = [check(lab, "/api/auth/me", token=t)["user_id"] for t in tokens]
    oracle(lab, auction, "ACTIVE")
    check(lab, path + "/price", node=A)
    with ThreadPoolExecutor(16) as pool:
        attempts = list(pool.map(lambda i: lab.http(path + "/buy-dutch", "POST", token=tokens[i % 3]), range(48)))
    results = Counter((status, data.get("code")) for status, data, _ in attempts)
    require(results == {(200, 1000): 1, (409, 2012): 47}, f"Purchase outcomes {results}")
    peers = Counter(headers["X-Kronyka-Upstream"] for _, _, headers in attempts)
    require(len(peers) == 2, "Race did not reach both apps")
    winner = next(users[i % 3] for i, (status, _, _) in enumerate(attempts) if status == 200)
    for app in APPS:
        result = oracle(lab, auction, "SOLD", app)
        require(result["winner_id"] == winner and result["final_price"] == 70000 and result["version"] == 1,
                "Purchase outcome mismatch")
    save(lab, mode + "Race", dict(sold=1, conflicts=47, perNode=sorted(peers.values()), terminalWrites=1))


def write_quota(lab):
    # The earlier purchase is terminal. Accepted attempts must conflict. Rejected attempts must not reach it.
    path = endpoint(lab.ids[0]) + "/buy-dutch"
    token = lab.login(2)
    start = time.monotonic()
    with ThreadPoolExecutor(10) as pool:
        attempts = list(pool.map(lambda _: lab.http(path, "POST", token=token), range(38)))
    elapsed = time.monotonic() - start
    counts = Counter((status, data.get("code")) for status, data, _ in attempts)
    require(set(counts) == {(429, 1010), (409, 2012)}, "Invalid write quota decision")
    require(counts[(409, 2012)] <= 13 + int(elapsed * 6), "Writer budget overspent")
    require(all(int(h["Retry-After"]) >= 1 for s, _, h in attempts if s == 429), "Write retry delay")
    require(len({h["X-Kronyka-Upstream"] for _, _, h in attempts}) == 2, "No cross-app write traffic")
    oracle(lab, lab.ids[0], "SOLD")
    save(lab, "writer", dict(conflicts=counts[(409, 2012)], limited=counts[(429, 1010)],
                             seconds=round(elapsed, 3)))


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("tag")
    args = parser.parse_args()
    with Lab(args.tag) as lab:
        lab.sql("""
            CREATE TABLE terminal_audit(id uuid, status text);
            CREATE FUNCTION audit_final() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
                INSERT INTO terminal_audit VALUES (NEW.id, NEW.status);
                RETURN NEW;
            END; $$;
            CREATE TRIGGER audit_final AFTER UPDATE ON auction
            FOR EACH ROW WHEN (NEW.status IN ('SOLD','SETTLED','CANCELLED')) EXECUTE FUNCTION audit_final();
        """)
        purchase_race(lab, "direct")
        lab.switch("cache", True)
        cold_hot(lab)
        lifecycle(lab)
        purchase_race(lab, "cache")
        redis_outage(lab)
        lab.switch("final", True)
        admission(lab)
        write_quota(lab)
        automatic_restart(lab)
        failover(lab)
        total = int(lab.sql("SELECT count(*) FROM terminal_audit"))
        require(total == 8, "Unexpected committed transition count")
        save(lab, "terminalTransitions", total)


if __name__ == "__main__":
    main()
