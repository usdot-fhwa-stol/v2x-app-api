#!/usr/bin/env python3
"""Throughput and latency test for the MQTT broker, with J2735 traffic.

Publishers send UPER-encoded J2735 MessageFrames (j2735/*.hex) as raw bytes on
the providers' topic layout, v1/g32/{geohash path}/{messageId}, spread over
geohash cells in a few areas. Subscribers take an area each, the way a vehicle
would (v1/g32/d/q/c/j/k/+/+/+), and monitors take everything (v1/g32/#).

With --wide-rate, one more publisher sends TIMs to whole level-6 areas on the
regional prefix ({prefix}/{6-character geohash path}/...), and with --grid
each area subscriber also takes a 3x3 grid of level-7 cells there, the way a
moving vehicle would. A wide-area TIM reaches each subscriber with a cell in
its area once. The broker must have the prefix in MQTT_BROKER_REGIONAL_PREFIXES;
set REGIONAL_PREFIX if it isn't region/v1.

Every subscriber must receive exactly the messages its filters match, byte for
byte. MQTT 5 publishes carry a send timestamp in a user property, so the
report includes publish-to-delivery latency. The run fails when messages are
lost, duplicated or changed, when it falls short of --rate plus --wide-rate by
more than --rate-tolerance, or when p99 latency exceeds --max-p99-ms (if given).

The script makes its own broker roles (bench-publisher, bench-subscriber) and
Keycloak users, logs in with their broker tokens, and removes them at the end.
brokerapi.py lists the Keycloak settings that it reads from the environment.

Needs Python 3.9+ and paho-mqtt 2.x (pip install 'paho-mqtt>=2,<3').
06-throughput.sh runs it in a python container on the compose network.

  export KEYCLOAK_URL=http://localhost:8084 KEYCLOAK_ADMIN_PASSWORD=...
  python3 throughput.py --broker-host localhost --api-url http://localhost:8080
  python3 throughput.py --rate 20000 --duration 30 --qos 0 --mix BSM=80,SPAT=20
"""

import argparse
import collections
import multiprocessing as mp
import os
import pathlib
import queue
import random
import sys
import threading
import time

from brokerapi import Admin, BrokerUsers

try:
    import paho.mqtt.client as mqtt
    from paho.mqtt.packettypes import PacketTypes
    from paho.mqtt.properties import Properties
except ImportError:
    sys.exit("This script needs paho-mqtt 2.x: pip install 'paho-mqtt>=2,<3'")

if not hasattr(mqtt, "CallbackAPIVersion"):
    sys.exit("This script needs paho-mqtt 2.x, found an older version: pip install 'paho-mqtt>=2,<3'")

# DSRCmsgID values from SAE J2735
MESSAGE_IDS = {
    "MAP": 18, "SPAT": 19, "BSM": 20, "RTCM": 28, "SRM": 29, "SSM": 30,
    "TIM": 31, "PSM": 32, "RSM": 33, "SDSM": 41,
}
DEFAULT_MIX = "BSM=50,SPAT=20,PSM=10,MAP=5,TIM=5,SDSM=5,SRM=2,SSM=2,RSM=1"
GEOHASH_ALPHABET = "0123456789bcdefghjkmnpqrstuvwxyz"
TOPIC_PREFIX = "v1/g32"
REGIONAL_PREFIX = os.environ.get("REGIONAL_PREFIX") or "region/v1"
REGIONAL_REST = "Software/Application/bench/j2735/TIM"
PUBLISHER_ROLE, SUBSCRIBER_ROLE = "bench-publisher", "bench-subscriber"
PUBLISHER_USER, SUBSCRIBER_USER = "bench-pub", "bench-sub"
LATENCY_SAMPLES = 50_000  # per subscriber


# ---------------------------------------------------------------- inputs

