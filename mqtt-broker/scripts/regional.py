#!/usr/bin/env python3
"""End-to-end checks for Regional wide-area publishing.

Regional topics carry the geohash as one level per character after a prefix. A
publish to a shorter geohash covers a whole level-6 or level-7 area, and the
broker delivers it to clients subscribed to any cell inside, once per client, on
the published topic. This script checks that with real clients on MQTT 5 and
3.1.1:

  - routing to 3x3 level-7 grids, single cells and wider subscriptions;
  - ACL rules for areas, and invalid topics refused;
  - retained wide-area messages, sent once per session as a client moves;
  - persistent sessions that receive wide-area messages while offline;
  - the same routing for clients on the TLS listener;
  - with --phase before-restart / after-restart (08-regional-restart.sh), a
    broker restart with retained messages.

The broker must have the prefix in MQTT_BROKER_REGIONAL_PREFIXES, and the default
precisions (6 to 8). Set REGIONAL_PREFIX if it isn't region/v1.

It makes its own broker roles and Keycloak users (reg-*), logs in with their
broker tokens, and removes them, and the retained messages it published, at the
end. brokerapi.py lists the Keycloak settings that it reads from the environment.
Payloads are the J2735 TIM and BSM samples in j2735/.

Needs Python 3.9+ and paho-mqtt 2.x. 07-regional.sh runs it in a python
container on the compose network.

  export KEYCLOAK_URL=http://localhost:8084 KEYCLOAK_ADMIN_PASSWORD=...
  python3 regional.py --broker-host localhost --api-url http://localhost:8080 --ca-file certs/server.pem
"""

import argparse
import os
import pathlib
import sys
import threading
import time
import urllib.parse

import paho.mqtt.client as mqtt
from paho.mqtt.packettypes import PacketTypes
from paho.mqtt.properties import Properties

from brokerapi import Admin, BrokerUsers

NAMESPACE = os.environ.get("REGIONAL_PREFIX") or "region/v1"
AREA6 = f"{NAMESPACE}/d/q/c/j/9/p/"        # the level-6 area dqcj9p (Washington, DC)
OTHER6 = f"{NAMESPACE}/d/q/c/j/9/q/"       # a neighbouring level-6 area
REST = "Software/Application/v2x/j2735/TIM"
GRID = "wxyz0123r"                          # nine level-7 cells around "x"
SETTLE = 0.6                                # seconds to wait for deliveries
VERSIONS = {"5": mqtt.MQTTv5, "3.1.1": mqtt.MQTTv311}

ROLES = {
    "reg-publisher": [{"topicFilter": f"{NAMESPACE}/#", "action": "PUBLISH"}],
    "reg-reader": [{"topicFilter": f"{NAMESPACE}/#", "action": "SUBSCRIBE"}],
    "reg-cell-reader": [{"topicFilter": f"{AREA6}x/+/#", "action": "SUBSCRIBE"}],
    "reg-denied": [{"topicFilter": f"{NAMESPACE}/#", "action": "ALL"},
                   {"topicFilter": f"{AREA6}Software/#", "action": "SUBSCRIBE", "permission": "DENY"},
                   {"topicFilter": f"{AREA6}x/y/#", "action": "PUBLISH", "permission": "DENY"}],
    "reg-cell-publisher": [{"topicFilter": f"{AREA6}x/y/#", "action": "PUBLISH"}],
}
USERS = {  # username: role
    "reg-pub": "reg-publisher",
    "reg-sub": "reg-reader",
    "reg-cell": "reg-cell-reader",
    "reg-denied": "reg-denied",
    "reg-cellpub": "reg-cell-publisher",
}
RETAINED = [  # every topic the script publishes a retained message to
    f"{AREA6}{REST}/1001",
    f"{AREA6}x/{REST}/1002",
    f"{AREA6}{REST}/restart",
]

TOKENS = {}  # username: broker token
failures = []


