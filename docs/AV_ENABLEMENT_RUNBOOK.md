# AV Enablement Runbook

How to turn on the AV MQTT provider in a deployment, verify it, roll it back, and
rotate the credential encryption key. Background is in the
[MQTT provider design](design/mqtt-providers.md).

Migration 010 seeds AV **disabled**, with its default ACL rule and message
topics (all `BINARY`) but no REST endpoints, REST auth type or credentials. The app does not see AV until an admin
completes the steps below.

## Before you start

You need:

- AV's OpenAPI spec: base URL, the endpoints the app needs, their HTTP methods, and
  the REST auth scheme (Basic, API key, bearer token, or OAuth2 client credentials).
- Which AV topics carry raw ASN.1 (UPER) bytes and which carry a hex string.
- AV MQTT credentials for each role that should have its own login (`USER`,
  `DEPOSITOR`, `ADMIN`). A caller falls back down `ADMIN -> DEPOSITOR -> USER`, so a
  `USER` set alone covers everyone.
- AV REST credentials, if AV's API needs them.
- An admin account, and a `user` and a `depositor` account for verification.

Never put credential values in SQL, `.env` files committed to git, tickets or chat.

## 1. Back up the database

```bash
docker compose exec -T postgres sh -c 'pg_dump -U "$POSTGRES_USER" -d "$POSTGRES_DB" -Fc' > v2x_app_db-before-010.dump
```

## 2. Set the environment

Add to `.env`:

```bash
# openssl rand -base64 32
PROVIDER_CREDENTIALS_ENCRYPTION_KEY=<generated key>
PROVIDER_CREDENTIALS_KEY_VERSION=1
AV_PUBLISH_AGENCIES=DDOT
AV_SUBSCRIBE_AGENCIES=DDOT,Raven
PROVIDER_REST_PROXY_TIMEOUT=30s
```

Store the key somewhere safe outside the server. Losing it makes the stored
credentials unreadable; they would have to be re-entered.

## 3. Deploy and migrate