def parse_args():
    env = os.environ.get
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("--broker-host", default=env("BROKER_HOST", "localhost"))
    p.add_argument("--broker-port", type=int, default=int(env("BROKER_PORT", "1883")))
    p.add_argument("--api-url", default=env("API_URL", "http://localhost:8080"), help="v2x-app-api base URL")
    p.add_argument("--admin-user", default=env("ADMIN_USER", "admin"), help="Keycloak user with ROLE_ADMIN")
    p.add_argument("--admin-pass", default=env("ADMIN_PASS", "12345"))
    p.add_argument("--rate", type=float, default=10_000, help="target messages per second, all publishers together")
    p.add_argument("--rate-tolerance", type=float, default=10,
                   help="fail when the achieved publish rate is more than this percentage below --rate plus --wide-rate "
                        "(default 10)")
    p.add_argument("--max-p99-ms", type=float,
                   help="fail when p99 publish-to-delivery latency is higher, in ms (default: no limit; needs MQTT 5). "
                        "At high rates use --monitors 0: a monitor's Python client falls behind on its own")
    p.add_argument("--duration", type=float, default=10, help="seconds of publishing")
    p.add_argument("--publishers", type=int, default=8, help="publisher processes (one MQTT client each)")
    p.add_argument("--area-subscribers", type=int, default=8, help="subscribers that each take one area")
    p.add_argument("--monitors", type=int, default=1, help="subscribers to v1/g32/#")
    p.add_argument("--areas", type=int, default=8, help="geohash areas (precision 5), at most 32")
    p.add_argument("--cells-per-area", type=int, default=8, help="geohash cells (precision 7) per area")
    p.add_argument("--geohash-base", default="dqcj", help="4-character geohash the areas sit in (default: Washington, DC)")
    p.add_argument("--mix", default=DEFAULT_MIX, help=f"message types and weights (default {DEFAULT_MIX})")
    p.add_argument("--sub-types", default="", help="types the area subscribers take, e.g. SPAT,MAP,TIM (default: all)")
    p.add_argument("--qos", type=int, choices=(0, 1, 2), default=1)
    p.add_argument("--mqtt-version", choices=("5", "3.1.1"), default="5", help="latency needs MQTT 5")
    p.add_argument("--inflight", type=int, default=1000, help="unacknowledged QoS 1/2 publishes per publisher")
    p.add_argument("--drain-timeout", type=float, default=15, help="seconds to wait for deliveries to stop changing")
    p.add_argument("--samples", default=str(pathlib.Path(__file__).resolve().parent / "j2735"), help="directory of *.hex messages")
    p.add_argument("--seed", type=int, default=2735)
    p.add_argument("--wide-rate", type=float, default=0,
                   help=f"wide-area TIMs per second to whole level-6 areas on {REGIONAL_PREFIX} (default 0)")
    p.add_argument("--grid", action="store_true",
                   help=f"area subscribers also take a 3x3 grid of level-7 cells on {REGIONAL_PREFIX}")
    p.add_argument("--keep", action="store_true", help="keep the bench roles and users afterwards")
    args = p.parse_args()
    if args.wide_rate < 0:
        p.error("--wide-rate must not be negative")
    if not 1 <= args.areas <= 32:
        p.error("--areas must be 1 to 32")
    if len(args.geohash_base) != 4 or any(c not in GEOHASH_ALPHABET for c in args.geohash_base):
        p.error("--geohash-base must be 4 geohash characters")
    if args.publishers < 1 or args.rate <= 0 or args.duration <= 0:
        p.error("--publishers, --rate and --duration must be positive")
    if round(args.rate * args.duration / args.publishers) < 1:
        p.error("--rate and --duration are too low to give every publisher a message")
    if args.area_subscribers < 0 or args.monitors < 0 or args.area_subscribers + args.monitors < 1:
        p.error("--area-subscribers and --monitors must not be negative and must add up to at least 1")
    if not 0 <= args.rate_tolerance < 100:
        p.error("--rate-tolerance must be at least 0 and below 100")
    if args.max_p99_ms is not None and args.mqtt_version != "5":
        p.error("--max-p99-ms needs --mqtt-version 5")
    return args


