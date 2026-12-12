"""A small client for v2x-app-api's broker admin endpoints, shared by the
Python test scripts (throughput.py, regional.py)."""

import json
import sys
import urllib.error
import urllib.parse
import urllib.request


class Admin:
    """Signs in to v2x-app-api and calls /prd/v3/admin/broker/**."""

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
        """Calls an endpoint under /prd/v3/admin/broker and returns its JSON."""
        return self._request(method, f"{self.base}/prd/v3/admin/broker{path}", body)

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

    def delete_retained(self, topic_filter):
        """Deletes every retained message matching a filter."""
        for topic in self.retained_topics(topic_filter):
            self.delete_quietly(f"/retained-messages?{urllib.parse.urlencode({'topic': topic})}")
