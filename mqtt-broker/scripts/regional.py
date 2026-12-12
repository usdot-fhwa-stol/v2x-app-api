#!/usr/bin/env python3
"""End-to-end checks for Regional wide-area publishing.

ETX-style regional topics carry the geohash as one level per character after
vzimp/1/Regional. A publish whose last geohash levels are "-" covers a whole
level-6 or level-7 area, and the broker delivers it to clients subscribed to
any cell inside, once per client, on the published topic. This script checks
that with real clients on MQTT 5 and 3.1.1:

  - routing to 3x3 level-7 grids, single cells and wider subscriptions;
  - ACL rules for areas, and invalid topics refused;
  - retained wide-area messages, sent once per session as a client moves;
  - persistent sessions that receive wide-area messages while offline;
  - TLS logins by certificate common name and by pinned certificate (the
    script makes its own CA and client certificates);
  - with --phase before-restart / after-restart (08-regional-restart.sh), a
    broker restart with retained messages and persistent sessions.

It makes its own broker roles, users and trusted CA (reg-*) through
v2x-app-api's admin endpoints and removes them, and the retained messages it
published, at the end. Payloads are the J2735 TIM and BSM samples in j2735/.

Needs Python 3.9+, paho-mqtt 2.x and cryptography. 07-regional.sh runs it in a
python container on the compose network.

  python3 regional.py --broker-host localhost --api-url http://localhost:8080 --ca-file certs/ca.pem
"""

import argparse
import datetime
import json
import os
import pathlib
import secrets
import sys
import tempfile
import threading
import time
import urllib.error
import urllib.parse
import urllib.request

import paho.mqtt.client as mqtt
from paho.mqtt.packettypes import PacketTypes
from paho.mqtt.properties import Properties

NAMESPACE = "vzimp/1/Regional"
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
    "reg-other-reader": [{"topicFilter": f"{OTHER6}#", "action": "SUBSCRIBE"}],
    "reg-cell-publisher": [{"topicFilter": f"{AREA6}x/y/#", "action": "PUBLISH"}],
}
USERS = {  # username: (role, has a password)
    "reg-pub": ("reg-publisher", True),
    "reg-sub": ("reg-reader", True),
    "reg-cell": ("reg-cell-reader", True),
    "reg-other": ("reg-other-reader", True),
    "reg-cellpub": ("reg-cell-publisher", True),
    "reg-tls-cn": ("reg-reader", False),       # logs in by certificate common name
    "reg-tls-pin": ("reg-publisher", False),   # logs in with a pinned certificate
}
TRUSTED_CA = "reg-ca"
STATE_FILE = "regional-restart.json"         # passwords kept between restart phases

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


def set_up(admin, certs):
    remove(admin)
    passwords = {u: secrets.token_urlsafe(24) for u, (_, has_pw) in USERS.items() if has_pw}
    for role, rules in ROLES.items():
        admin.broker("POST", "/roles", {"name": role, "description": "regional.py", "rules": rules})
    for user, (role, _) in USERS.items():
        body = {"username": user, "roles": [role], "description": "regional.py"}
        if user in passwords:
            body["password"] = passwords[user]
        admin.broker("POST", "/users", body)
    admin.broker("POST", "/trusted-cas", {"name": TRUSTED_CA, "certificatePem": certs.ca_pem,
                                          "description": "regional.py test CA (common-name login)"})
    admin.broker("POST", "/users/reg-tls-pin/certificates", {"certificatePem": certs.pinned_pem,
                                                             "description": "regional.py pinned certificate"})
    time.sleep(1.5)  # the broker reloads its configuration
    return passwords


def remove(admin):
    for user in USERS:
        admin.delete_quietly(f"/users/{user}")
    for role in ROLES:
        admin.delete_quietly(f"/roles/{role}")
    admin.delete_quietly(f"/trusted-cas/{TRUSTED_CA}")
    for topic in admin.retained_topics(f"{NAMESPACE}/d/q/c/j/9/#"):
        admin.delete_quietly(f"/retained-messages?{urllib.parse.urlencode({'topic': topic})}")