def load_samples(directory):
    """{type: [payload bytes, ...]} from <TYPE>_*.hex files, checking each messageId."""
    samples = collections.defaultdict(list)
    for path in sorted(pathlib.Path(directory).glob("*.hex")):
        name = path.stem.split("_")[0].rstrip("0123456789").upper()
        if name not in MESSAGE_IDS:
            sys.exit(f"{path.name}: unknown message type {name}")
        data = bytes.fromhex("".join(path.read_text().split()))
        # UPER MessageFrame: one extension bit, then a 15-bit messageId
        message_id = int.from_bytes(data[:2], "big") & 0x7FFF
        if message_id != MESSAGE_IDS[name]:
            sys.exit(f"{path.name}: messageId {message_id}, expected {MESSAGE_IDS[name]} for {name}")
        samples[name].append(data)
    if not samples:
        sys.exit(f"no *.hex messages in {directory}")
    return dict(samples)


def parse_mix(text, samples):
    mix = {}
    for item in filter(None, (part.strip() for part in text.split(","))):
        name, _, weight = item.partition("=")
        name = name.strip().upper()
        if name not in samples:
            sys.exit(f"--mix: no sample message for {name} (have {', '.join(sorted(samples))})")
        mix[name] = float(weight or 1)
    if not mix or sum(mix.values()) <= 0:
        sys.exit("--mix needs at least one type with a positive weight")
    return mix


# ---------------------------------------------------------------- topics

def geohash_path(geohash):
    return "/".join(geohash)


def topic_for(cell, name):
    return f"{TOPIC_PREFIX}/{geohash_path(cell)}/{MESSAGE_IDS[name]}"


def matches(topic_filter, topic):
    """MQTT matching, plus the broker's wide-area rule: a level-6 area on the
    regional prefix also reaches the subscribers of its level-7 and level-8 cells."""
    f, t = topic_filter.split("/"), topic.split("/")
    if mqtt_matches(f, t):
        return True
    if not topic.startswith(REGIONAL_PREFIX + "/"):
        return False
    end = REGIONAL_PREFIX.count("/") + 1 + 6
    cells = [level if level == "+" or (len(level) == 1 and level in GEOHASH_ALPHABET) else None
             for level in f[end:end + 2]]
    return any(None not in cells[:n] and len(cells) >= n and mqtt_matches(f, t[:end] + cells[:n] + t[end:])
               for n in (1, 2))


def mqtt_matches(f, t):
    for i, part in enumerate(f):
        if part == "#":
            return True
        if i >= len(t) or part not in ("+", t[i]):
            return False
    return len(f) == len(t)


def build_layout(args):
    """Areas, cells, and the subscribers' filters."""
    rng = random.Random(args.seed)
    areas = rng.sample([args.geohash_base + c for c in GEOHASH_ALPHABET], args.areas)
    cells = sorted({a + rng.choice(GEOHASH_ALPHABET) + rng.choice(GEOHASH_ALPHABET)
                    for a in areas for _ in range(args.cells_per_area)})
    sub_types = [t.strip().upper() for t in args.sub_types.split(",") if t.strip()]
    for t in sub_types:
        if t not in MESSAGE_IDS:
            sys.exit(f"--sub-types: unknown type {t}")
    # One level-6 regional area inside each area, for wide-area TIMs and grids
    wide_areas = [a + rng.choice(GEOHASH_ALPHABET) for a in areas]
    regional = args.wide_rate > 0 or args.grid
    subscribers = []
    for i in range(args.area_subscribers):
        area = areas[i % len(areas)]
        base = f"{TOPIC_PREFIX}/{geohash_path(area)}/+/+"
        filters = [f"{base}/{MESSAGE_IDS[t]}" for t in sub_types] or [f"{base}/+"]
        if args.grid:
            start = rng.randrange(len(GEOHASH_ALPHABET))
            grid = [GEOHASH_ALPHABET[(start + k) % len(GEOHASH_ALPHABET)] for k in range(9)]
            wide_area = geohash_path(wide_areas[i % len(wide_areas)])
            filters += [f"{REGIONAL_PREFIX}/{wide_area}/{c}/+/#" for c in grid]
        subscribers.append({"name": f"area-{i}", "group": "area", "filters": filters})
    for i in range(args.monitors):
        filters = [f"{TOPIC_PREFIX}/#"] + ([f"{REGIONAL_PREFIX}/#"] if regional else [])
        subscribers.append({"name": f"monitor-{i}", "group": "monitor", "filters": filters})
    return areas, cells, subscribers, wide_areas


