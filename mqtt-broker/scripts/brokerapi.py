#!/usr/bin/env python3
"""Broker administration and test logins, shared by the test scripts.

Admin calls v2x-app-api's broker admin endpoints. BrokerUsers makes temporary
Keycloak users with v2x-mb client roles and gets their broker tokens the way a
client does: sign in to v2x-app-api, then POST /prd/v3/broker/token. A role needs
the same name in Keycloak (BrokerUsers) and in the broker (Admin, POST /roles).

    admin = Admin(api_url, "admin", "12345")
    admin.broker("POST", "/roles", {"name": "reader", "rules": [...]})
    users = BrokerUsers(api_url)
    users.create({"test-1": ["reader"]})
    login = users.login("test-1")   # login.username, login.token, login.subject
    users.remove(["test-1"], ["reader"])

BrokerUsers reads KEYCLOAK_ADMIN_PASSWORD (required), KEYCLOAK_ADMIN (admin),
KEYCLOAK_URL (http://keycloak:8080) and KEYCLOAK_REALM (v2x-app) from the
environment. lib.sh sets them, and runs this file as a command for the shell
scripts. Tokens go only into files that the current user alone can read.

Needs Python 3.9+ and nothing else.
"""

import argparse
import base64
import collections
import json
import os
import pathlib
import secrets
import socket
import struct
import sys
import time
import urllib.error
import urllib.parse
import urllib.request

CLIENT_ID = "v2x-mb"
TOKEN_LIFETIME = 3600  # seconds; resources/keycloak/realm.json sets it on the v2x-mb client

Login = collections.namedtuple("Login", "username token subject api_token")


def request(method, url, body=None, token=None, form=None):
    """Sends JSON (body) or a form, and returns the response's JSON."""
    headers, data = {}, None
    if body is not None:
        data = json.dumps(body).encode()
        headers["Content-Type"] = "application/json"
    elif form is not None:
        data = urllib.parse.urlencode(form).encode()
    if token:
        headers["Authorization"] = f"Bearer {token}"
    try:
        with urllib.request.urlopen(urllib.request.Request(url, data, headers, method=method), timeout=30) as resp:
            text = resp.read().decode()
            return json.loads(text) if text else None
    except urllib.error.HTTPError as e:
        raise RuntimeError(f"{method} {url}: HTTP {e.code} {e.read().decode()[:300]}") from None
    except urllib.error.URLError as e:
        sys.exit(f"{method} {url}: {e.reason}")


def sign_in(api_url, username, password):
    """An API token for a Keycloak user."""
    return request("POST", f"{api_url}/auth/token", {"username": username, "password": password})["access_token"]


class Admin:
    """Signs in to v2x-app-api and calls /prd/v3/admin/broker/**."""

    def __init__(self, api_url, user, password):
        self.base = api_url.rstrip("/")
        self.token = sign_in(self.base, user, password)

    def broker(self, method, path, body=None):
        """Calls an endpoint under /prd/v3/admin/broker and returns its JSON."""
        return request(method, f"{self.base}/prd/v3/admin/broker{path}", body, self.token)

    def delete_quietly(self, path):
        """Deletes, ignoring 404 and reporting other errors without failing."""
        try:
            self.broker("DELETE", path)
        except RuntimeError as e:
            if "HTTP 404" not in str(e):
                print(f"  cleanup: {e}", file=sys.stderr)

    def retained_topics(self, topic_filter):
        """Topics of the retained messages matching a filter."""
        q = urllib.parse.urlencode({"filter": topic_filter, "limit": 10000})
        body = self.broker("GET", f"/retained-messages?{q}") or {}
        return [m["topic"] for m in body.get("messages", [])]