# ---------------------------------------------------------------- certificates

class Certs:
    """A throwaway CA with a client certificate for reg-tls-cn, and a
    self-signed certificate to pin to reg-tls-pin."""

    def __init__(self, directory):
        from cryptography import x509
        from cryptography.hazmat.primitives import hashes, serialization
        from cryptography.hazmat.primitives.asymmetric import ec
        from cryptography.x509.oid import ExtendedKeyUsageOID, NameOID

        now = datetime.datetime.now(datetime.timezone.utc)

        def name(cn):
            return x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, cn)])

        def usage(ca):
            return x509.KeyUsage(digital_signature=not ca, content_commitment=False, key_encipherment=False,
                                 data_encipherment=False, key_agreement=False, key_cert_sign=ca, crl_sign=ca,
                                 encipher_only=False, decipher_only=False)

        def build(subject, issuer, key, signer, ca):
            b = (x509.CertificateBuilder().subject_name(name(subject)).issuer_name(name(issuer))
                 .public_key(key.public_key()).serial_number(x509.random_serial_number())
                 .not_valid_before(now - datetime.timedelta(minutes=5))
                 .not_valid_after(now + datetime.timedelta(days=2))
                 .add_extension(x509.BasicConstraints(ca=ca, path_length=None), critical=True)
                 .add_extension(usage(ca), critical=True))
            if not ca:
                b = b.add_extension(x509.ExtendedKeyUsage([ExtendedKeyUsageOID.CLIENT_AUTH]), critical=False)
            return b.sign(signer, hashes.SHA256())

        def pem(cert):
            return cert.public_bytes(serialization.Encoding.PEM).decode()

        def write(stem, cert, key):
            d = pathlib.Path(directory)
            (d / f"{stem}.pem").write_text(pem(cert))
            (d / f"{stem}.key").write_bytes(key.private_bytes(serialization.Encoding.PEM,
                                                              serialization.PrivateFormat.PKCS8,
                                                              serialization.NoEncryption()))
            return str(d / f"{stem}.pem"), str(d / f"{stem}.key")

        ca_key = ec.generate_private_key(ec.SECP256R1())
        ca = build("regional.py test CA", "regional.py test CA", ca_key, ca_key, True)
        cn_key = ec.generate_private_key(ec.SECP256R1())
        cn = build("reg-tls-cn", "regional.py test CA", cn_key, ca_key, False)
        pin_key = ec.generate_private_key(ec.SECP256R1())
        pin = build("regional.py pinned", "regional.py pinned", pin_key, pin_key, False)
        self.ca_pem = pem(ca)
        self.pinned_pem = pem(pin)
        self.cn_files = write("cn", cn, cn_key)
        self.pinned_files = write("pinned", pin, pin_key)


# ---------------------------------------------------------------- MQTT clients

class Client:
    """An MQTT client that records what it receives. version is "5" or "3.1.1".
    persistent keeps the session after disconnecting (clean start off, and a
    session expiry interval on MQTT 5)."""

    def __init__(self, cfg, client_id, user=None, version="5", persistent=False, tls=None):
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
        if user and user in cfg["passwords"]:
            self.c.username_pw_set(user, cfg["passwords"][user])
        if tls:
            certfile, keyfile = tls
            self.c.tls_set(ca_certs=cfg["ca_file"], certfile=certfile, keyfile=keyfile)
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
        acl_other = clients("reg-acl-other", "reg-other")
        acl_other.subscribe(f"{OTHER6}#")

        t6 = f"{AREA6}-/-/{REST}/live6"
        rc = pub.publish(t6, tim)
        check("level-6 wide publish accepted", rc is not None and not rc.is_failure, str(rc))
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
        t7q = f"{AREA6}q/-/{REST}/live7q"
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
            (f"{AREA6}-/y/{REST}", "'-' in the middle"),
            (f"{NAMESPACE}/d/q/c/j/9/-/-/-/{REST}", "area shorter than level 6"),
            (f"{AREA6}a/y/{REST}", "'a' is not a geohash character"),
        ]:
            rc = pub.publish(topic, tim)
            if version == "5":
                check(f"refused with 0x90 ({why})", rc is not None and rc.value == 0x90, str(rc))
            else:
                check(f"acknowledged and dropped, as MQTT 3 can't refuse ({why})", rc is not None, str(rc))
        expect("refused publishes are not delivered", monitor, [])

        cellpub = clients("reg-cellpub-1", "reg-cellpub")
        rc = cellpub.publish(f"{AREA6}-/-/{REST}/denied", tim)
        if version == "5":
            check("publishing to an area needs a rule for the whole area (0x87)", rc is not None and rc.value == 0x87, str(rc))
        else:
            check("publishing to an area without a rule disconnects an MQTT 3 client",
                  rc is None and cellpub.disconnected.is_set(), str(rc))
            cellpub = clients("reg-cellpub-2", "reg-cellpub")
        rc = cellpub.publish(f"{AREA6}x/y/{REST}/allowed", tim)
        check("the same user may publish to its own cell", rc is not None and not rc.is_failure, str(rc))
        expect("only the allowed cell publish is delivered", cell, [f"{AREA6}x/y/{REST}/allowed"])
    finally:
        clients.close()