def build_plan(args, mix, samples, cells, index, size=8192):
    """A repeating list of (topic, payload, type) for one publisher, drawn by weight."""
    rng = random.Random(args.seed * 1000 + index)
    names = list(mix)
    weights = [mix[n] for n in names]
    plan = []
    for name in rng.choices(names, weights, k=size):
        plan.append((topic_for(rng.choice(cells), name), rng.choice(samples[name]), name))
    return plan


def build_wide_plan(args, samples, wide_areas):
    """Wide-area TIMs, one level-6 area after another."""
    rng = random.Random(args.seed * 1000 + 999)
    return [(f"{REGIONAL_PREFIX}/{geohash_path(a)}/{REGIONAL_REST}", rng.choice(samples["TIM"]), "TIM wide")
            for a in wide_areas]


# ---------------------------------------------------------------- admin API

def set_up_bench_users(admin, users):
    """Creates the roles and users, and returns the users' broker tokens."""
    admin.broker("POST", "/roles", {
        "name": PUBLISHER_ROLE, "description": "throughput.py: publish J2735 on v1/g32",
        "rules": [{"topicFilter": f"{TOPIC_PREFIX}/#", "action": "PUBLISH"},
                  {"topicFilter": f"{REGIONAL_PREFIX}/#", "action": "PUBLISH"}]})
    admin.broker("POST", "/roles", {
        "name": SUBSCRIBER_ROLE, "description": "throughput.py: subscribe to v1/g32",
        "rules": [{"topicFilter": f"{TOPIC_PREFIX}/#", "action": "SUBSCRIBE"},
                  {"topicFilter": f"{REGIONAL_PREFIX}/#", "action": "SUBSCRIBE"}]})
    users.create({PUBLISHER_USER: [PUBLISHER_ROLE], SUBSCRIBER_USER: [SUBSCRIBER_ROLE]})
    return {user: users.login(user).token for user in (PUBLISHER_USER, SUBSCRIBER_USER)}


def remove_bench_users(admin, users):
    users.remove([PUBLISHER_USER, SUBSCRIBER_USER], [PUBLISHER_ROLE, SUBSCRIBER_ROLE])
    for role in (PUBLISHER_ROLE, SUBSCRIBER_ROLE):
        admin.delete_quietly(f"/roles/{role}")


# ---------------------------------------------------------------- MQTT clients

def connect(client_id, cfg, username, token):
    v5 = cfg["mqtt_version"] == "5"
    kwargs = {} if v5 else {"clean_session": True}
    client = mqtt.Client(mqtt.CallbackAPIVersion.VERSION2, client_id=client_id,
                         protocol=mqtt.MQTTv5 if v5 else mqtt.MQTTv311, **kwargs)
    client.username_pw_set(username, token)
    client.max_inflight_messages_set(cfg["inflight"])
    client.max_queued_messages_set(0)
    ready, outcome = threading.Event(), {}

    def on_connect(c, userdata, flags, reason_code, properties):
        outcome["rc"] = reason_code
        ready.set()

    client.on_connect = on_connect
    if v5:
        client.connect(cfg["host"], cfg["port"], keepalive=60, clean_start=True)
    else:
        client.connect(cfg["host"], cfg["port"], keepalive=60)
    client.loop_start()
    if not ready.wait(15):
        raise RuntimeError(f"{client_id}: no CONNACK within 15 s")
    if outcome["rc"].is_failure:
        raise RuntimeError(f"{client_id}: connection refused: {outcome['rc']}")
    return client


