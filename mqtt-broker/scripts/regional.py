#!/usr/bin/env python3
"""End-to-end checks for Regional wide-area publishing.

ETX-style regional topics carry the geohash as one level per character after
vzimp/1/Regional. A publish whose last geohash levels are "-" covers a whole
level-6 or level-7 area, and the broker delivers it to clients subscribed to
any cell inside, once per client, on the published topic. This script checks
that with real clients, along with the ACL rules for areas, invalid topics, and
retained wide-area messages (sent once per session as a client moves).

It makes its own broker roles and users (reg-*) through v2x-app-api's admin
endpoints and removes them, and the retained messages it published, at the
end. Payloads are the J2735 TIM and BSM samples in j2735/.

Needs Python 3.9+ and paho-mqtt 2.x. 07-regional.sh runs it in a python
container on the compose network.

  python3 regional.py --broker-host localhost --api-url http://localhost:8080
"""

import argparse
import json
import os
import pathlib
import secrets
import sys
import threading
import time
import urllib.error
import urllib.parse
import urllib.request

import paho.mqtt.client as mqtt

NAMESPACE = "vzimp/1/Regional"
AREA6 = f"{NAMESPACE}/d/q/c/j/9/p/"        # the level-6 area dqcj9p (Washington, DC)
OTHER6 = f"{NAMESPACE}/d/q/c/j/9/q/"       # a neighbouring level-6 area
REST = "Software/Application/v2x/j2735/TIM"
GRID = "wxyz0123r"                          # nine level-7 cells around "x"
SETTLE = 0.6                                # seconds to wait for deliveries

ROLES = {
    "reg-publisher": [{"topicFilter": f"{NAMESPACE}/#", "action": "PUBLISH"}],
    "reg-reader": [{"topicFilter": f"{NAMESPACE}/#", "action": "SUBSCRIBE"}],
    "reg-cell-reader": [{"topicFilter": f"{AREA6}x/+/#", "action": "SUBSCRIBE"}],
    "reg-other-reader": [{"topicFilter": f"{OTHER6}#", "action": "SUBSCRIBE"}],
    "reg-cell-publisher": [{"topicFilter": f"{AREA6}x/y/#", "action": "PUBLISH"}],
}
USERS = {
    "reg-pub": "reg-publisher",
    "reg-sub": "reg-reader",
    "reg-cell": "reg-cell-reader",
    "reg-other": "reg-other-reader",
    "reg-cellpub": "reg-cell-publisher",
}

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


# ---------------------------------------------------------------- admin API

class Admin:
    def __init__(self, api_url, user, password):
        self.base = api_url.rstrip("/")
        body = self._request("POST", f"{self.base}/auth/token", {"username": user, "password": password}, token=None)
        self.token = body.get("access_token") if isinstance(body, dict) else None
        if not self.token:
            sys.exit(f"no access token from {self.base}/auth/token: {body}")

    def _request(self, method, url, body=None, token="self"):
        data = json.dumps(body).encode() if body is not None else None
        req = urllib.request.Request(url, data=data, method=method)
        if data is not None:
            req.add_header("Content-Type", "application/json")
        if token == "self":
            req.add_header("Authorization", f"Bearer {self.token}")
        try:
            with urllib.request.urlopen(req, timeout=30) as resp:
                text = resp.read().decode()
                return json.loads(text) if text else None
        except urllib.error.HTTPError as e:
            raise RuntimeError(f"{method} {url}: HTTP {e.code} {e.read().decode()[:300]}") from None
        except urllib.error.URLError as e:
            sys.exit(f"{method} {url}: {e.reason}")

    def broker(self, method, path, body=None):
        return self._request(method, f"{self.base}/prd/v3/admin/broker{path}", body)

    def delete_quietly(self, path):
        try:
            self.broker("DELETE", path)
        except RuntimeError as e:
            if "HTTP 404" not in str(e):
                print(f"  cleanup: {e}", file=sys.stderr)

    def retained_topics(self, topic_filter):
        q = urllib.parse.urlencode({"filter": topic_filter, "limit": 10000})
        body = self.broker("GET", f"/retained-messages?{q}") or {}
        return [m["topic"] for m in body.get("messages", [])]


def set_up(admin):
    remove(admin)
    passwords = {u: secrets.token_urlsafe(24) for u in USERS}
    for role, rules in ROLES.items():
        admin.broker("POST", "/roles", {"name": role, "description": "regional.py", "rules": rules})
    for user, role in USERS.items():
        admin.broker("POST", "/users", {"username": user, "password": passwords[user],
                                        "roles": [role], "description": "regional.py"})
    return passwords


def remove(admin):
    for user in USERS:
        admin.delete_quietly(f"/users/{user}")
    for role in ROLES:
        admin.delete_quietly(f"/roles/{role}")
    for topic in admin.retained_topics(f"{NAMESPACE}/d/q/c/j/9/#"):
        admin.delete_quietly(f"/retained-messages?{urllib.parse.urlencode({'topic': topic})}")


# ---------------------------------------------------------------- MQTT clients