def retained(cfg, admin, version, tim):
    section(f"Retained wide-area messages (MQTT {version})")
    clients = Clients(cfg, version)
    try:
        pub = clients("reg-pub-2", "reg-pub")
        t6 = f"{AREA6}-/-/{REST}/1001"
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

        t7 = f"{AREA6}x/-/{REST}/1002"
        pub.publish(t7, tim, retain=True)
        car.take()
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

        t6 = f"{AREA6}-/-/{REST}/offline"
        pub.publish(t6, tim)
        time.sleep(0.3)
        car = clients("reg-persistent", "reg-sub", persistent=True)
        check("the session was kept", car.session_present)
        expect("a wide-area message published while offline arrives on reconnect, once", car, [t6], tim)
        t7 = f"{AREA6}x/-/{REST}/online"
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


def tls_logins(cfg, certs, tim):
    section("TLS: certificate logins on regional topics")
    clients = Clients(cfg, "5")
    try:
        reader = clients("reg-tls-cn", tls=certs.cn_files, version="3.1.1")
        reader.subscribe(*[f"{AREA6}{c}/+/#" for c in GRID])
        check("common-name certificate from a trusted CA logs in (MQTT 3.1.1 over TLS)", True)
        publisher = clients("reg-tls-pin", tls=certs.pinned_files)
        check("pinned certificate logs in (MQTT 5 over TLS)", True)
        t6 = f"{AREA6}-/-/{REST}/tls"
        rc = publisher.publish(t6, tim)
        check("a certificate user's wide publish is accepted", rc is not None and not rc.is_failure, str(rc))
        expect("and reaches a certificate user's 3x3 grid once, over TLS", reader, [t6], tim)
        rc = publisher.publish(f"{AREA6}-/y/{REST}", tim)
        check("invalid regional topics are refused over TLS too (0x90)", rc is not None and rc.value == 0x90, str(rc))
    except RuntimeError as e:
        check("TLS logins", False, f"{e} (the broker needs MQTT_BROKER_TLS_CERT_FILE and MQTT_BROKER_TLS_CN_AUTH=true)")
    finally:
        clients.close()


def before_restart(cfg, tim, state_dir):
    section("Before the broker restart")
    clients = Clients(cfg, "5")
    try:
        pub = clients("reg-pub-4", "reg-pub")
        t6 = f"{AREA6}-/-/{REST}/restart"
        rc = pub.publish(t6, tim, retain=True)
        check("retained wide-area message published", rc is not None and not rc.is_failure, str(rc))
        car = clients("reg-restart-car", "reg-sub", persistent=True)
        car.subscribe(*[f"{AREA6}{c}/+/#" for c in GRID])
        expect("the persistent 3x3 session gets it", car, [t6])
        check("persistent session subscribed, now disconnecting", True)
    finally:
        clients.close()
    pathlib.Path(state_dir, STATE_FILE).write_text(json.dumps(cfg["passwords"]))


