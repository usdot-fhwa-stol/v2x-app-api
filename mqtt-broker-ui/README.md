# V2X-MB Admin UI

Standalone SvelteKit admin interface for managing V2X-MB roles, users, certificates, retained messages, policies, clients, and metrics through `v2x-app-api`.

## Configuration

Credentials stay server-side; the Node server exchanges them for a bearer token at `/api/token` and proxies allowlisted `/api/broker/**` calls to `v2x-app-api`'s `/prd/v3/admin/broker/**` endpoints.

| Variable | Required | Default | Description |
|---|---|---|---|
| `V2X_API_BASE_URL` | No | `http://v2x-app-api:8080` | Base URL of `v2x-app-api` |
| `V2X_API_USERNAME` | Yes | — | Admin account username for `/auth/token` |
| `V2X_API_PASSWORD` | Yes | — | Admin account password for `/auth/token` |
| `PORT` | No | `3000` | Listen port for the Node server |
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
docker compose --profile mqtt-broker --profile mqtt-broker-ui up -d --build
```
