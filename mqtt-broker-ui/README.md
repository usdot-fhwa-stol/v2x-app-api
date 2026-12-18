# V2X-MB Admin UI

Standalone SvelteKit admin interface for managing V2X-MB roles, users, certificates, retained messages, policies, clients, and metrics through `v2x-app-api`.

## Authentication and Security

- Operators sign in with their own Keycloak administrator credentials via `POST /api/auth/login`.
- The SvelteKit server exchanges those credentials at `v2x-app-api`'s `/auth/token`, stores the upstream bearer token in a server-side session, and sets an `HttpOnly`, `SameSite=Lax` (`Secure` over HTTPS) session cookie.
- Upstream bearer tokens are never returned to browser JavaScript; `/api/broker/**` attaches `Authorization: Bearer ...` server-side for allowlisted paths only.
- Bind this service to an internal management network or behind an authenticating HTTPS reverse proxy; do not expose it directly on the public internet.

## Configuration

| Variable | Required | Default | Description |
|---|---|---|---|
| `V2X_API_BASE_URL` | No | `http://v2x-app-api:8080` | Base URL of `v2x-app-api` |
| `PORT` | No | `3000` | Listen port for the Node server |
| `COOKIE_SECURE` | No | Auto (`https:` / `X-Forwarded-Proto`) | Force `Secure` cookie attribute (`true`/`false`) |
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

Start with the `mqtt-broker-ui` profile:

```bash
docker compose --profile postgres --profile v2x-app-api --profile mqtt-broker --profile mqtt-broker-ui up -d --build
```
