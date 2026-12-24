# V2X-MB Admin UI

Standalone SvelteKit admin interface for managing V2X-MB roles, ACL rules, the subject denylist, retained messages, policies, clients, and metrics through `v2x-app-api`. MQTT users are managed in Keycloak, not here.

## Authentication and Security

- Operators sign in with their own Keycloak administrator credentials via `POST /api/auth/login`.
- The SvelteKit server exchanges those credentials at `v2x-app-api`'s `/auth/token`, stores the upstream bearer token in a server-side session, and sets an `HttpOnly`, `Secure`, `SameSite=Lax` session cookie.
- The session ends when the access token expires (the realm's access token lifespan). Tokens are not refreshed; the operator signs in again. The page then reloads all data, and unsaved edits are lost.
- Upstream bearer tokens are never returned to browser JavaScript; `/api/broker/**` attaches `Authorization: Bearer ...` server-side for allowlisted paths only.
- Bind this service to an internal management network or behind an authenticating HTTPS reverse proxy; do not expose it directly on the public internet.
- Browsers drop a `Secure` cookie on a plain HTTP page, except on `localhost` in most browsers (not Safari). To use the UI over plain HTTP on a trusted network, set `COOKIE_SECURE=false`. The password and session cookie then cross that network unencrypted.

## Managing access

- **Roles.** A role name must match a client role of the `v2x-mb` client in Keycloak, where users are assigned to it. If a user holds a `v2x-mb` role that is missing from the broker, the broker refuses that user's logins, so create the role here before assigning it and remove it from users before deleting it here.
- **Disconnect** only closes the connection. The client can reconnect at once with the same token.
- **Denylist.** An entry blocks a token subject (`sub`, the user's Keycloak ID) and disconnects its sessions until the entry expires. "Deny subject" on the Clients tab fills in the form. An entry must last at least as long as the `v2x-mb` token lifetime (1 hour); the form suggests 24 hours. Times are entered in the browser's time zone.
- **Urgent revocation** takes two steps: deny the subject here, which stops tokens already issued, **and** disable the user in Keycloak, which stops new ones.
- **Rejected publishes** on the Clients tab are limited to one entry per client, topic and reason each minute. Use the Metrics tab for counts. An MQTT 5 client stays connected after a rejection; an MQTT 3 client is disconnected.

## Configuration

| Variable | Required | Default | Description |
|---|---|---|---|
| `V2X_API_BASE_URL` | No | `http://v2x-app-api:8080` | Base URL of `v2x-app-api` |
| `PORT` | No | `3000` | Listen port for the Node server |
| `COOKIE_SECURE` | No | `true` | Set to `false` to send the session cookie without `Secure`, for plain HTTP. The server cannot detect HTTPS itself. |
| `NODE_EXTRA_CA_CERTS` | No | — | Optional PEM bundle for trusting custom upstream CAs |

## Development

```bash
cd mqtt-broker-ui
npm install
npm run dev
```

## Checks

```bash
npm run check
npm test
npm run build
```

## Docker Compose

Set `MQTT_BROKER_ADMIN_TOKEN` in `.env` first (for example with `openssl rand -hex 32`). Without it, the Status, Clients, Retained and Metrics tabs get a 503. Then start with the `mqtt-broker-ui` profile:

```bash
docker compose --profile postgres --profile keycloak --profile v2x-app-api --profile mqtt-broker --profile mqtt-broker-ui up -d --build
```

Leave out `--profile keycloak` if `KEYCLOAK_ENDPOINT` points at an external Keycloak.

The UI is published on `http://localhost:3000` only. These variables change that:

| Variable | Default | Description |
|---|---|---|
| `MQTT_BROKER_UI_BIND` | `127.0.0.1` | Host address to publish on, for example the address of a management network interface |
| `MQTT_BROKER_UI_PORT` | `3000` | Host port |
| `MQTT_BROKER_UI_COOKIE_SECURE` | `true` | Passed to the container as `COOKIE_SECURE` |