def check(name, ok, detail=""):
    if ok:
        print(f"  \033[32mPASS\033[0m {name}")
    else:
        print(f"  \033[31mFAIL\033[0m {name}{': ' + detail if detail else ''}")
        failures.append(name)


def section(title):
    print(f"\n\033[1m== {title}\033[0m")


def env(name, default):
    return os.environ.get(name, default)


def sample(name):
    path = pathlib.Path(__file__).resolve().parent / "j2735" / f"{name}.hex"
    return bytes.fromhex(path.read_text().strip())


# ---------------------------------------------------------------- set-up

def set_up(admin, users):
    remove(admin, users)
    for role, rules in ROLES.items():
        admin.broker("POST", "/roles", {"name": role, "description": "regional.py", "rules": rules})
    users.create({user: [role] for user, role in USERS.items()})
    time.sleep(1.5)  # the broker reloads its configuration


def remove(admin, users):
    users.remove(USERS, ROLES)
    for role in ROLES:
        admin.delete_quietly(f"/roles/{role}")
    for topic in RETAINED:
        admin.delete_quietly(f"/retained-messages?{urllib.parse.urlencode({'topic': topic})}")


# ---------------------------------------------------------------- MQTT clients

class Client:
    """An MQTT client that records what it receives. version is "5" or "3.1.1".
    persistent keeps the session after disconnecting (clean start off, and a
    session expiry interval on MQTT 5)."""

    def __init__(self, cfg, client_id, user, version="5", persistent=False, tls=False):
        self.id, self.version = client_id, version
        self.lock = threading.Lock()
        self.received = []
        self.acks, self.subacks, self.events = {}, {}, {}
        self.disconnected = threading.Event()
        v5 = version == "5"
        kwargs = {} if v5 else {"clean_session": not persistent}
        self.c = mqtt.Client(mqtt.CallbackAPIVersion.VERSION2, client_id=client_id,
                             protocol=VERSIONS[version], **kwargs)
        port = cfg["port"]
        self.c.username_pw_set(user, TOKENS[user])
        if tls:
            self.c.tls_set(ca_certs=cfg["ca_file"])
            port = cfg["tls_port"]
        connected, outcome = threading.Event(), {}

        def on_connect(c, userdata, flags, reason_code, properties):
            outcome["rc"], outcome["present"] = reason_code, flags.session_present
            connected.set()

        def on_disconnect(c, userdata, flags, reason_code, properties):
            self.disconnected.set()
            connected.set()

        def on_message(c, userdata, msg):
            with self.lock:
                self.received.append((msg.topic, bytes(msg.payload), bool(msg.retain)))

        def on_subscribe(c, userdata, mid, reason_codes, properties):
            self.subacks[mid] = reason_codes
            self.events.setdefault(mid, threading.Event()).set()

        def on_publish(c, userdata, mid, reason_code, properties):
            self.acks[mid] = reason_code
            self.events.setdefault(mid, threading.Event()).set()

        self.c.on_connect, self.c.on_disconnect, self.c.on_message = on_connect, on_disconnect, on_message
        self.c.on_subscribe, self.c.on_publish = on_subscribe, on_publish
        if v5:
            props = None
            if persistent:
                props = Properties(PacketTypes.CONNECT)
                props.SessionExpiryInterval = 3600
            self.c.connect(cfg["host"], port, keepalive=30, clean_start=not persistent, properties=props)
        else:
            self.c.connect(cfg["host"], port, keepalive=30)
        self.c.loop_start()
        if not connected.wait(10) or "rc" not in outcome or outcome["rc"].is_failure:
            self.c.loop_stop()
            raise RuntimeError(f"{client_id}: connection failed: {outcome.get('rc', 'disconnected')}")
        self.session_present = outcome["present"]

    def _wait(self, mid, timeout=10):
        ev = self.events.setdefault(mid, threading.Event())
        if not ev.wait(timeout):
            raise RuntimeError(f"{self.id}: no acknowledgement for message {mid}")

    def subscribe(self, *filters):
        qos = mqtt.SubscribeOptions(qos=1) if self.version == "5" else 1
        _, mid = self.c.subscribe([(f, qos) for f in filters])
        self._wait(mid)
        refused = [f"{f} ({rc})" for f, rc in zip(filters, self.subacks[mid]) if rc.is_failure]
        if refused:
            raise RuntimeError(f"{self.id}: subscriptions refused: {', '.join(refused)}")

    def publish(self, topic, payload, retain=False, expect_ack=True):
        """Publishes at QoS 1 and returns the PUBACK reason code, or None when
        the broker disconnected the client instead (MQTT 3 refusals)."""
        info = self.c.publish(topic, payload, qos=1, retain=retain)
        if not expect_ack:
            return None
        ev = self.events.setdefault(info.mid, threading.Event())
        deadline = time.monotonic() + 10
        while not ev.wait(0.1):
            if self.disconnected.is_set():
                return None
            if time.monotonic() > deadline:
                raise RuntimeError(f"{self.id}: no acknowledgement for {topic}")
        return self.acks[info.mid]

    def take(self):
        time.sleep(SETTLE)
        with self.lock:
            out, self.received = self.received, []
        return out

    def close(self):
        self.c.disconnect()
        self.c.loop_stop()


