# Design: Runtime MQTT Provider Configuration (AV, ETX, NMI)

| | |
|---|---|
| **Status** | Draft for peer review |
| **Component** | v2x-app-api. Mobile app changes are tracked separately. |
| **Review** | Comment inline on the PR. |

## 1. Background

The mobile app works with three MQTT brokers today, and it learns about each one in a different way:

- **ETX/Thingspace** is configured through v2x-app-api:
  - `POST /prd/v2/connection` returns the broker URL.
  - `GET /prd/v2/acl-rules` returns the topic permissions.
- **NMI** (National Mobility Interchange) is **hardcoded in the app**: host, port, topic layout and payload format. Changing any of these requires a new app build.
- **Ettifos OBU** (the broker embedded in an Ettifos on-board unit) is **configured in the app's settings**: the user enters the address of their OBU, typically an IP.

**AV** is a new broker that must be added. It differs from the existing ones:

- MQTT connections need a username and password.
- The app needs TIM data from AV's REST API, which requires credentials that must not be placed on devices.
- Topics include an agency level. There is more than one agency (`DDOT`, `Raven`). The agencies the app publishes to and subscribes to must each be changeable without an app release.

| | ETX | NMI (existing, hardcoded) | AV (new) |
|---|---|---|---|
| Connection | From `POST /prd/v2/connection` | `mqtt.us.mobilityinterchange.com`, `tcp:1883` | `v2x.aitoms.net`, `tcp:1883` |
| MQTT auth | ETX certificate | Anonymous | Username and password |
| Topics | ETX ACL rules | `v1/g32/{geohash path}/{messageId}` | `{MSG}/unsigned/J2735/{agency}/{geohash path}`, and `TIM/unsigned/J2735/{geohash path}` for TIM |
| Payload | Geo-routed proto, unsigned UPER | IEEE 1609.2 signed UPER | Unsigned UPER |
| REST API | Proxied by v2x-app-api (Thingspace) | None | TIM REST API, to be **proxied by v2x-app-api** |

**Providers served by v2x-app-api: ETX/Thingspace, NMI and AV.**

**The Ettifos OBU connection stays configured only in the mobile app.** Each phone may connect to a different OBU, so its address belongs to the device, not the API. If we later want the OBU's shared settings managed centrally, it can become a provider with a `DEVICE` connection source:
- The shared settings would come from the API: port, protocol, topics and payload format.
- The host would still come from the app's settings.

This is a possible future addition and is not included in this design.

## 2. Goals

1. v2x-app-api becomes the single runtime source of the app's MQTT providers: how to connect, which topics are allowed, and which MQTT credentials to use.
2. AV is added. NMI's hardcoded settings move to the API, and ETX is described as a provider.
3. Adding or changing a provider, a topic or an agency is a configuration change, not an app release.
4. Credentials can differ by user role, in the same way ETX registration uses a different vendor ID for depositors.
5. AV REST calls go through a v2x-app-api proxy, so REST secrets stay on the server.
6. Credentials are encrypted at rest, masked in admin views unless an admin explicitly reveals them, and never written to logs.
7. Every existing v2 endpoint keeps its current behavior.

## 3. Overview

```mermaid
flowchart LR
    App[Mobile app]
    Admin[Admin]
    subgraph API[v2x-app-api]
        V2["/prd/v2/** (unchanged)"]
        V3["/prd/v3/providers/**"]
        PX["REST proxy"]
        ADM["/prd/v3/admin/providers/**"]
    end
    DB[(Postgres)]
    TS[Thingspace / ETX]
    AVR[AV REST API]
    Brokers[(ETX, NMI, AV brokers)]

    App --> V2 & V3 & PX
    Admin --> ADM
    V3 & ADM & PX --> DB
    V2 -- "server-held credentials" --> TS
    PX -- "server-held credentials" --> AVR
    App -- MQTT --> Brokers
```

**What the provider API gives the mobile app:**

| Capability | Endpoint | Used by |
|---|---|---|
| Provider list: connection settings and payload format | `GET /prd/v3/providers` | ETX, NMI, AV |
| ACL rules: the topics the app may publish and subscribe to | `GET /prd/v3/providers/{key}/acl-rules` | ETX, NMI, AV |
| MQTT credentials for the caller's role | `GET /prd/v3/providers/{key}/credentials` | AV. NMI is anonymous, and ETX uses its certificate. |
| Short-lived MQTT token for the caller (planned) | `POST /prd/v3/broker/token`, linked by `tokenPath` | This repository's own broker, [V2X-MB](mqtt-broker.md) |
| Device registration (returns the client certificate) and connection (returns the MQTT URL) | `/prd/v3/providers/{key}/registration`, `/prd/v3/providers/{key}/connection` | ETX |
| REST proxy to the provider's REST API | `/prd/v3/providers/{key}/rest/{endpoint}` | AV (TIM) |

**Interactions outside this API:**
- ETX registration and connection are also available as v3 provider endpoints (above). They use the same code and bodies as `/prd/v2/registration` and `/prd/v2/connection`, which stay for current app builds.
- There are no other provider-specific interactions.
- MQTT messages never pass through v2x-app-api. The app connects to each provider's broker directly.