def publisher(index, cfg, plan, count, start_at, results):
    sent = errors = 0
    acked = [0]
    counts = collections.Counter()
    by_type = collections.Counter()
    payload_bytes = 0
    try:
        client = connect(f"bench-pub-{index}", cfg, PUBLISHER_USER, cfg["pub_token"])
    except Exception as e:  # report instead of crashing the run
        results.put({"kind": "pub", "index": index, "error": str(e)})
        return
    client.on_publish = lambda c, u, mid, rc, props: acked.__setitem__(0, acked[0] + 1)
    v5 = cfg["mqtt_version"] == "5"
    rate = cfg["rate_per_publisher"]
    # Logging in takes a while, so publishing starts only once every publisher is connected
    results.put({"kind": "ready"})
    while not 0 < start_at.value <= time.time():
        time.sleep(0.001)
    start, start_wall = time.monotonic(), time.time()
    for i in range(count):
        delay = start + i / rate - time.monotonic()
        if delay > 0.0005:
            time.sleep(delay)
        topic, payload, name = plan[i % len(plan)]
        props = None
        if v5:
            props = Properties(PacketTypes.PUBLISH)
            props.UserProperty = [("sent-ns", str(time.time_ns())), ("message-id", f"{index}:{i}")]
        else:
            # MQTT 3 has no user properties. Strip this test header before validating the sample.
            payload = index.to_bytes(4, "big") + i.to_bytes(8, "big") + payload
        sample_size = len(payload) if v5 else len(payload) - 12
        info = client.publish(topic, payload, cfg["qos"], properties=props)
        if info.rc != mqtt.MQTT_ERR_SUCCESS:
            errors += 1
            # The client keeps a QoS 1/2 message it can't send and publishes it after reconnecting
            if not cfg["qos"] or info.rc != mqtt.MQTT_ERR_NO_CONN:
                continue
        sent += 1
        counts[topic] += 1
        by_type[name] += 1
        payload_bytes += sample_size
    # Wait until every message is written (QoS 0) or acknowledged (QoS 1/2). This
    # counts as publishing time: the client queues what the broker can't take yet.
    deadline = time.monotonic() + 60
    while acked[0] < sent and time.monotonic() < deadline:
        time.sleep(0.01)
    end_wall = time.time()
    client.disconnect()
    client.loop_stop()
    results.put({"kind": "pub", "index": index, "sent": sent, "errors": errors, "unacked": sent - acked[0],
                 "start": start_wall, "end": end_wall, "counts": dict(counts), "by_type": dict(by_type),
                 "bytes": payload_bytes})


def delivery_identity(payload, props, version):
    if version == "5":
        return props.get("message-id"), payload
    if len(payload) < 12:
        return None, payload
    return payload[:12], payload[12:]


def sample_latency(latencies, rng, seen, sent_ns):
    ms = (time.time_ns() - sent_ns) / 1e6
    if len(latencies) < LATENCY_SAMPLES:
        latencies.append(ms)
    else:
        j = rng.randrange(seen)
        if j < LATENCY_SAMPLES:
            latencies[j] = ms


def subscriber(spec, cfg, valid, counter, ready, stop, results):
    rng = random.Random(spec["name"])
    state = {"bad_payload": 0, "seen": 0, "sub_error": None}
    latencies = []

    identities = set()

    def on_message(c, userdata, msg):
        counter.value += 1
        props = dict(getattr(getattr(msg, "properties", None), "UserProperty", None) or [])
        identity, payload = delivery_identity(msg.payload, props, cfg["mqtt_version"])
        if not identity or identity in identities:
            state["sub_error"] = "missing or duplicate publisher/sequence ID"
        identities.add(identity)
        if payload not in valid.get(msg.topic.rsplit("/", 1)[-1], ()):
            state["bad_payload"] += 1
        if "sent-ns" in props:
            state["seen"] += 1
            sample_latency(latencies, rng, state["seen"], int(props["sent-ns"]))

    def on_subscribe(c, userdata, mid, reason_codes, properties):
        failed = [str(rc) for rc in reason_codes if rc.is_failure]
        if failed:
            state["sub_error"] = f"subscription refused: {', '.join(failed)}"
        ready.set()

    try:
        client = connect(f"bench-{spec['name']}", cfg, SUBSCRIBER_USER, cfg["sub_token"])
    except Exception as e:
        results.put({"kind": "sub", "name": spec["name"], "error": str(e)})
        ready.set()
        return
    client.on_message = on_message
    client.on_subscribe = on_subscribe
    client.subscribe([(f, cfg["qos"]) for f in spec["filters"]])
    stop.wait()
    client.disconnect()
    client.loop_stop()
    results.put({"kind": "sub", "name": spec["name"], "error": state["sub_error"],
                 "received": counter.value, "bad_payload": state["bad_payload"], "latencies": latencies})