def expect(name, client, topics, payload=None):
    got = client.take()
    got_topics = sorted(t for t, _, _ in got)
    ok = got_topics == sorted(topics) and (payload is None or all(p == payload for _, p, _ in got))
    check(name, ok, f"received {got_topics}" + ("" if ok or payload is None else " (payload differs)"))


class Clients:
    """Closes every client it made."""

    def __init__(self, cfg, version):
        self.cfg, self.version, self.all = cfg, version, []
        self.tag = "v5" if version == "5" else "v311"

    def __call__(self, name, user=None, **kw):
        kw.setdefault("version", self.version)
        c = Client(self.cfg, f"{name}-{self.tag}", user, **kw)
        self.all.append(c)
        return c

    def close(self):
        for c in self.all:
            try:
                c.close()
            except Exception:
                pass


# ---------------------------------------------------------------- checks

def live_routing(cfg, version, tim, bsm):
    section(f"Live wide-area publishes (MQTT {version})")
    clients = Clients(cfg, version)
    try:
        pub = clients("reg-pub-1", "reg-pub")
        grid = clients("reg-grid", "reg-sub")
        grid.subscribe(*[f"{AREA6}{c}/+/#" for c in GRID])
        cell = clients("reg-cell8", "reg-sub")
        cell.subscribe(f"{AREA6}x/y/#")
        wildcard = clients("reg-wildcard", "reg-sub")
        wildcard.subscribe(f"{AREA6}+/+/#")
        monitor = clients("reg-monitor", "reg-sub")
        monitor.subscribe(f"{NAMESPACE}/#", f"{AREA6}x/y/#")
        outside = clients("reg-outside", "reg-sub")
        outside.subscribe(f"{OTHER6}x/+/#")
        acl_cell = clients("reg-acl-cell", "reg-cell")
        acl_cell.subscribe(f"{AREA6}x/+/#")
        denied = clients("reg-denied-1", "reg-denied")
        denied.subscribe(f"{AREA6}x/+/#")

        t6 = f"{AREA6}{REST}/live6"
        rc = pub.publish(t6, tim)
        check("level-6 wide publish accepted", rc is not None and not rc.is_failure, str(rc))
        expect("3x3 level-7 grid gets one copy, on the published topic", grid, [t6], tim)
        expect("level-8 cell subscriber gets it", cell, [t6], tim)
        expect("+/+ subscriber gets it once", wildcard, [t6])
        expect("monitor with two matching filters gets one copy", monitor, [t6])
        expect("subscriber in another area gets nothing", outside, [])
        expect("role allowing only some cells of the area still receives it", acl_cell, [t6])
        expect("role with a DENY on the area's topic receives nothing", denied, [])

        t7 = f"{AREA6}x/{REST}/live7"
        pub.publish(t7, tim)
        expect("level-7 wide publish reaches the grid", grid, [t7])
        expect("level-7 wide publish reaches a level-8 cell inside", cell, [t7])
        expect("level-7 wide publish reaches +/+", wildcard, [t7])
        expect("level-7 wide publish: other area gets nothing", outside, [])
        expect("level-7 wide publish: the DENY on the level-6 topic doesn't apply", denied, [t7])
        t7q = f"{AREA6}q/{REST}/live7q"
        pub.publish(t7q, tim)
        expect("level-7 area outside the grid: grid gets nothing", grid, [])
        expect("level-7 area outside the cell: cell gets nothing", cell, [])
        expect("level-7 area: +/+ still gets it", wildcard, [t7q])

        b = f"{AREA6}x/y/Vehicle/PassengerCar/v2x/j2735/BSM"
        pub.publish(b, bsm)
        expect("ordinary cell publish: grid gets it once", grid, [b], bsm)
        expect("ordinary cell publish: other area gets nothing", outside, [])
        for c in (cell, wildcard, monitor, acl_cell):
            c.take()

        section(f"Invalid regional topics and publish rules (MQTT {version})")
        for topic, why in [
            (f"{AREA6}X/{REST}", "uppercase geohash character"),
            (f"{NAMESPACE}/d/q/c/j/9/{REST}", "area larger than level 6"),
            (f"{AREA6}x/y/z/{REST}", "geohash longer than a cell"),
            (f"{AREA6}a/y/{REST}", "'a' is not a geohash character"),
        ]:
            rc = pub.publish(topic, tim)
            if version == "5":
                check(f"refused with 0x90 ({why})", rc is not None and rc.value == 0x90, str(rc))
            else:
                check(f"acknowledged and dropped, as MQTT 3 can't refuse ({why})", rc is not None, str(rc))
        expect("refused publishes are not delivered", monitor, [])

        cellpub = clients("reg-cellpub-1", "reg-cellpub")
        rc = cellpub.publish(f"{AREA6}{REST}/denied", tim)
        if version == "5":
            check("publishing to an area needs a rule for the whole area (0x87)", rc is not None and rc.value == 0x87, str(rc))
        else:
            check("publishing to an area without a rule disconnects an MQTT 3 client",
                  rc is None and cellpub.disconnected.is_set(), str(rc))
            cellpub = clients("reg-cellpub-2", "reg-cellpub")
        rc = cellpub.publish(f"{AREA6}x/y/{REST}/allowed", tim)
        check("the same user may publish to its own cell", rc is not None and not rc.is_failure, str(rc))
        expect("only the allowed cell publish is delivered", cell, [f"{AREA6}x/y/{REST}/allowed"])

        denied.publish(f"{AREA6}{REST}/denied", tim)
        expect("a DENY on publishing to one cell blocks publishing to its area", cell, [])
    finally:
        clients.close()