class BrokerUsers:
    """Temporary Keycloak users that can log in to the broker."""

    def __init__(self, api_url):
        self.api_url = api_url.rstrip("/")
        self.keycloak_url = os.environ.get("KEYCLOAK_URL", "http://keycloak:8080").rstrip("/")
        self.realm = os.environ.get("KEYCLOAK_REALM", "v2x-app")
        self.admin = os.environ.get("KEYCLOAK_ADMIN", "admin")
        self.password = os.environ.get("KEYCLOAK_ADMIN_PASSWORD") or sys.exit("KEYCLOAK_ADMIN_PASSWORD is not set")
        self.token, self.token_until = None, 0.0
        clients = self._keycloak("GET", f"/clients?clientId={CLIENT_ID}")
        if not clients:
            sys.exit(f"Realm {self.realm} has no {CLIENT_ID} client; run scripts/setup_keycloak_broker_client.py")
        self.client = clients[0]["id"]

    def _keycloak(self, method, path, body=None, ignore=None):
        """Calls Keycloak's admin API; an HTTP status to ignore returns None."""
        if self.token is None or time.monotonic() > self.token_until:  # these tokens last a minute
            self.token = request("POST", f"{self.keycloak_url}/realms/master/protocol/openid-connect/token", form={
                "grant_type": "password", "client_id": "admin-cli",
                "username": self.admin, "password": self.password})["access_token"]
            self.token_until = time.monotonic() + 30
        try:
            return request(method, f"{self.keycloak_url}/admin/realms/{self.realm}{path}", body, self.token)
        except RuntimeError as e:
            if ignore and f"HTTP {ignore} " in str(e):
                return None
            raise

    def _user_id(self, username):
        found = self._keycloak("GET", f"/users?exact=true&username={urllib.parse.quote(username)}")
        return found[0]["id"] if found else None

    def _broker_roles(self, user_id):
        return self._keycloak("GET", f"/users/{user_id}/role-mappings/clients/{self.client}")

    def create(self, users):
        """Creates or updates users, given as {username: [v2x-mb role, ...]}, and the roles."""
        for role in sorted({r for roles in users.values() for r in roles}):
            self._keycloak("POST", f"/clients/{self.client}/roles", {"name": role}, ignore=409)
        api_role = self._keycloak("GET", "/roles/ROLE_USER")
        for username, roles in users.items():
            self._keycloak("POST", "/users", {
                "username": username, "enabled": True, "firstName": "Test", "lastName": "User",
                "email": f"{username}@example.com", "emailVerified": True}, ignore=409)
            user_id = self._user_id(username)
            self._keycloak("POST", f"/users/{user_id}/role-mappings/realm", [api_role])
            mappings = f"/users/{user_id}/role-mappings/clients/{self.client}"
            extra = [r for r in self._broker_roles(user_id) if r["name"] not in roles]
            if extra:
                self._keycloak("DELETE", mappings, extra)
            if roles:
                self._keycloak("POST", mappings, [
                    self._keycloak("GET", f"/clients/{self.client}/roles/{r}") for r in roles])

    def login(self, username):
        """Signs in and exchanges the API token for a broker token, whose claims are
        checked. The user gets a new random password each time, so none is stored."""
        user_id = self._user_id(username)
        if user_id is None:
            raise RuntimeError(f"Keycloak has no user {username}")
        password = secrets.token_urlsafe(24)
        self._keycloak("PUT", f"/users/{user_id}/reset-password",
                       {"type": "password", "value": password, "temporary": False})
        api_token = sign_in(self.api_url, username, password)
        issued = request("POST", f"{self.api_url}/prd/v3/broker/token", token=api_token)
        check_token(issued, username, user_id, [r["name"] for r in self._broker_roles(user_id)])
        return Login(issued["username"], issued["token"], user_id, api_token)

    def remove(self, users, roles):
        """Deletes the users and v2x-mb roles that exist."""
        for username in users:
            user_id = self._user_id(username)
            if user_id:
                self._keycloak("DELETE", f"/users/{user_id}")
        for role in roles:
            self._keycloak("DELETE", f"/clients/{self.client}/roles/{role}", ignore=404)