class Client:
    """An MQTT 5 client that records what it receives."""

    def __init__(self, cfg, client_id, user):
        self.id = client_id
        self.lock = threading.Lock()
        self.received = []
        self.acks = {}
        self.subacks = {}
        self.events = {}
        self.c = mqtt.Client(mqtt.CallbackAPIVersion.VERSION2, client_id=client_id, protocol=mqtt.MQTTv5)
        self.c.username_pw_set(user, cfg["passwords"][user])
        connected, outcome = threading.Event(), {}

        def on_connect(c, userdata, flags, reason_code, properties):
            outcome["rc"] = reason_code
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

        self.c.on_connect, self.c.on_message = on_connect, on_message
        self.c.on_subscribe, self.c.on_publish = on_subscribe, on_publish
        self.c.connect(cfg["host"], cfg["port"], keepalive=30, clean_start=True)
        self.c.loop_start()
        if not connected.wait(10) or outcome["rc"].is_failure:
            raise RuntimeError(f"{client_id}: connection failed: {outcome.get('rc')}")

    def _wait(self, mid):
        ev = self.events.setdefault(mid, threading.Event())
        if not ev.wait(10):
            raise RuntimeError(f"{self.id}: no acknowledgement for message {mid}")

    def subscribe(self, *filters):
        _, mid = self.c.subscribe([(f, mqtt.SubscribeOptions(qos=1)) for f in filters])
        self._wait(mid)
        refused = [f"{f} ({rc})" for f, rc in zip(filters, self.subacks[mid]) if rc.is_failure]
        if refused:
            raise RuntimeError(f"{self.id}: subscriptions refused: {', '.join(refused)}")

    def publish(self, topic, payload, retain=False):
        """Publishes at QoS 1 and returns the PUBACK reason code."""
        info = self.c.publish(topic, payload, qos=1, retain=retain)
        self._wait(info.mid)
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
    got_topics = [t for t, _, _ in got]
    ok = got_topics == topics and (payload is None or all(p == payload for _, p, _ in got))
    check(name, ok, f"received {got_topics}" + ("" if ok or payload is None else " (payload differs)"))


# ---------------------------------------------------------------- checks

def live_routing(cfg, tim, bsm):
    section("Live wide-area publishes")
    pub = Client(cfg, "reg-pub-1", "reg-pub")
    grid = Client(cfg, "reg-grid", "reg-sub")
    grid.subscribe(*[f"{AREA6}{c}/+/#" for c in GRID])
    cell = Client(cfg, "reg-cell8", "reg-sub")
    cell.subscribe(f"{AREA6}x/y/#")
    wildcard = Client(cfg, "reg-wildcard", "reg-sub")
    wildcard.subscribe(f"{AREA6}+/+/#")
    monitor = Client(cfg, "reg-monitor", "reg-sub")
    monitor.subscribe(f"{NAMESPACE}/#", f"{AREA6}x/y/#")
    outside = Client(cfg, "reg-outside", "reg-sub")
    outside.subscribe(f"{OTHER6}x/+/#")
    acl_cell = Client(cfg, "reg-acl-cell", "reg-cell")
    acl_cell.subscribe(f"{AREA6}x/+/#")
    acl_other = Client(cfg, "reg-acl-other", "reg-other")
    acl_other.subscribe(f"{OTHER6}#")
    clients = [pub, grid, cell, wildcard, monitor, outside, acl_cell, acl_other]
    try:
        t6 = f"{AREA6}-/-/{REST}/live6"
        rc = pub.publish(t6, tim)
        check("level-6 wide publish accepted", not rc.is_failure, str(rc))
        expect("3x3 level-7 grid gets one copy, on the published topic", grid, [t6], tim)
        expect("level-8 cell subscriber gets it", cell, [t6], tim)
        expect("+/+ subscriber gets it once", wildcard, [t6])
        expect("monitor with two matching filters gets one copy", monitor, [t6])
        expect("subscriber in another area gets nothing", outside, [])
        expect("role allowing only some cells of the area still receives it", acl_cell, [t6])
        expect("role for another area receives nothing", acl_other, [])

        t7 = f"{AREA6}x/-/{REST}/live7"
        pub.publish(t7, tim)
        expect("level-7 wide publish reaches the grid", grid, [t7])
        expect("level-7 wide publish reaches a level-8 cell inside", cell, [t7])
        expect("level-7 wide publish reaches +/+", wildcard, [t7])
        expect("level-7 wide publish: other area gets nothing", outside, [])
        pub_q = f"{AREA6}q/-/{REST}/live7q"
        pub.publish(pub_q, tim)
        expect("level-7 area outside the grid: grid gets nothing", grid, [])
        expect("level-7 area outside the cell: cell gets nothing", cell, [])
        expect("level-7 area: +/+ still gets it", wildcard, [pub_q])

        b = f"{AREA6}x/y/Vehicle/PassengerCar/v2x/j2735/BSM"
        pub.publish(b, bsm)
        expect("ordinary cell publish: grid gets it once", grid, [b], bsm)
        expect("ordinary cell publish: other area gets nothing", outside, [])
        for c in (cell, wildcard, monitor, acl_cell):
            c.take()

        section("Invalid regional topics and publish rules")
        for topic, why in [
            (f"{AREA6}-/y/{REST}", "'-' in the middle"),
            (f"{NAMESPACE}/d/q/c/j/9/-/-/-/{REST}", "area shorter than level 6"),
            (f"{AREA6}a/y/{REST}", "'a' is not a geohash character"),
        ]:
            rc = pub.publish(topic, tim)
            check(f"refused with 0x90 ({why})", rc.value == 0x90, str(rc))
        expect("refused publishes are not delivered", monitor, [])

        cellpub = Client(cfg, "reg-cellpub-1", "reg-cellpub")
        clients.append(cellpub)
        rc = cellpub.publish(f"{AREA6}-/-/{REST}/denied", tim)
        check("publishing to an area needs a rule for the whole area (0x87)", rc.value == 0x87, str(rc))
        rc = cellpub.publish(f"{AREA6}x/y/{REST}/allowed", tim)
        check("the same client may publish to its own cell", not rc.is_failure, str(rc))
        expect("only the allowed cell publish is delivered", cell, [f"{AREA6}x/y/{REST}/allowed"])
    finally:
        for c in clients:
            c.close()