def retained(cfg, admin, version, tim):
    section(f"Retained wide-area messages (MQTT {version})")
    clients = Clients(cfg, version)
    try:
        pub = clients("reg-pub-2", "reg-pub")
        t6, t7, _ = RETAINED
        pub.publish(t6, tim, retain=True)
        time.sleep(0.3)
        check("retained wide-area message listed by the admin API", t6 in admin.retained_topics(f"{NAMESPACE}/#"))

        car = clients("reg-car", "reg-sub")
        car.subscribe(*[f"{AREA6}{c}/+/#" for c in GRID])
        expect("new 3x3 subscription gets it once", car, [t6], tim)
        car.subscribe(f"{AREA6}4/+/#", f"{AREA6}5/+/#", f"{AREA6}6/+/#")
        expect("moving to new cells in the area doesn't send it again", car, [])

        pub.publish(t6, tim + b"\x00", retain=True)
        expect("an updated message is delivered live", car, [t6])
        car.subscribe(f"{AREA6}7/+/#")
        expect("and not sent again on the next move", car, [])

        car.close()
        car = clients("reg-car", "reg-sub")
        car.subscribe(*[f"{AREA6}{c}/+/#" for c in GRID])
        expect("after reconnecting it is sent once more", car, [t6])

        cell = clients("reg-cell8-r", "reg-sub")
        cell.subscribe(f"{AREA6}x/y/+/+/+/+/TIM/#")
        expect("a level-8 cell subscription gets it", cell, [t6])

        pub.publish(t7, tim, retain=True)
        car.take()
        denied = clients("reg-denied-r", "reg-denied")
        denied.subscribe(f"{AREA6}x/+/#")
        expect("a DENY on the area's topic blocks the retained message too", denied, [t7])
        cell2 = clients("reg-cell8-r2", "reg-sub")
        cell2.subscribe(f"{AREA6}x/z/#")
        expect("a cell gets both the level-6 and level-7 retained messages", cell2, [t6, t7])

        outside = clients("reg-outside-r", "reg-sub")
        outside.subscribe(f"{OTHER6}x/+/#")
        expect("a subscription outside the area gets nothing", outside, [])

        pub.publish(t6, b"", retain=True)
        pub.publish(t7, b"", retain=True)
        later = clients("reg-later", "reg-sub")
        later.subscribe(f"{AREA6}w/+/#")
        expect("an empty retained publish removes it", later, [])
    finally:
        clients.close()