def check_token(issued, username, user_id, roles):
    """Fails unless a broker token has exactly the claims the broker needs, and lasts an hour."""
    payload = issued["token"].split(".")[1]
    claims = json.loads(base64.urlsafe_b64decode(payload + "=" * (-len(payload) % 4)))
    lifetime = claims["exp"] - claims["iat"]
    access = claims.get("resource_access", {})
    checks = {  # name: (actual, expected)
        "username": (issued["username"], username),
        "aud": (claims.get("aud"), CLIENT_ID),
        "azp": (claims.get("azp"), CLIENT_ID),
        "sub": (claims.get("sub"), user_id),
        "preferred_username": (claims.get("preferred_username"), username),
        "clients with roles": (list(access), [CLIENT_ID]),
        "roles": (sorted(access.get(CLIENT_ID, {}).get("roles", [])), sorted(roles)),
        "personal and API claims": (sorted({"email", "name", "given_name", "family_name", "realm_access"} & set(claims)), []),
        "lifetime": (lifetime, TOKEN_LIFETIME),
    }
    wrong = [f"{name} is {actual}, not {expected}" for name, (actual, expected) in checks.items() if actual != expected]
    if abs(issued["expiresIn"] - lifetime) > 5:
        wrong.append(f"expiresIn is {issued['expiresIn']}, but the token lasts {lifetime} s")
    if wrong:
        raise RuntimeError(f"broker token of {username}: {'; '.join(wrong)}")


# ---------------------------------------------------------------- command line, for lib.sh

def connect_refused(host, port, username, password):
    """Logs in with MQTT 3.1.1 and returns whether the broker refused it. This is for API
    tokens, which are too long for mosquitto's options files."""
    def field(value):
        return struct.pack("!H", len(value)) + value.encode()

    packet = field("MQTT") + bytes([4, 0xC2, 0, 30]) + field("test-api-token") + field(username) + field(password)
    length = bytes([len(packet) % 128 + 128, len(packet) // 128])  # 128 to 16383 bytes
    with socket.create_connection((host, port), timeout=10) as s:
        s.sendall(b"\x10" + length + packet)
        answer = s.recv(4)
    if len(answer) != 4 or answer[0] != 0x20:
        raise RuntimeError(f"expected a CONNACK, got {answer!r}")
    return answer[3] != 0


def write_login(folder, username, password):
    """Options files for mosquitto_pub and mosquitto_sub, which read them from XDG_CONFIG_HOME."""
    if len(password) > 1000:  # mosquitto splits lines at 1023 characters and prints the rest
        raise RuntimeError(f"the token of {username} is too long for mosquitto; give the user fewer roles")
    folder.mkdir(mode=0o700, parents=True, exist_ok=True)
    for name in ("mosquitto_pub", "mosquitto_sub"):
        fd = os.open(folder / name, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
        with os.fdopen(fd, "w") as f:
            f.write(f"-u {username}\n-P {password}\n")


def main():
    p = argparse.ArgumentParser(description="Temporary Keycloak users for the broker test scripts")
    p.add_argument("--api-url", default="http://localhost:8080", help="v2x-app-api")
    commands = p.add_subparsers(dest="command", required=True)
    create = commands.add_parser("create", help="create or update users and their v2x-mb roles")
    create.add_argument("users", nargs="+", metavar="USER=[ROLE,...]")
    login = commands.add_parser("login", help="write each user's broker token to DIR/USER/, for mosquitto clients")
    login.add_argument("--dir", type=pathlib.Path, required=True)
    login.add_argument("users", nargs="+", metavar="USER")
    api_token = commands.add_parser("api-token", help="fail unless the broker refuses the user's API token")
    api_token.add_argument("--broker-host", default="localhost")
    api_token.add_argument("user", metavar="USER")
    remove = commands.add_parser("remove", help="delete users and v2x-mb roles")
    remove.add_argument("--users", nargs="*", default=[])
    remove.add_argument("--roles", nargs="*", default=[])
    args = p.parse_args()

    users = BrokerUsers(args.api_url)
    if args.command == "create":
        pairs = (u.split("=", 1) for u in args.users)
        users.create({name: [r for r in roles.split(",") if r] for name, roles in pairs})
    elif args.command == "login":
        for name in args.users:
            result = users.login(name)
            write_login(args.dir / name, result.username, result.token)
            (args.dir / name / "subject").write_text(result.subject)
    elif args.command == "api-token":
        if not connect_refused(args.broker_host, 1883, args.user, users.login(args.user).api_token):
            sys.exit("the broker accepted an API token")
    else:
        users.remove(args.users, args.roles)


if __name__ == "__main__":
    try:
        main()
    except RuntimeError as e:
        sys.exit(str(e))
