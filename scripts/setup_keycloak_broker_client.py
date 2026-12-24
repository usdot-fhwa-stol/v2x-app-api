#!/usr/bin/env python3
"""Create or update the V2X-MB client in a Keycloak realm that already exists.

Keycloak doesn't import realm.json again once the realm exists. This script makes
the v2x-mb client, its client scope and their mappers match
resources/keycloak/realm.json, creates broker roles, and turns on brute force
protection. It is safe to run again. Needs Keycloak 26.2 or later.

Reads KEYCLOAK_ADMIN, KEYCLOAK_ADMIN_PASSWORD and KEYCLOAK_BROKER_CLIENT_SECRET
from the environment, so that no secret appears in the process list.
"""

import argparse
import json
import os
from pathlib import Path
import sys
import urllib.error
import urllib.parse
import urllib.request


ROOT = Path(__file__).resolve().parents[1]
CLIENT_ID = "v2x-mb"
TIMEOUT_SECONDS = 30


class SetupError(Exception):
    pass


class Admin:
    """Minimal Keycloak Admin REST API client for one realm."""

    def __init__(self, base_url, realm, username, password):
        self.base_url = base_url.rstrip("/")
        self.realm = urllib.parse.quote(realm, safe="")
        form = urllib.parse.urlencode({"grant_type": "password", "client_id": "admin-cli",
                                       "username": username, "password": password}).encode()
        self.token = None
        self.token = self._send("POST", "/realms/master/protocol/openid-connect/token", form,
                                "application/x-www-form-urlencoded")["access_token"]

    def call(self, method, path, body=None):
        data = None if body is None else json.dumps(body).encode()
        return self._send(method, f"/admin/realms/{self.realm}{path}", data, "application/json")

    def _send(self, method, path, data, content_type):
        request = urllib.request.Request(self.base_url + path, data=data, method=method)
        if data is not None:
            request.add_header("Content-Type", content_type)
        if self.token:
            request.add_header("Authorization", "Bearer " + self.token)
        try:
            with urllib.request.urlopen(request, timeout=TIMEOUT_SECONDS) as response:
                raw = response.read()
        except urllib.error.HTTPError as error:
            # The response body can echo the request, which may contain the secret.
            raise SetupError(f"{method} {path} returned HTTP {error.code}") from None
        except (urllib.error.URLError, OSError) as error:
            raise SetupError(f"{method} {path} failed: {getattr(error, 'reason', error)}") from None
        return json.loads(raw) if raw else None


def load_template(path):
    """Return the v2x-mb client and client scope from the realm template."""
    realm = json.loads(path.read_text(encoding="utf-8"))[0]
    client = next(c for c in realm["clients"] if c["clientId"] == CLIENT_ID)
    scopes = [s for s in realm["clientScopes"] if s["name"] in client["defaultClientScopes"]]
    return client, scopes


def find(items, field, value):
    return next((item for item in items if item[field] == value), None)


def without(definition, *fields):
    return {key: value for key, value in definition.items() if key not in fields}


def sync_mappers(admin, path, wanted):
    """Make the mappers of a client or scope match; extra ones could add personal data to tokens."""
    models = f"{path}/protocol-mappers/models"
    current = admin.call("GET", models) or []
    for mapper in wanted:
        existing = find(current, "name", mapper["name"])
        if existing:
            admin.call("PUT", f"{models}/{existing['id']}", {**mapper, "id": existing["id"]})
        else:
            admin.call("POST", models, mapper)
    for mapper in current:
        if not find(wanted, "name", mapper["name"]):
            admin.call("DELETE", f"{models}/{mapper['id']}")
            print(f"Removed unexpected mapper '{mapper['name']}'")


def sync_scope(admin, scope):
    settings = without(scope, "protocolMappers")
    existing = find(admin.call("GET", "/client-scopes"), "name", scope["name"])
    if existing:
        admin.call("PUT", f"/client-scopes/{existing['id']}", {**settings, "id": existing["id"]})
    else:
        admin.call("POST", "/client-scopes", settings)
        existing = find(admin.call("GET", "/client-scopes"), "name", scope["name"])
    sync_mappers(admin, f"/client-scopes/{existing['id']}", scope["protocolMappers"])
    print(f"Client scope '{scope['name']}' is up to date")
    return existing["id"]