def persistent_sessions(cfg, version, tim):
    section(f"Persistent sessions (MQTT {version})")
    clients = Clients(cfg, version)
    try:
        pub = clients("reg-pub-3", "reg-pub")
        car = clients("reg-persistent", "reg-sub", persistent=True)
        car.subscribe(*[f"{AREA6}{c}/+/#" for c in GRID])
        car.close()
        time.sleep(0.3)

        t6 = f"{AREA6}{REST}/offline"
        pub.publish(t6, tim)
        time.sleep(0.3)
        car = clients("reg-persistent", "reg-sub", persistent=True)
        check("the session was kept", car.session_present)
        expect("a wide-area message published while offline arrives on reconnect, once", car, [t6], tim)
        t7 = f"{AREA6}x/{REST}/online"
        pub.publish(t7, tim)
        expect("the resumed session keeps receiving wide-area messages", car, [t7])
    finally:
        clients.close()
        end_session(cfg, "reg-persistent", version)


def end_session(cfg, name, version):
    """Connects once with a clean start so the persistent session is dropped."""
    tag = "v5" if version == "5" else "v311"
    try:
        Client(cfg, f"{name}-{tag}", "reg-sub", version=version).close()
    except RuntimeError as e:
        print(f"  cleanup: {e}", file=sys.stderr)


def tls_routing(cfg, tim):
    section("Wide-area publishes over TLS")
    clients = Clients(cfg, "5")
    try:
        reader = clients("reg-tls-sub", "reg-sub", tls=True, version="3.1.1")
        reader.subscribe(*[f"{AREA6}{c}/+/#" for c in GRID])
        publisher = clients("reg-tls-pub", "reg-pub", tls=True)
        t6 = f"{AREA6}{REST}/tls"
        rc = publisher.publish(t6, tim)
        check("wide publish over TLS (MQTT 5) accepted", rc is not None and not rc.is_failure, str(rc))
        expect("and reaches a 3x3 grid over TLS (MQTT 3.1.1) once", reader, [t6], tim)
        rc = publisher.publish(f"{AREA6}X/{REST}", tim)
        check("invalid regional topics are refused over TLS too (0x90)", rc is not None and rc.value == 0x90, str(rc))
    except RuntimeError as e:
        check("TLS listener", False, f"{e} (the broker needs MQTT_BROKER_TLS_CERT_FILE, signed by --ca-file)")
    finally:
        clients.close()