Deploy the new image, then apply migration 010
(see [migrations README](../resources/postgres/migrations/README.md#010_add_mqtt_providerssql)).
A database created from `init-db.sql` on this version already has it.

```bash
docker compose exec -T postgres sh -c 'exec psql -v ON_ERROR_STOP=1 -U "$POSTGRES_USER" -d "$POSTGRES_DB"' \
  < resources/postgres/migrations/010_add_mqtt_providers.sql
```

The script is safe to re-run and never overwrites admin changes.

## 4. Configure AV (admin)

Get an admin token and keep the API base URL handy:

```bash
API=https://<v2x-api-host>
TOKEN=$(curl -s -X POST "$API/auth/token" -H "Content-Type: application/json" \
  -d '{"username":"<admin>","password":"<password>"}' | jq -r .access_token)
H=(-H "Authorization: Bearer $TOKEN" -H "Content-Type: application/json")
```

**4.1 Set the REST base URL and auth type.** `POST` replaces the whole provider, so
send every field. Keep `"enabled": false` until the end.

```bash
curl -s "${H[@]}" -X POST "$API/prd/v3/admin/providers" -d '{
  "key": "av", "displayName": "AV", "type": "AV", "enabled": false,
  "connectionSource": "STATIC", "mqttHost": "v2x.aitoms.net", "mqttProtocol": "tcp", "mqttPort": 1883,
  "tlsEnabled": false, "mqttAuthType": "USERNAME_PASSWORD", "payloadFormat": "UNSIGNED_UPER",
  "restBaseUrl": "<AV REST base URL from the spec>", "restAuthType": "BASIC"
}'
```

`restAuthType` is one of `BASIC`, `API_KEY`, `BEARER` or `OAUTH2_CLIENT_CREDENTIALS`.

**4.2 Add each REST endpoint from the spec.** The app calls
`/prd/v3/providers/av/rest/<name>`. The proxy forwards to `<restBaseUrl><path>`, plus
any extra path and query. Omit `roles` to allow every role.

```bash
curl -s "${H[@]}" -X POST "$API/prd/v3/admin/providers/av/rest-endpoints" \
  -d '{"name": "tim", "path": "/tims", "allowedMethods": ["GET"]}'
```

**4.3 Enter credentials for each role.** `PUT` replaces the role's whole set.
Responses mask secrets.

```bash
curl -s "${H[@]}" -X PUT "$API/prd/v3/admin/providers/av/credentials/USER" -d '{
  "mqttUsername": "<user MQTT username>", "mqttPassword": "<user MQTT password>",
  "restUsername": "<REST username>", "restSecret": "<REST password>"
}'
curl -s "${H[@]}" -X PUT "$API/prd/v3/admin/providers/av/credentials/DEPOSITOR" -d '{
  "mqttUsername": "<depositor MQTT username>", "mqttPassword": "<depositor MQTT password>"
}'
```

| `restAuthType` | REST fields to set |
|---|---|
| `BASIC` | `restUsername`, `restSecret` (password) |
| `API_KEY` | `restSecret` (key), optional `restApiKeyHeader` (default `X-API-Key`) |
| `BEARER` | `restSecret` (token) |
| `OAUTH2_CLIENT_CREDENTIALS` | `restClientId`, `restSecret`, `restTokenUrl`, optional `restScope` |

To avoid shell history, put the JSON in a file readable only by you and use
`-d @file.json`, then delete the file.

**4.4 Optional: change the agencies** without a redeploy. The default two subscribe
agencies use 19 subscriptions and each extra one adds 5. A change that would push
the AV rule past its subscribe limit of 99 is rejected with `409`.

```bash
curl -s "${H[@]}" -X PUT "$API/prd/v3/admin/providers/av/topic-variables/subscribeAgency" -d '["DDOT","Raven"]'
```

**4.5 Set the payload encoding of each message topic.** Every seeded AV topic is
`BINARY` (raw UPER bytes). For each topic AV publishes as a hex string, set
`payloadEncoding` to `HEX`. `PUT` replaces the entry, so send the topic too.

```bash
curl -s "${H[@]}" "$API/prd/v3/admin/providers/av/message-topics" | jq -r '.[] | "\(.direction) \(.messageType) \(.payloadEncoding) \(.topic)"'
curl -s "${H[@]}" -X PUT "$API/prd/v3/admin/providers/av/message-topics/SUBSCRIBE/MAP" \
  -d '{"topic": "MAP/unsigned/J2735/{subscribeAgency}/+", "payloadEncoding": "HEX"}'
```

A topic must be allowed by AV's ACL rule. `payloadFormat` is optional and
defaults to the provider's (`UNSIGNED_UPER`).

**4.6 Enable AV.**

```bash
curl -s "${H[@]}" -X POST "$API/prd/v3/admin/providers/av/enable"
```

**4.7 Optional: let jpo-mec-deposit publish MAP, SPAT, TIM and SDSM.** The seeded
rules only allow publishing BSM and PSM. Add rules limited to depositors, then a
publish topic for each message type. The rule must be saved first.

`{senderId}` stays in the topic; jpo-mec-deposit replaces it (with the intersection
ID for MAP and SPAT). Confirm the ID AV expects before enabling those types.

```bash
curl -s "${H[@]}" -X POST "$API/prd/v3/admin/providers/nmi/acl-rules" -d '{
  "name": "nmi.depositor", "roles": ["DEPOSITOR", "ADMIN"], "publish": ["v1/g32/@/18|19|31|41"]
}'
for t in MAP:18 SPAT:19 TIM:31 SDSM:41; do
  curl -s "${H[@]}" -X PUT "$API/prd/v3/admin/providers/nmi/message-topics/PUBLISH/${t%%:*}"     -d "{\"topic\": \"v1/g32/@/${t##*:}\"}"
done

curl -s "${H[@]}" -X POST "$API/prd/v3/admin/providers/av/acl-rules" -d '{
  "name": "av.depositor", "roles": ["DEPOSITOR", "ADMIN"],
  "publish": ["MAP|SPAT|SDSM/unsigned/J2735/{publishAgency}/{senderId}", "TIM/unsigned/J2735/@"]
}'
for t in MAP SPAT SDSM; do
  curl -s "${H[@]}" -X PUT "$API/prd/v3/admin/providers/av/message-topics/PUBLISH/$t"     -d "{\"topic\": \"$t/unsigned/J2735/{publishAgency}/{senderId}\"}"
done
curl -s "${H[@]}" -X PUT "$API/prd/v3/admin/providers/av/message-topics/PUBLISH/TIM"   -d '{"topic": "TIM/unsigned/J2735/@"}'
```

jpo-mec-deposit reads these settings only when it starts, so restart it after any
change.

## 5. Verify

With a `user` token, then a `depositor` token:

```bash
curl -s -H "Authorization: Bearer $USER_TOKEN" "$API/prd/v3/providers" | jq
curl -s -H "Authorization: Bearer $USER_TOKEN" "$API/prd/v3/providers/av/acl-rules" | jq
curl -s -H "Authorization: Bearer $USER_TOKEN" "$API/prd/v3/providers/av/message-topics" | jq
curl -s -H "Authorization: Bearer $USER_TOKEN" "$API/prd/v3/providers/av/credentials" | jq .credentialRole
curl -s -H "Authorization: Bearer $USER_TOKEN" "$API/prd/v3/providers/av/rest/tim" | head -c 300
```

Check that:

- [ ] `GET /prd/v3/providers` lists `etx`, `nmi` and `av`, and AV shows its REST
      endpoints and a `credentialsPath`.
- [ ] AV ACL rules show the configured agencies, e.g. `PSM/unsigned/J2735/DDOT/@` and
      `MAP/unsigned/J2735/DDOT|Raven/+`.
- [ ] AV message topics list publish BSM and PSM, and subscribe BSM, MAP, PSM, SDSM,
      SPAT and TIM, each with the expected `payloadEncoding`.
- [ ] The `user` token gets `"credentialRole": "USER"` and the `depositor` token gets
      `DEPOSITOR` (if a depositor set exists).
- [ ] The proxy returns AV data.
- [ ] Only ciphertext is stored:
      ```bash
      docker compose exec -T postgres sh -c 'psql -U "$POSTGRES_USER" -d "$POSTGRES_DB" -c \
        "select credential_role, left(mqtt_password_enc, 3) as prefix, key_version from mqtt_provider_credentials"'
      ```
      Every `prefix` is `v1:` (or the current key version).
- [ ] The v2 endpoints are unchanged, e.g. `GET /prd/v2/acl-rules`.
- [ ] Broker smoke test with the returned MQTT credentials:
      ```bash
      mosquitto_sub -h v2x.aitoms.net -p 1883 -u '<username>' -P '<password>' -t 'MAP/unsigned/J2735/DDOT/#' -C 1 -W 60
      ```

Record the results on the deployment ticket.

## Rollback

- **Disable AV** (immediate, no redeploy):
  `curl -s "${H[@]}" -X POST "$API/prd/v3/admin/providers/av/disable"`
- **Redeploy the previous image** if needed. Older code ignores the new tables, so
  the migration does not have to be reverted.

## Rotating the encryption key

Rotate when the key may have been exposed, when someone with access to it leaves, or
when policy requires it.

1. Read each role's current credentials (each reveal is audit-logged):
   `curl -s "${H[@]}" "$API/prd/v3/admin/providers/av/credentials/USER?reveal=true"`
2. Generate a new key, set `PROVIDER_CREDENTIALS_ENCRYPTION_KEY`, increase
   `PROVIDER_CREDENTIALS_KEY_VERSION`, and redeploy.
3. Re-enter each role's credentials with `PUT .../credentials/{role}`.
4. `GET /prd/v3/admin/providers/av/credentials` shows `"staleKey": true` for any set
   still written with the old key. Repeat step 3 until none are left.

Until step 3 is done, the app gets `503` for those credentials.

## Troubleshooting

| Symptom | Cause | Fix |
|---|---|---|
| `503` from credentials or the proxy | Encryption key missing, or values written with a different key or version | Set the key; re-enter credentials flagged `staleKey` |
| `503` from `/acl-rules` | A rule uses a variable with no value, or no longer fits its subscribe limit (e.g. after an env change) | Set the variable with `PUT .../topic-variables/{name}`, or fix the rule |
| `502` from the proxy | AV rejected our credentials, AV is unreachable, or no REST credentials apply to the caller's role | Check the REST credentials and base URL; see the API log |
| `504` from the proxy | AV did not respond within `PROVIDER_REST_PROXY_TIMEOUT` | Check AV; raise the timeout if needed |
| `404` from `/credentials` | No MQTT credentials for the caller's role or any role below it | Add a set for that role or for `USER` |
| `409` on a topic variable change | The change would break an ACL rule, or make a publish message topic resolve to several topics | Raise the rule's `subscribeLimit` first, or use fewer values; `publishAgency` must have one value |
| `409` on an ACL rule change or delete | A message topic would no longer be allowed by any rule | Change or delete that message topic first |
| `400` on a message topic change | Unknown message type, the topic isn't allowed by an ACL rule, or a publish topic has wildcards or alternatives | Use a code such as `MAP`, and a topic the rule allows |
| `503` from `/message-topics` | A message topic no longer resolves (e.g. `AV_PUBLISH_AGENCIES` now lists two agencies) | Fix the variable, or the topic with `PUT .../message-topics/{direction}/{type}` |
| App decodes garbage from a topic | The topic's `payloadEncoding` doesn't match what AV sends | Set it to `HEX` or `BINARY` (step 4.5) |
| AV missing from `/prd/v3/providers` | AV is disabled or deleted | `POST .../av/enable`, or recreate it with `POST /prd/v3/admin/providers` |

Admin access to credentials is logged to the
`usdot.v2x.app.api.audit.ProviderCredentials` logger (admin, provider, role, time;
never the value).