**At startup, the app:**
1. Lists the providers.
2. Fetches each provider's ACL rules and, where needed, its MQTT credentials or token. For ETX it registers the device (once, to get its certificate) and calls the connection endpoint to get the broker URL.
3. Connects to each broker.

## 4. Topic templates

**Each provider defines its own topic structure on its own broker.** v2x-app-api does not proxy MQTT traffic to providers' brokers. (The repository's own broker, [`mqtt-broker/`](mqtt-broker.md), is separate.) Topic templates are how the API describes each provider's real topics to the app:
- `@` and `{name}` are notation used only in API responses.
- They are replaced before anything is sent to a broker: the API substitutes `{name}`, and the app expands `@`.
- Brokers only ever see the provider's real topic names.

For example, the template `MAP/unsigned/J2735/{subscribeAgency}/+` describes AV's real MAP topics, such as `MAP/unsigned/J2735/DDOT/2062`, where the last level is the sender's ID. AV's TIM topics use the geohash instead: `TIM/unsigned/J2735/@` describes `TIM/unsigned/J2735/d/p/3/w/j/z/b`.

Templates use the existing **ETX ACL syntax**, so the app's current ACL handling still applies. Two tokens are added:

| Token | Meaning | Expanded by |
|---|---|---|
| `\|`, `+`, `*`, `#` | Unchanged from ETX: alternatives within a level, and wildcards. | App or broker |
| **`@`** *(new)* | Geohash path. It fills a whole topic level and expands into one level per geohash character. | App |
| **`{name}`** *(new)* | Topic variable, such as `{subscribeAgency}`. It fills a whole level and is replaced by its configured value or values. | API, before responding |

`{senderId}` is reserved. It is allowed only in publish topics, the API leaves it in place, and the publisher replaces it with its own ID. For example, jpo-mec-deposit publishes `MAP/unsigned/J2735/DDOT/{senderId}` to `MAP/unsigned/J2735/DDOT/2062`.

Only `ETX_CONNECTION` publish mappings accept `${clientType}` and `${clientSubtype}`. Each must fill a whole level. Admin and mobile responses keep both tokens literal, even when a provider variable has the same name. The client must substitute its registered type and subtype before publishing. Subscribe mappings and other providers reject these tokens. All other `${…}` placeholders are invalid.

For example, the BSM publish mapping is `vzimp/1/GeoRelevance/${clientType}/${clientSubtype}/Public/j2735_gr/BSM`. Use `PSM` in the final level for PSM.

### 4.1 Topic variables and multiple agencies

- A variable holds **one or more values**. When there are several, the API joins them with `|`, so the app expands them as ordinary ETX alternatives.
- **AV publish and subscribe agencies are configured separately:**
  - Publish templates use `{publishAgency}`.
  - Subscribe templates use `{subscribeAgency}`.

  By default the app publishes only to DDOT and subscribes to both DDOT and Raven.

| | Publish agencies | Subscribe agencies |
|---|---|---|
| Variable | `{publishAgency}` | `{subscribeAgency}` |
| Environment default | `AV_PUBLISH_AGENCIES=DDOT` | `AV_SUBSCRIBE_AGENCIES=DDOT,Raven` |
| Admin override (body is a list of agencies, e.g. `["DDOT", "Raven"]`) | `PUT /prd/v3/admin/providers/av/topic-variables/publishAgency` | `PUT /prd/v3/admin/providers/av/topic-variables/subscribeAgency` |
| Example template | `PSM/unsigned/J2735/{publishAgency}/@` | `MAP/unsigned/J2735/{subscribeAgency}/+` |
| Returned to the app (defaults) | `PSM/unsigned/J2735/DDOT/@` | `MAP/unsigned/J2735/DDOT\|Raven/+` |

- **Where values come from:**
  - An admin override set through the API takes effect immediately, with no redeploy.
  - Otherwise the environment default applies.
  - Deleting an override reverts to the environment default.
- The app publishes each message under every agency in the publish list, and subscribes to every agency in the subscribe list.
- **Allowed values:** each value must be a literal topic level, with no separators, wildcards, `|`, braces or `@`. Values are case-sensitive and must match AV's topics exactly.
- **Consistency is enforced on writes:**
  - A rule can't reference a variable that has no values.
  - A variable's last value can't be removed while a rule still uses it.
  - A value change that would push a rule past its subscribe limit is rejected.

  Together these mean the app never receives an unresolved topic.

### 4.2 Geohash expansion in the app

Each rule includes the settings the app needs to expand `@`:
- number of levels (7)
- publish and subscribe precision (7)
- subscribe grid radius (1, which gives a 3×3 grid)

A single `@` expands to as many levels as the rule specifies. A broker that uses a different geohash depth or precision therefore only needs different rule settings in the API, with no app change and no change to the template syntax.

- **Publish:**
  - Take the geohash of the event location and put one character in each level.
  - A message whose extent spans several cells is published once per cell, with the same message ID.
- **Subscribe:**
  - Subscribe to the device's current cell plus its 8 neighbours.
  - When the device enters a new cell, resubscribe to match the new grid. This is the same approach the app uses for ETX today.