def before_restart(cfg, tim):
    section("Before the broker restart")
    clients = Clients(cfg, "5")
    try:
        rc = clients("reg-pub-4", "reg-pub").publish(RETAINED[-1], tim, retain=True)
        check("retained wide-area message published", rc is not None and not rc.is_failure, str(rc))
    finally:
        clients.close()


def after_restart(cfg, tim):
    section("After the broker restart")
    clients = Clients(cfg, "5")
    try:
        t6 = RETAINED[-1]
        car = clients("reg-restart-new", "reg-sub")
        car.subscribe(*[f"{AREA6}{c}/+/#" for c in GRID])
        expect("retained wide-area message survived the restart and reaches a new 3x3 grid once", car, [t6], tim)

        pub = clients("reg-pub-5", "reg-pub")
        t_live = f"{AREA6}{REST}/after-restart"
        rc = pub.publish(t_live, tim)
        check("wide publish after the restart accepted", rc is not None and not rc.is_failure, str(rc))
        expect("live subscribers get it", car, [t_live])
        pub.publish(t6, b"", retain=True)
    finally:
        clients.close()


def parse_args():
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("--broker-host", default=env("BROKER_HOST", "localhost"))
    p.add_argument("--broker-port", type=int, default=int(env("BROKER_PORT", "1883")))
    p.add_argument("--tls-port", type=int, default=int(env("BROKER_TLS_PORT", "8883")))
    p.add_argument("--ca-file", default=env("CA_FILE", "/certs/server.pem"),
                   help="CA that signed the broker's certificate, or the certificate itself if self-signed")
    p.add_argument("--api-url", default=env("API_URL", "http://localhost:8080"), help="v2x-app-api base URL")
    p.add_argument("--admin-user", default=env("ADMIN_USER", "admin"), help="Keycloak user with ROLE_ADMIN")
    p.add_argument("--admin-pass", default=env("ADMIN_PASS", "12345"))
    p.add_argument("--versions", default="5,3.1.1", help="MQTT versions to run the checks with")
    p.add_argument("--no-tls", action="store_true", help="skip the TLS checks")
    p.add_argument("--phase", choices=("all", "before-restart", "after-restart"), default="all",
                   help="08-regional-restart.sh runs before-restart, restarts the broker, then after-restart")
    p.add_argument("--keep", action="store_true", help="keep the reg-* roles and users afterwards")
    args = p.parse_args()
    versions = [v.strip() for v in args.versions.split(",") if v.strip()]
    for v in versions:
        if v not in VERSIONS:
            p.error(f"--versions: unknown MQTT version {v}")

    return args, versions


def main():
    args, versions = parse_args()
    admin = Admin(args.api_url, args.admin_user, args.admin_pass)
    users = BrokerUsers(args.api_url)
    tim, bsm = sample("TIM_MF"), sample("BSM_MF")
    cfg = {"host": args.broker_host, "port": args.broker_port, "tls_port": args.tls_port, "ca_file": args.ca_file}
    keep = args.keep or args.phase == "before-restart"
    try:
        if args.phase != "after-restart":
            set_up(admin, users)
        TOKENS.update({user: users.login(user).token for user in USERS})
        if args.phase == "after-restart":
            after_restart(cfg, tim)
        elif args.phase == "before-restart":
            before_restart(cfg, tim)
        else:
            for v in versions:
                live_routing(cfg, v, tim, bsm)
                retained(cfg, admin, v, tim)
                persistent_sessions(cfg, v, tim)
            if not args.no_tls:
                tls_routing(cfg, tim)
    except RuntimeError as e:
        check("unexpected error", False, str(e))
    finally:
        if not keep:
            remove(admin, users)

    print()
    if failures:
        print(f"\033[31m{len(failures)} check(s) failed\033[0m")
        sys.exit(1)
    print("\033[32mAll regional checks passed\033[0m")


if __name__ == "__main__":
    main()