# ---------------------------------------------------------------- report

def percentile(sorted_values, p):
    if not sorted_values:
        return float("nan")
    k = min(len(sorted_values) - 1, max(0, round(p / 100 * (len(sorted_values) - 1))))
    return sorted_values[k]


def status_counters(admin):
    try:
        status = admin.broker("GET", "/status") or {}
    except RuntimeError:
        return {}
    return {k: v for k, v in status.items() if k.startswith(("messages", "bytes"))}


def start_subscribers(subs, cfg, valid, stop, results, failures):
    sub_procs, counters, readies = [], [], []
    for spec in subs:
        counter, ready = mp.Value("q", 0, lock=False), mp.Event()
        proc = mp.Process(target=subscriber, args=(spec, cfg, valid, counter, ready, stop, results), daemon=True)
        proc.start()
        sub_procs.append(proc)
        counters.append(counter)
        readies.append(ready)
    for ready in readies:
        if not ready.wait(20):
            failures.append("a subscriber did not subscribe within 20 s")
            break
    return sub_procs, counters


def collect_publishers(pub_procs, start_at, results, args, pubs, subs_out, failures):
    for proc in pub_procs:
        proc.start()
    connected = 0
    while len(pubs) < len(pub_procs):
        try:
            r = results.get(timeout=args.duration + 120)
        except queue.Empty:
            failures.append("publishers did not finish")
            break
        if r["kind"] == "ready":
            connected += 1
        elif r["kind"] == "pub":
            pubs.append(r)
        else:  # a subscriber that failed early
            subs_out[r["name"]] = r
        if not start_at.value and connected + len(pubs) == len(pub_procs):  # a refused publisher only reports
            start_at.value = time.time() + 0.1
    for proc in pub_procs:
        proc.join(5)


def drain_subscribers(counters, expected, args, stop, subs_out, sub_procs, results, failures):
    # Wait for every subscriber to have its messages, or for deliveries to stop changing
    last, last_change = None, time.time()
    while True:
        now_counts = [c.value for c in counters]
        if all(n >= e for n, e in zip(now_counts, expected)):
            break
        if now_counts != last:
            last, last_change = now_counts, time.time()
        elif time.time() - last_change > args.drain_timeout:
            break
        time.sleep(0.05)
    delivered_at = time.time()
    stop.set()
    while len(subs_out) < len(sub_procs):
        try:
            r = results.get(timeout=20)
        except queue.Empty:
            failures.append("a subscriber did not report")
            break
        if r["kind"] == "sub":
            subs_out[r["name"]] = r
    return delivered_at