def after_restart(cfg, tim):
    section("After the broker restart")
    clients = Clients(cfg, "5")
    try:
        t6 = f"{AREA6}-/-/{REST}/restart"
        fresh = clients("reg-restart-new", "reg-sub")
        fresh.subscribe(*[f"{AREA6}{c}/+/#" for c in GRID])
        expect("retained wide-area message survived the restart and reaches a new 3x3 grid once", fresh, [t6], tim)

        pub = clients("reg-pub-5", "reg-pub")
        t_off = f"{AREA6}-/-/{REST}/after-restart"
        rc = pub.publish(t_off, tim)
        check("wide publish after the restart accepted", rc is not None and not rc.is_failure, str(rc))
        expect("live subscribers get it", fresh, [t_off])
        time.sleep(0.3)
        car = clients("reg-restart-car", "reg-sub", persistent=True)
        check("the persistent session survived the restart", car.session_present)
        expect("the restored session got the wide-area message sent while it was offline, once",
               car, [t_off], tim)
        pub.publish(t6, b"", retain=True)
    finally:
        clients.close()
        end_session(cfg, "reg-restart-car", "5")


def main():
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("--broker-host", default=env("BROKER_HOST", "localhost"))
    p.add_argument("--broker-port", type=int, default=int(env("BROKER_PORT", "1883")))
    p.add_argument("--tls-port", type=int, default=int(env("BROKER_TLS_PORT", "8883")))
    p.add_argument("--ca-file", default=env("CA_FILE", "/certs/ca.pem"), help="CA that signed the broker's certificate")
    p.add_argument("--api-url", default=env("API_URL", "http://localhost:8080"), help="v2x-app-api base URL")
    p.add_argument("--admin-user", default=env("ADMIN_USER", "admin"), help="Keycloak user with ROLE_ADMIN")
    p.add_argument("--admin-pass", default=env("ADMIN_PASS", "12345"))
    p.add_argument("--versions", default="5,3.1.1", help="MQTT versions to run the checks with")
    p.add_argument("--no-tls", action="store_true", help="skip the TLS certificate checks")
    p.add_argument("--phase", choices=("all", "before-restart", "after-restart"), default="all",
                   help="08-regional-restart.sh runs before-restart, restarts the broker, then after-restart")
    p.add_argument("--state-dir", default=tempfile.gettempdir(), help="where the restart phases keep their state")
    p.add_argument("--keep", action="store_true", help="keep the reg-* roles, users and CA afterwards")
    args = p.parse_args()
    versions = [v.strip() for v in args.versions.split(",") if v.strip()]
    for v in versions:
        if v not in VERSIONS:
            p.error(f"--versions: unknown MQTT version {v}")

    admin = Admin(args.api_url, args.admin_user, args.admin_pass)
    tim, bsm = sample("TIM_MF"), sample("BSM_MF")
    cfg = {"host": args.broker_host, "port": args.broker_port, "tls_port": args.tls_port, "ca_file": args.ca_file}
    keep = args.keep or args.phase == "before-restart"
    try:
        with tempfile.TemporaryDirectory() as certs_dir:
            if args.phase == "after-restart":
                cfg["passwords"] = json.loads(pathlib.Path(args.state_dir, STATE_FILE).read_text())
                after_restart(cfg, tim)
            else:
                certs = Certs(certs_dir)
                cfg["passwords"] = set_up(admin, certs)
                if args.phase == "before-restart":
                    before_restart(cfg, tim, args.state_dir)
                else:
                    for v in versions:
                        live_routing(cfg, v, tim, bsm)
                        retained(cfg, admin, v, tim)
                        persistent_sessions(cfg, v, tim)
                    if not args.no_tls:
                        tls_logins(cfg, certs, tim)
    except RuntimeError as e:
        check("unexpected error", False, str(e))
    finally:
        if not keep:
            remove(admin)

    print()
    if failures:
        print(f"\033[31m{len(failures)} check(s) failed\033[0m")
        sys.exit(1)
    print("\033[32mAll regional checks passed\033[0m")


if __name__ == "__main__":
    main()