def retained(cfg, admin, tim):
    section("Retained wide-area messages")
    pub = Client(cfg, "reg-pub-2", "reg-pub")
    clients = [pub]
    try:
        t6 = f"{AREA6}-/-/{REST}/1001"
        pub.publish(t6, tim, retain=True)
        time.sleep(0.3)
        check("retained wide-area message listed by the admin API", t6 in admin.retained_topics(f"{NAMESPACE}/#"))

        car = Client(cfg, "reg-car", "reg-sub")
        clients.append(car)
        car.subscribe(*[f"{AREA6}{c}/+/#" for c in GRID])
        expect("new 3x3 subscription gets it once", car, [t6], tim)
        car.subscribe(f"{AREA6}4/+/#", f"{AREA6}5/+/#", f"{AREA6}6/+/#")
        expect("moving to new cells in the area doesn't send it again", car, [])

        pub.publish(t6, tim + b"\x00", retain=True)
        expect("an updated message is delivered live", car, [t6])
        car.subscribe(f"{AREA6}7/+/#")
        expect("and not sent again on the next move", car, [])

        car.close()
        clients.remove(car)
        car = Client(cfg, "reg-car", "reg-sub")
        clients.append(car)
        car.subscribe(*[f"{AREA6}{c}/+/#" for c in GRID])
        expect("after reconnecting it is sent once more", car, [t6])

        cell = Client(cfg, "reg-cell8-r", "reg-sub")
        clients.append(cell)
        cell.subscribe(f"{AREA6}x/y/+/+/+/+/TIM/#")
        expect("a level-8 cell subscription gets it", cell, [t6])

        t7 = f"{AREA6}x/-/{REST}/1002"
        pub.publish(t7, tim, retain=True)
        car.take()
        cell2 = Client(cfg, "reg-cell8-r2", "reg-sub")
        clients.append(cell2)
        cell2.subscribe(f"{AREA6}x/z/#")
        got = sorted(t for t, _, _ in cell2.take())
        check("a cell gets both the level-6 and level-7 retained messages", got == sorted([t6, t7]), str(got))

        outside = Client(cfg, "reg-outside-r", "reg-sub")
        clients.append(outside)
        outside.subscribe(f"{OTHER6}x/+/#")
        expect("a subscription outside the area gets nothing", outside, [])

        pub.publish(t6, b"", retain=True)
        pub.publish(t7, b"", retain=True)
        later = Client(cfg, "reg-later", "reg-sub")
        clients.append(later)
        later.subscribe(f"{AREA6}w/+/#")
        expect("an empty retained publish removes it", later, [])
    finally:
        for c in clients:
            c.close()


def main():
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("--broker-host", default=env("BROKER_HOST", "localhost"))
    p.add_argument("--broker-port", type=int, default=int(env("BROKER_PORT", "1883")))
    p.add_argument("--api-url", default=env("API_URL", "http://localhost:8080"), help="v2x-app-api base URL")
    p.add_argument("--admin-user", default=env("ADMIN_USER", "admin"), help="Keycloak user with ROLE_ADMIN")
    p.add_argument("--admin-pass", default=env("ADMIN_PASS", "12345"))
    p.add_argument("--keep", action="store_true", help="keep the reg-* roles and users afterwards")
    args = p.parse_args()

    admin = Admin(args.api_url, args.admin_user, args.admin_pass)
    tim, bsm = sample("TIM_MF"), sample("BSM_MF")
    try:
        cfg = {"host": args.broker_host, "port": args.broker_port, "passwords": set_up(admin)}
        time.sleep(1.5)  # the broker reloads its configuration
        live_routing(cfg, tim, bsm)
        retained(cfg, admin, tim)
    except RuntimeError as e:
        check("unexpected error", False, str(e))
    finally:
        if not args.keep:
            remove(admin)

    print()
    if failures:
        print(f"\033[31m{len(failures)} check(s) failed\033[0m")
        sys.exit(1)
    print("\033[32mAll regional checks passed\033[0m")


if __name__ == "__main__":
    main()