Example for centre cell `dp3wjzb`: `TIM/unsigned/J2735/@` becomes `TIM/unsigned/J2735/d/p/3/w/j/z/b`. The app subscribes to that topic and the same topic for each of the 8 neighbouring cells.

### 4.3 Subscription limit and validation

`subscribeLimit` counts the subscriptions the app actually opens. For each template, that's the number of `|` alternatives, times 9 cells if it contains `@`, summed over all subscribe templates.

| Rule | Subscribe topics | Count |
|---|---|---|
| NMI | `v1/g32/@/31\|19\|18\|41` | 4 × 9 = 36 |
| AV, 2 agencies | PSM, BSM, SDSM, SPAT, MAP × `DDOT\|Raven` ending in `+`, plus TIM with `@` | 5 × 2 + 9 = 19 (limit 99, AV's broker limit) |

When a rule is saved, it is rejected with a 400 if any of these fail:

- `@` appears at most once and occupies a whole level.
- `#` appears only as the last level.
- Publish topics contain no wildcards.
- Precision and grid radius are within their bounds.
- The expanded count fits within `subscribeLimit`.

### 4.4 Message topics and payload encoding

ACL rules say what the broker *allows*. They don't say which message goes on which topic: NMI's single publish rule `v1/g32/@/20|32` covers both BSM (20) and PSM (32). Each provider therefore also has a **message topic** for every message type the app publishes or subscribes to. The app looks a message type up instead of parsing topic names.

Each message topic has:

- a **direction**, `PUBLISH` or `SUBSCRIBE`, and a J2735 **message type** from `j2735_message_ids` (one topic per provider, direction and type);
- a **topic template**, in the same syntax as the ACL rules;
- a **payload format**, defaulting to the provider's (see below);
- a **payload encoding**: `BINARY` for the encoded bytes as-is, or `HEX` for the bytes as a hex string. AV writes some topics each way, so this is set per message, and every seeded topic starts as `BINARY`;
- MQTT client settings for server-side publishers such as jpo-mec-deposit (migration 011): a **QoS** (0–2, default 0) and, for `PUBLISH` topics only, **retain** (default off) and a **message expiry** in seconds (default none).

The payload format says how the J2735 `MessageFrame` (always UPER-encoded) is packaged. It is an enum, set on every provider and optionally overridden per message topic; any other value is rejected with a 400:

| Value | Packaging | Seeded for |
|---|---|---|
| `UNSIGNED_UPER` | The UPER `MessageFrame` on its own, unsigned | AV |
| `IEEE1609_2_SIGNED_UPER` | The UPER `MessageFrame` inside a signed IEEE 1609.2 message | NMI |
| `GEO_ROUTED_PROTO_UNSIGNED_UPER` | The unsigned UPER `MessageFrame` inside ETX's geo-routed protobuf message | ETX |

When an admin saves a message topic, it is rejected with a 400 unless:

- it is a valid template that resolves with the provider's topic variables;
- for `PUBLISH`, it resolves to a single topic (apart from `@`): no wildcards and no `|`;
- it is allowed by at least one active ACL rule of the provider in the same direction. This check is skipped for ETX, whose rules come from Thingspace.

A change to an ACL rule or topic variable that would leave a message topic not allowed, or turn a publish topic into alternatives (for example `publishAgency` → `DDOT`, `Raven`), is rejected with a 409, the same as for the rules themselves.

**Retained messages.** Each provider also has an **MQTT version**, `V3_1_1` (default) or `V5`, which says how server-side publishers connect to it. MQTT 3.1.1 supports retain but has no message expiry interval. To ensure retained messages expire, the API rejects a message topic with a 400 if:

- it sets `retain` or `messageExpirySeconds` and isn't a `PUBLISH` topic, or its provider isn't `V5`;
- it sets `retain` without a `messageExpirySeconds`: every retained message must expire, so a stale one can't stay on the broker forever;
- its QoS isn't 0–2, or its expiry isn't above 0.

An `ETX_CONNECTION` provider is always `V3_1_1` (setting `V5` is a 400), so ETX never has retained topics. Switching a provider to `V3_1_1` (or to `ETX_CONNECTION`) while any of its topics uses retain or an expiry is rejected with a 409; clear those settings first.

AV is `V5`, and its TIM publish topic is set to retain (see the [runbook](../AV_ENABLEMENT_RUNBOOK.md)). Each TIM gets its own topic, `TIM/unsigned/J2735/@/packetId`: jpo-mec-deposit replaces the literal last level `packetId` with the TIM's packet ID, read from the UPER bytes, and publishes it as a retained message. Apps subscribe to `TIM/unsigned/J2735/@/+`, so every current TIM in a cell reaches a new subscriber at once. AV's broker must allow that extra level, and the AV mobile app must accept `+` on the TIM subscription. The migration 010 seed still has `TIM/unsigned/J2735/@`; the runbook moves it, so the switch happens only once AV's broker and app are ready. For retained TIMs, jpo-mec-deposit sets the MQTT 5 Message Expiry Interval on each publish. It uses the smaller of `messageExpirySeconds` and the remaining time until the deployment ends. Without an end time, it uses `messageExpirySeconds` alone. The broker enforces that interval without a separate retained expiry policy.

When a deployment ends naturally, no clear is needed. For early deletion or a payload change, kafka-producer sends the old payload with `expiresAt` set to the epoch. jpo-mec-deposit uses the old packet ID to clear the correct topic with an empty retained publish before any replacement. Changing only the end time updates the expiry on the same topic. A signed (IEEE 1609.2) TIM wraps the MessageFrame, so jpo-mec-deposit can't read its packet ID: signed TIMs in a cell share one `.../none` topic, and the latest one wins.

The mobile endpoints add `mqtt.version` to a provider and `qos`, `retain` and `messageExpirySeconds` to a message topic only when they differ from the defaults (`V3_1_1`, QoS 0, not retained, no expiry), so the mobile app sees the same responses as before. jpo-mec-deposit falls back to its own `MQTT_V5_PROVIDERS` and `MQTT_QOS` settings when they are omitted, so the API and jpo-mec-deposit can be deployed in either order.

| Provider | Publish | Subscribe |
|---|---|---|
| NMI | BSM `v1/g32/@/20`, PSM `v1/g32/@/32` | MAP `…/18`, SPAT `…/19`, TIM `…/31`, SDSM `…/41` |
| AV | PSM, BSM: `{MSG}/unsigned/J2735/{publishAgency}/@`; TIM (`DEPOSITOR`, retained, set up by the runbook): `TIM/unsigned/J2735/@/packetId` | PSM, BSM, SDSM, SPAT, MAP: `{MSG}/unsigned/J2735/{subscribeAgency}/+`; TIM: `TIM/unsigned/J2735/@` as seeded, `TIM/unsigned/J2735/@/+` after the runbook |
| ETX | none yet | none yet |

## 5. API

### 5.1 Versioning

- **`/prd/v2/**` is unchanged.** Current app builds are unaffected.
- **New endpoints live under `/prd/v3/**`** and are served by the same application.
- **ETX reuses the v2 code.** The v3 ETX ACL, registration and connection endpoints call the same logic as `/prd/v2/acl-rules`, `/prd/v2/registration` and `/prd/v2/connection`, with the same request and response bodies, and tests check that both versions behave the same. The deprecated `/prd/v2/registration-connection` has no v3 equivalent.
- **Existing security and request logging already cover `/prd/v3/**`.**

### 5.2 Mobile endpoints

These are open to `USER`, `DEPOSITOR` and `ADMIN`.

| Method | Path | Returns |
|---|---|---|
| GET | `/prd/v3/providers` | Enabled providers: connection info, payload format, and the proxy endpoints available to the caller. No secrets and no upstream URLs. |
| GET | `/prd/v3/providers/{key}/acl-rules` | ACL rules in the ETX format plus the geohash settings, with variables resolved. |
| GET | `/prd/v3/providers/{key}/message-topics` | The topic, payload format and payload encoding for each message type the caller may publish or subscribe to, with variables resolved ([section 4.4](#44-message-topics-and-payload-encoding)). |
| GET | `/prd/v3/providers/{key}/credentials` | MQTT credentials for the caller's role. Sent with `Cache-Control: no-store`. Returns 404 if the provider has none, as with NMI. |
| POST | `/prd/v3/broker/token` | Planned, for `KEYCLOAK_JWT` providers: exchanges the caller's API token for a short-lived broker token. Sent with `Cache-Control: no-store`. Returns 403 if the caller has no `v2x-mb` role. |
| POST, GET, PUT | `/prd/v3/providers/{key}/registration` | ETX only: register a device (device ID and client certificate), check it (`?DeviceID=`), or renew it. Sent with `Cache-Control: no-store`. Returns 404 for providers that are not `ETX_CONNECTION`. |
| POST | `/prd/v3/providers/{key}/connection` | ETX only: report location and network; returns the MQTT URL. |
| *varies* | `/prd/v3/providers/{key}/rest/{endpoint}/…` | REST proxy ([section 6](#6-rest-proxy)). |

<details>
<summary>Example: <code>GET /prd/v3/providers</code></summary>

Null fields are left out. `mqtt.connectionSource` says where the broker address comes from. `STATIC` providers (NMI, AV) have one fixed broker, so its host, protocol, port and TLS setting are included here. For `ETX_CONNECTION` the broker URL is issued per device by Thingspace, so the app gets it from `connectionPath` instead. `mqtt.authType` is `USERNAME_PASSWORD` (credentials from `credentialsPath`), `CLIENT_CERT` (an X.509 client certificate; ETX devices get theirs from `registrationPath`), `KEYCLOAK_JWT` (planned: a token from `tokenPath`, see the V2X-MB example below), or `NONE` for anonymous brokers such as NMI. `credentialsPath` appears only when MQTT credentials exist for the caller's role. `registrationPath` and `connectionPath` appear only for `ETX_CONNECTION` providers. `rest.endpoints` lists only the proxy endpoints the caller may use. The `tim` endpoint is illustrative: the real endpoints will come from AV's OpenAPI spec.

```json
[
    {
        "key": "etx",
        "type": "ETX",
        "displayName": "ETX",
        "enabled": true,
        "mqtt": { "connectionSource": "ETX_CONNECTION", "authType": "CLIENT_CERT" },
        "payloadFormat": "GEO_ROUTED_PROTO_UNSIGNED_UPER",
        "aclRulesPath": "/prd/v3/providers/etx/acl-rules",
        "messageTopicsPath": "/prd/v3/providers/etx/message-topics",
        "registrationPath": "/prd/v3/providers/etx/registration",
        "connectionPath": "/prd/v3/providers/etx/connection"
    },
    {
        "key": "nmi",
        "type": "NMI",
        "displayName": "OmniTrust National Mobility Interchange",
        "enabled": true,
        "mqtt": { "connectionSource": "STATIC", "host": "mqtt.us.mobilityinterchange.com", "protocol": "tcp", "port": 1883, "tls": false, "authType": "NONE" },
        "payloadFormat": "IEEE1609_2_SIGNED_UPER",
        "aclRulesPath": "/prd/v3/providers/nmi/acl-rules",
        "messageTopicsPath": "/prd/v3/providers/nmi/message-topics"
    },
    {
        "key": "av",
        "type": "AV",
        "displayName": "AV",
        "enabled": true,
        "mqtt": { "connectionSource": "STATIC", "host": "v2x.aitoms.net", "protocol": "tcp", "port": 1883, "tls": false, "authType": "USERNAME_PASSWORD" },
        "rest": {
            "endpoints": {
                "tim": { "path": "/prd/v3/providers/av/rest/tim", "methods": ["GET"] }
            }
        },
        "payloadFormat": "UNSIGNED_UPER",
        "aclRulesPath": "/prd/v3/providers/av/acl-rules",
        "messageTopicsPath": "/prd/v3/providers/av/message-topics",
        "credentialsPath": "/prd/v3/providers/av/credentials"
    }
]
```
</details>

<details>
<summary>Example: <code>GET /prd/v3/providers/nmi/acl-rules</code></summary>

```json
[
    {
        "name": "nmi.mobile.default",
        "subscribeLimit": 36,
        "publishRateLimit": 10,
        "geohash": { "symbol": "@", "levels": 7, "publishPrecision": 7, "subscribePrecision": 7, "subscribeGridRadius": 1 },
        "publish": [
            "v1/g32/@/20|32"
        ],
        "subscribe": [
            "v1/g32/@/31|19|18|41"
        ]
    }
]
```
</details>

<details>
<summary>Example: <code>GET /prd/v3/providers/av/acl-rules</code></summary>

```json
[
    {
        "name": "av.mobile.default",
        "subscribeLimit": 99,
        "publishRateLimit": 10,
        "geohash": { "symbol": "@", "levels": 7, "publishPrecision": 7, "subscribePrecision": 7, "subscribeGridRadius": 1 },
        "publish": [
            "PSM/unsigned/J2735/DDOT/@",
            "BSM/unsigned/J2735/DDOT/@"
        ],
        "subscribe": [
            "PSM/unsigned/J2735/DDOT|Raven/+",
            "BSM/unsigned/J2735/DDOT|Raven/+",
            "SDSM/unsigned/J2735/DDOT|Raven/+",
            "SPAT/unsigned/J2735/DDOT|Raven/+",
            "MAP/unsigned/J2735/DDOT|Raven/+",
            "TIM/unsigned/J2735/@"
        ]
    }
]
```
</details>

<details>
<summary>Example: <code>GET /prd/v3/providers/av/message-topics</code></summary>

Only topics allowed by the caller's ACL rules are listed, sorted by message type. Entries whose topic contains `@` also have a `geohash` object with the settings of the ACL rule that allows them, left out here for brevity. Here an admin has switched AV's `SUBSCRIBE`/`MAP` topic to `HEX`; the subscribe list is shortened.

```json
{
    "provider": "av",
    "publish": [
        { "messageType": "BSM", "messageId": 20, "topic": "BSM/unsigned/J2735/DDOT/@", "payloadFormat": "UNSIGNED_UPER", "payloadEncoding": "BINARY" },
        { "messageType": "PSM", "messageId": 32, "topic": "PSM/unsigned/J2735/DDOT/@", "payloadFormat": "UNSIGNED_UPER", "payloadEncoding": "BINARY" }
    ],
    "subscribe": [
        { "messageType": "MAP", "messageId": 18, "topic": "MAP/unsigned/J2735/DDOT|Raven/+", "payloadFormat": "UNSIGNED_UPER", "payloadEncoding": "HEX" },
        { "messageType": "TIM", "messageId": 31, "topic": "TIM/unsigned/J2735/@", "payloadFormat": "UNSIGNED_UPER", "payloadEncoding": "BINARY" }
    ]
}
```
</details>

<details>
<summary>Example: <code>GET /prd/v3/providers/av/credentials</code></summary>

`credentialRole` shows which role's credential set was selected. This response contains MQTT credentials only. REST credentials never leave the server.

```json
{
    "provider": "av",
    "credentialRole": "DEPOSITOR",
    "mqtt": { "username": "…", "password": "…" },
    "updatedAt": "2026-11-10T12:00:00Z"
}
```
</details>

<details>
<summary>Example: V2X-MB provider and token (planned)</summary>

[V2X-MB](mqtt-broker.md), this repository's own broker, is listed like any other `STATIC` provider, with `authType` `KEYCLOAK_JWT` and a `tokenPath`. The host and payload format here are examples.

```json
{
    "key": "v2x-mb",
    "type": "V2X_MB",
    "displayName": "V2X Message Broker",
    "enabled": true,
    "mqtt": { "connectionSource": "STATIC", "host": "mqtt.example.com", "protocol": "ssl", "port": 8883, "tls": true, "authType": "KEYCLOAK_JWT", "version": "V5" },
    "payloadFormat": "UNSIGNED_UPER",
    "aclRulesPath": "/prd/v3/providers/v2x-mb/acl-rules",
    "messageTopicsPath": "/prd/v3/providers/v2x-mb/message-topics",
    "tokenPath": "/prd/v3/broker/token"
}
```

`tokenPath` appears only for `KEYCLOAK_JWT` providers, and only when the caller's API token carries a `v2x-mb` role. A newly assigned role therefore shows up after the user's next sign-in. The provider list never contains the token itself, and these providers have no `credentialsPath`.

`POST /prd/v3/broker/token`, sent with the API token and no body, returns:

```json
{ "username": "jdoe", "token": "eyJ…", "expiresIn": 3600 }
```

The client sends `username` as the MQTT username and `token` as the MQTT password. `expiresIn` is in seconds; the client gets a new token and reconnects before then (see [Renewing tokens](mqtt-broker.md#renewing-tokens)).
</details>

<details>
<summary>Example: ETX registration and connection</summary>

ETX authenticates devices with a client certificate instead of MQTT credentials. `POST /prd/v3/providers/etx/registration` with `{"ClientType": "Vehicle", "ClientSubtype": "PassengerCar"}` returns the device ID and certificate, sent with `no-store` because it includes the private key:

```json
{
    "DeviceID": "f7306888-94c9-478b-a076-bba9378563a9",
    "Certificate": {
        "ExpirationTime": "…",
        "cert.pem": "-----BEGIN CERTIFICATE-----…",
        "key.pem": "-----BEGIN PRIVATE KEY-----…",
        "ca.pem": "-----BEGIN CERTIFICATE-----…"
    }
}
```

`POST /prd/v3/providers/etx/connection` with `{"DeviceID": "…", "lat": "42.29", "long": "-83.61", "NetworkType": "non-VZ"}` returns the broker to connect to:

```json
{ "MqttURL": "…" }
```

The bodies are the same as the v2 endpoints, so the app can reuse its existing ETX models.
</details>

### 5.3 Admin endpoints (`ADMIN` only)

These follow the conventions of the existing admin endpoints: POST upserts a record, and DELETE soft-deletes it.

| Resource | Path under `/prd/v3/admin/providers` | Operations |
|---|---|---|
| Providers | `/`, `/{key}` | List, get, upsert, delete, enable/disable |
| ACL rules | `/{key}/acl-rules[/{name}]` | List, upsert (validated), delete |
| Topic variables | `/{key}/topic-variables[/{name}]` | List effective values, set a value list, revert to the default |
| Message topics | `/{key}/message-topics[/{direction}/{messageType}]` | List, get, set with `PUT` (topic, payload format, payload encoding), delete |
| REST endpoints | `/{key}/rest-endpoints[/{name}]` | List, upsert, delete the proxy allowlist |
| Credentials | `/{key}/credentials[/{role}]` | Masked list; read plaintext for one role (`/{key}/credentials/{role}?reveal=true`); set/rotate and delete, per role |

## 6. REST proxy

### 6.1 How it works

The app calls `/prd/v3/providers/{key}/rest/{endpoint}/…`. v2x-app-api forwards the request to the provider's configured REST endpoint and adds the upstream credentials for the caller's role ([section 7](#7-credentials)). It then returns the response to the app.

- **Allowlisted endpoints only.**
  - The upstream base URL and the endpoint paths come from admin configuration, never from the request.
  - Each endpoint has allowed HTTP methods and can be limited to certain roles.
  - Path traversal is rejected.
- **The caller's token is never forwarded.**
  - Only a small allowlist of request and response headers is passed through.
  - Upstream auth supports Basic, API key, Bearer and OAuth2 client credentials, with OAuth2 tokens cached.
- **Errors are mapped to make the cause clear.** If the upstream rejects our credentials, the app gets a 502, because this is a server problem rather than the caller's. An upstream timeout returns a 504.
- **Endpoints come from AV's OpenAPI spec.** AV will provide the spec. The endpoints, methods and auth type will be configured from it, and none are seeded until it arrives.

### 6.2 Same approach as the existing Thingspace proxy

v2x-app-api already sits between the app and Thingspace. The AV proxy follows the same model.

| | Thingspace (existing) | AV (proposed) |
|---|---|---|
| Upstream credentials | OAuth2 client key/secret and M2M login, held by the API | AV REST credentials, held by the API (encrypted in the database) |
| What the app holds | Its Keycloak token only | Its Keycloak token only |
| Token handling | API obtains and caches access and session tokens | API adds Basic/API-key/Bearer auth, or obtains and caches OAuth2 tokens |
| Role-specific behavior | Depositors use a different vendor ID | Credential set chosen by role |
| Server-side controls | Registration limits, ACL subscribe filter, response mapping | Endpoint allowlist, method and role scoping. Mapping or filtering can be added later. |

**Benefit: AV changes are absorbed in the API instead of in app builds.** The app depends only on the stable v2x-app-api path. Each of these is a configuration change, or at most an API deployment, with no new app build:

- Rotating or replacing AV credentials, or giving a role its own credentials.
- Changing AV's base URL, its auth scheme, or the upstream path of an endpoint.
- Adding, removing or restricting endpoints.
- Adapting to a new AV API version by remapping, or by transforming requests and responses in the API.
- Adding rate limiting, caching or response filtering later. The ACL subscribe filter was added for ETX the same way.

## 7. Credentials

### 7.1 Credential sets by role

- A provider can have one credential set per role: `USER`, `DEPOSITOR` or `ADMIN`.
- A set can contain MQTT credentials (returned to the app), REST credentials (used only by the proxy), or both.
- **Selection order:** `ADMIN → DEPOSITOR → USER`. The caller gets the first set that exists for a role they hold, working down the chain. For example, an admin with no admin set gets the depositor set.
- MQTT and REST credentials are selected independently. This lets a role have its own MQTT login while sharing a REST credential.
- If no set applies, the credentials endpoint returns 404 and authenticated proxy calls fail with a 502. Both cases are logged.

### 7.2 Security

- **Encrypted at rest** with AES-256-GCM, using a random IV per value and a key version prefix. The key comes from the environment (`PROVIDER_CREDENTIALS_ENCRYPTION_KEY`) and is never committed.
- **If the key is missing or wrong,** the application still starts. The credential and proxy features return 503, and the rest of the API is unaffected.
- **Key rotation** is a manual procedure, used when the key may have been exposed, someone with access to it leaves, or policy requires it:
  1. Read the current credentials through the admin API.
  2. Change the key and bump the version, then redeploy.
  3. Re-enter the credentials.

  The version prefix shows which stored values were encrypted under an old key.
- **Admins can read secrets.**
  - By default, admin views mask values.
  - An admin can request one role's credentials in plaintext with `?reveal=true`.
  - Reveal responses are sent with `no-store`.
  - Each reveal is audit-logged with the admin, provider, role and time, but never the value.
- **Only MQTT credentials ever reach devices.** They are served over HTTPS from a dedicated endpoint with `no-store`. REST credentials never leave the server.
- **No secrets in logs.**
  - The existing error logging saves the bodies of failed POST/PUT requests to the database. Admin credential requests must be excluded from this, and a test must cover it.
  - Credential responses and outgoing auth headers are never logged.
- **No secrets in SQL, sample env files or docs.**
- **Remaining risk:** MQTT credentials are shared within a role, so a leaked credential works for anyone with that role. Role-specific sets limit how far a leak spreads, and rotation plus AV's broker ACLs mitigate it further.

## 8. Data model

The new tables are added by migration `010_add_mqtt_providers.sql`, following the style of the existing migrations (idempotent, with audit columns and triggers). There are no changes to existing tables.

| Table | Purpose |
|---|---|
| `mqtt_providers` | Key, type, enabled flag, MQTT connection, MQTT auth type (`NONE`, `USERNAME_PASSWORD` or `CLIENT_CERT`; `KEYCLOAK_JWT` is planned with V2X-MB), MQTT version (`V3_1_1` or `V5`, migration 011), payload format (`UNSIGNED_UPER`, `IEEE1609_2_SIGNED_UPER` or `GEO_ROUTED_PROTO_UNSIGNED_UPER`), REST base URL and auth type |
| `mqtt_provider_rest_endpoints` | Proxy allowlist: name, upstream path, allowed methods, roles |
| `mqtt_provider_acl_rules` and topic child tables | Limits, geohash settings, role scoping, publish and subscribe templates |
| `mqtt_provider_topic_variables` | Admin overrides: an ordered list of values per variable (for example `subscribeAgency` → `DDOT`, `Raven`) |
| `mqtt_provider_message_topics` | One row per (provider, direction, J2735 message type): topic template, optional payload format, payload encoding (`BINARY` or `HEX`); QoS, retain and message expiry (migration 011) |
| `mqtt_provider_credentials` | One row per (provider, role), with encrypted secrets |
| `j2735_message_ids` | Reference mapping of every current J2735 (2024) message type, IDs 18–50, to its code, `DSRCmsgID` and jpo-asn-pojos ASN.1 name, so topics can use any type (for example TIM 31 and RTCM 28, as well as the NMI IDs MAP 18, SPAT 19, BSM 20, PSM 32 and SDSM 41) |

**Seed data** is written so that re-running the migration never overwrites admin changes:

- **etx:** uses the existing connection endpoint. Its ACLs still come from ETX.
- **nmi:** the production host, plus its default rule and message topics.
- **av:** its default rule and message topics (all `BINARY`), seeded **disabled**. An admin enables it after configuring REST endpoints from AV's spec and entering credentials.
- No secrets are seeded.

**kafka-producer publish loop.** kafka-producer caches the active deployments that haven't reached their `geofence_deployments.expires_at`, one message per geohash, and rebuilds the cache on each `table_updates` notification. Every second it:

1. drops cached messages that have reached their `expires_at`, without waiting for the API's expiry cleanup (every 5 minutes by default);
2. sends clears for retained messages removed before expiry and retries failed clears on the next tick;
3. sends every message type that isn't retained;
4. sends retained messages (`KAFKA_PRODUCER_RETAIN_MESSAGE_TYPES`, default `TIM`) only when new or when their payload or end time changes. A message counts as sent once Kafka acknowledges it.

The producer keeps acknowledgements in memory, so a restart sends the current set once. There is no periodic refresh. ETX and NMI receive the same updates without retaining them. If the topic limit is shorter than the deployment, new subscribers can miss an active TIM after its retained copy expires.

## 9. Rollout (Leidos VM)

Step-by-step commands are in the [AV enablement runbook](../AV_ENABLEMENT_RUNBOOK.md).

1. Back up the database.
2. Add the encryption key and the default publish and subscribe agency lists to the environment.
3. Apply migrations 010 and 011, then deploy the image.
4. As an admin:
   1. Configure the AV REST endpoints.
   2. Enter credentials for each role.
   3. Move AV's TIM subscription to `TIM/unsigned/J2735/@/+`, once AV's broker and app allow the packet-ID level.
   4. Allow the `DEPOSITOR` role to publish `TIM/unsigned/J2735/@/packetId`, set AV's TIM publish topic to retain with QoS 1 and a `messageExpirySeconds` that covers the intended retention period, then restart jpo-mec-deposit.
   5. Enable AV.
5. Verify:
   - The provider list is correct.
   - The ACL rules reflect the configured publish and subscribe agencies.
   - `USER` and `DEPOSITOR` tokens each receive their own credential set.
   - The proxy returns AV data.
   - Only ciphertext is stored in the database.
   - The v2 endpoints are unchanged.
   - Broker smoke tests pass.

**Rollback:** disabling AV takes effect immediately, with no redeploy. Redeploying the previous image is also safe, because older code ignores the new tables.

## 10. Testing

- **Unit tests:**
  - Topic validation and subscription counts.
  - Resolution of multi-value variables.
  - Encryption, including round trip, tamper detection and wrong or missing key.
  - Credential selection by role.
  - Proxy behavior: allowlist, method and role checks, header handling, upstream auth, and error mapping, tested against a mock upstream.
  - Credentials are masked by default in admin views.
  - The admin-only reveal returns plaintext and writes an audit log entry.
  - Credentials are kept out of the error log.
  - v2 and v3 ETX parity.
- **Migration test:** idempotency and constraints, in the style of the existing migration tests.
- **Local integration testing:**
  - Admin and mobile flows with each role.
  - The proxy, against AV or a stub built from its OpenAPI spec.
  - v2 regression.
  - Broker smoke tests.
  - Results are recorded on the ticket.

## 11. Alternatives considered

| Alternative | Reason not chosen |
|---|---|
| Config in env or yml only | Every change would need a redeploy, and credentials couldn't be managed at runtime. Env remains for deployment defaults. |
| External secrets manager | None exists in the current deployments. The encryption code is isolated, so it can be swapped in later. |
| App calls AV REST directly | Puts a long-lived REST secret on every device, and ties the app to AV's API. Rejected in review. |
| Generic open proxy | SSRF risk. Only admin-configured endpoints are reachable. |
| One agency list shared by publish and subscribe | Can't receive from an agency without also publishing to it. Separate lists cost one extra variable. |
| One agency per deployment | Doesn't support DDOT and Raven together. Multi-value variables reuse the existing `\|` expansion. |
| One `@` per geohash level (`@/@/@/@/@/@/@`) | The rule's `levels` and precision settings already control the depth. Repeating the token would duplicate that setting and give the parser more to validate. |
| Serve the Ettifos OBU address from the API | Each device may pair with a different OBU, so the address is device-specific. Shared OBU settings could be added later with a `DEVICE` connection source. |
| Structured topic fields instead of templates | Would need a new parser in the app. Templates reuse the existing ACL handling. |

## 12. Implementation plan

Implementation starts after this design is approved. It is delivered as a series of small PRs, each with its own tests and docs, and none of them changes v2 behavior:

1. Credential encryption.
2. Topic template validation and variable resolution, with multi-value support.
3. Database migration 010.
4. Provider domain and admin API (providers, ACL rules, topic variables, REST endpoints).
5. Role-based credentials: admin and mobile endpoints, and redaction from the error log.
6. Mobile v3 provider and ACL endpoints, with ETX delegation.
7. REST proxy.
8. OpenAPI and README updates, plus an AV enablement runbook.

PRs 1–3 are independent of each other. PR 4 depends on 2 and 3, PR 5 on 1 and 4, PR 6 on 4, and PR 7 on 5.