def report_delivery(subs, expected, subs_out, failures, delivered_at, first_publish, have_publishes):
    total_expected = total_received = bad = 0
    latencies = collections.defaultdict(list)
    groups = collections.defaultdict(lambda: [0, 0, 0])
    for spec, exp in zip(subs, expected):
        r = subs_out.get(spec["name"], {})
        if r.get("error"):
            failures.append(f"{spec['name']}: {r['error']}")
        got = r.get("received", 0)
        bad += r.get("bad_payload", 0)
        latencies[spec["group"]].extend(r.get("latencies", []))
        g = groups[spec["group"]]
        g[0] += 1
        g[1] += got
        g[2] += exp
        total_expected += exp
        total_received += got
        if got != exp:
            failures.append(f"{spec['name']} ({', '.join(spec['filters'])}): received {got:,} of {exp:,}")
    if not total_expected:
        failures.append("no published message matched a subscriber")
    span = delivered_at - first_publish if have_publishes else 0.0
    print(f"\nDelivered {total_received:,} of {total_expected:,} expected messages in {span:.1f} s "
          f"({total_received / span if span > 0 else 0:,.0f} msg/s out)")
    for group, (n, got, exp) in groups.items():
        print(f"  {n} {group} subscriber(s): {got:,} of {exp:,}")
    if bad:
        failures.append(f"{bad:,} delivered payloads differed from the published bytes")
    else:
        print("  every payload arrived byte-for-byte")
    return latencies


def report_latency(latencies, v5, max_p99_ms, failures):
    if any(latencies.values()):
        print("\nLatency, publish to delivery (ms, sampled; includes time in the Python clients):")
        for group, values in latencies.items():
            values.sort()
            if values:
                print(f"  {group:<8} " + "  ".join(f"p{p} {percentile(values, p):7.2f}" for p in (50, 90, 95, 99))
                      + f"  max {values[-1]:7.2f}")
                p99 = percentile(values, 99)
                if max_p99_ms is not None and p99 > max_p99_ms:
                    failures.append(f"{group} p99 latency {p99:,.2f} ms is above --max-p99-ms {max_p99_ms:g}")
    elif v5:
        print("\nLatency: no samples")
        if max_p99_ms is not None:
            failures.append("no latency samples to check against --max-p99-ms")


def report_run(failures, args, subs, subs_out, delivered_at, before, after, expected, totals):
    sent, sent_bytes, errors, unacked, first_publish, last_publish, by_type = totals
    v5 = args.mqtt_version == "5"
    have_publishes = last_publish > 0
    pub_seconds = last_publish - first_publish if have_publishes else 0.0
    rate = sent / pub_seconds if pub_seconds else 0
    print(f"\nPublished {sent:,} messages ({sent_bytes / 1e6:.1f} MB of J2735 payload) in {pub_seconds:.1f} s: "
          f"{rate:,.0f} msg/s")
    for name in sorted(by_type, key=by_type.get, reverse=True):
        print(f"  {name:<5} {by_type[name]:>9,}  ({by_type[name] / max(sent, 1):5.1%})")
    if errors:
        failures.append(f"{errors:,} publishes failed in the client")
    if unacked:
        failures.append(f"{unacked:,} publishes were never written or acknowledged")
    target = args.rate + args.wide_rate
    if rate < target * (1 - args.rate_tolerance / 100):
        failures.append(f"published {rate:,.0f} msg/s, more than {args.rate_tolerance:g}% below the target {target:,.0f}")

    latencies = report_delivery(subs, expected, subs_out, failures, delivered_at, first_publish, have_publishes)
    report_latency(latencies, v5, args.max_p99_ms, failures)
    if before and after:
        print("\nBroker counters during the run: " + ", ".join(
            f"{k} +{after.get(k, 0) - before.get(k, 0):,}" for k in sorted(after)))
        dropped = after.get("messagesDropped", 0) - before.get("messagesDropped", 0)
        if dropped:
            failures.append(f"the broker dropped {dropped:,} messages")


def publisher_totals(pubs, failures):
    topic_counts = collections.Counter()
    by_type = collections.Counter()
    sent = sent_bytes = errors = unacked = 0
    first_publish, last_publish = float("inf"), 0.0
    for r in pubs:
        if r.get("error"):
            failures.append(f"publisher {r['index']}: {r['error']}")
            continue
        topic_counts.update(r["counts"])
        by_type.update(r["by_type"])
        sent += r["sent"]
        sent_bytes += r["bytes"]
        errors += r["errors"]
        unacked += r["unacked"]
        first_publish = min(first_publish, r["start"])
        last_publish = max(last_publish, r["end"])
    return topic_counts, (sent, sent_bytes, errors, unacked, first_publish, last_publish, by_type)