def sync_client(admin, client, scope_ids, secret):
    settings = {**without(client, "protocolMappers", "defaultClientScopes", "optionalClientScopes"),
                "secret": secret}
    lookup = f"/clients?clientId={CLIENT_ID}"
    found = admin.call("GET", lookup)
    if found:
        admin.call("PUT", f"/clients/{found[0]['id']}", {**settings, "id": found[0]["id"]})
    else:
        # Without explicit lists, Keycloak would add the realm's default scopes.
        admin.call("POST", "/clients", {**settings, "defaultClientScopes": [], "optionalClientScopes": []})
        found = admin.call("GET", lookup)
    path = f"/clients/{found[0]['id']}"
    for kind, wanted in (("default", scope_ids), ("optional", [])):
        current = [s["id"] for s in admin.call("GET", f"{path}/{kind}-client-scopes")]
        for scope_id in set(current) - set(wanted):
            admin.call("DELETE", f"{path}/{kind}-client-scopes/{scope_id}")
        for scope_id in set(wanted) - set(current):
            admin.call("PUT", f"{path}/{kind}-client-scopes/{scope_id}")
    sync_mappers(admin, path, client["protocolMappers"])
    print(f"Client '{CLIENT_ID}' is up to date")
    return path


def sync_roles(admin, client_path, names):
    existing = {role["name"] for role in admin.call("GET", f"{client_path}/roles")}
    for name in names:
        if name not in existing:
            admin.call("POST", f"{client_path}/roles", {"name": name})
            print(f"Created role '{name}'")
    print(f"Roles of '{CLIENT_ID}': {', '.join(sorted(existing | set(names))) or 'none'}")


def warn_about_api_client(admin, client_id):
    """The exchange needs v2x-mb in the API token's audience, which the 'roles' scope adds."""
    found = admin.call("GET", f"/clients?clientId={urllib.parse.quote(client_id, safe='')}")
    if (not found or not found[0].get("fullScopeAllowed")
            or "roles" not in found[0].get("defaultClientScopes", [])):
        print(f"[WARN] Client '{client_id}' must exist, have full scope allowed and have the default client scope "
              f"'roles'; otherwise its tokens can't be exchanged.", file=sys.stderr)


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--keycloak-url", required=True, help="Reachable base URL, e.g. http://localhost:8084")
    parser.add_argument("--realm", default=os.environ.get("KEYCLOAK_REALM", "v2x-app"))
    parser.add_argument("--api-client", default=os.environ.get("KEYCLOAK_CLIENT_NAME", "v2x-app-api"))
    parser.add_argument("--role", action="append", default=[], metavar="NAME",
                        help="Client role to create; use the name of a broker role. Repeatable")
    args = parser.parse_args(argv)
    values = {}
    for name in ("KEYCLOAK_ADMIN", "KEYCLOAK_ADMIN_PASSWORD", "KEYCLOAK_BROKER_CLIENT_SECRET"):
        values[name] = os.environ.get(name, "")
        if not values[name]:
            print(f"Set {name} in the environment", file=sys.stderr)
            return 2
    try:
        client, scopes = load_template(ROOT / "resources/keycloak/realm.json")
        admin = Admin(args.keycloak_url, args.realm, values["KEYCLOAK_ADMIN"], values["KEYCLOAK_ADMIN_PASSWORD"])
        scope_ids = [sync_scope(admin, scope) for scope in scopes]
        client_path = sync_client(admin, client, scope_ids, values["KEYCLOAK_BROKER_CLIENT_SECRET"])
        sync_roles(admin, client_path, args.role)
        admin.call("PUT", "", {"bruteForceProtected": True})
        print("Brute force protection is on")
        warn_about_api_client(admin, args.api_client)
    except SetupError as error:
        print(f"Setup failed: {error}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