def main():
    args = parse_args()
    samples = load_samples(args.samples)
    mix = parse_mix(args.mix, samples)
    if args.wide_rate > 0 and "TIM" not in samples:
        sys.exit("--wide-rate needs a TIM sample in --samples")
    areas, cells, subs, wide_areas = build_layout(args)
    per_pub = round(args.rate * args.duration / args.publishers)

    print(f"Broker {args.broker_host}:{args.broker_port}, MQTT {args.mqtt_version}, QoS {args.qos}")
    print(f"Traffic: {per_pub * args.publishers:,} messages over {args.duration:g} s from {args.publishers} publishers "
          f"(target {args.rate:,.0f} msg/s), {len(cells)} cells in {len(areas)} areas around geohash {args.geohash_base}")
    print("Mix: " + ", ".join(f"{n} {w:g} ({MESSAGE_IDS[n]}, {'/'.join(str(len(s)) for s in samples[n])} B)"
                              for n, w in mix.items()))
    print(f"Subscribers: {args.area_subscribers} by area (e.g. {subs[0]['filters'][0] if subs else '-'}), "
          f"{args.monitors} monitor(s) on {TOPIC_PREFIX}/#")
    per_wide = round(args.wide_rate * args.duration)
    if per_wide:
        print(f"Wide-area: {per_wide:,} TIMs at {args.wide_rate:g}/s to {len(wide_areas)} level-6 areas "
              f"(e.g. {build_wide_plan(args, samples, wide_areas)[0][0]})")
    if args.grid:
        print(f"Grids: each area subscriber also takes 9 level-7 cells (e.g. {subs[0]['filters'][-1] if subs else '-'})")

    admin = Admin(args.api_url, args.admin_user, args.admin_pass)
    users = BrokerUsers(args.api_url)
    failures = []
    pubs, subs_out = [], {}
    try:
        tokens = set_up_bench_users(admin, users)
        time.sleep(1.5)  # the broker reloads within a second of a configuration change
        before = status_counters(admin)
        cfg = {"host": args.broker_host, "port": args.broker_port, "qos": args.qos, "mqtt_version": args.mqtt_version,
               "inflight": args.inflight, "pub_token": tokens[PUBLISHER_USER],
               "sub_token": tokens[SUBSCRIBER_USER], "rate_per_publisher": args.rate / args.publishers}
        valid = {str(MESSAGE_IDS[n]): set(payloads) for n, payloads in samples.items()}
        valid["TIM"] = set(samples.get("TIM", ()))
        results = mp.Queue()
        stop = mp.Event()

        sub_procs, counters = start_subscribers(subs, cfg, valid, stop, results, failures)
        start_at = mp.Value("d", 0.0)  # set once every publisher is connected
        pub_procs = [mp.Process(target=publisher, daemon=True,
                                args=(i, cfg, build_plan(args, mix, samples, cells, i), per_pub, start_at, results))
                     for i in range(args.publishers)]
        if per_wide:
            wide_cfg = dict(cfg, rate_per_publisher=args.wide_rate)
            pub_procs.append(mp.Process(target=publisher, daemon=True, args=(
                args.publishers, wide_cfg, build_wide_plan(args, samples, wide_areas), per_wide, start_at, results)))
        collect_publishers(pub_procs, start_at, results, args, pubs, subs_out, failures)
        topic_counts, totals = publisher_totals(pubs, failures)
        expected = [sum(n for topic, n in topic_counts.items() if any(matches(f, topic) for f in s["filters"]))
                    for s in subs]

        delivered_at = drain_subscribers(counters, expected, args, stop, subs_out, sub_procs, results, failures)
        after = status_counters(admin)
    finally:
        if not args.keep:
            remove_bench_users(admin, users)

    report_run(failures, args, subs, subs_out, delivered_at, before, after, expected, totals)
    print()
    if failures:
        for f in failures:
            print(f"FAIL {f}")
        return 1
    print("PASS every subscriber received every matching message")
    return 0


if __name__ == "__main__":
    sys.exit(main())
