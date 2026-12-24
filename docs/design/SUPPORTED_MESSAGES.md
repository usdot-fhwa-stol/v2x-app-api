# J2735 messages supported by V2X-MB freshness checks

The broker can check the age of the 23 message types below. The numbers in
parentheses are J2735 MessageFrame IDs. This list covers only the
[freshness check](mqtt-broker.md#j2735-message-freshness). It does not limit
which messages the broker can route.

Set `MQTT_BROKER_J2735_MAX_AGE` to a comma-separated list of codes and age
limits, for example `BSM=2s,SPAT=5s`. An empty setting disables the check.
Only configured types are checked. An unknown configuration code prevents startup.
So does a limit of 59 seconds or more for BSM, PSM or CCM, because the age computed
from milliseconds alone is always lower.

| Message codes and IDs | Generation time source | How the broker interprets it |
| --- | --- | --- |
| BSM (20), PSM (32), CCM (40) | Milliseconds within a minute | The broker infers the UTC minute and allows one second of positive clock skew. It cannot distinguish replays exactly one or more minutes apart. |
| MAP (18), CSR (21), EVA (22), NMEA (24), PDM (25), PVD (26), RSA (27), RTCM (28), TIM (31) | Minute of year | The broker infers the current or previous UTC year, allowing a minute up to five minutes ahead of its own clock, and uses the end of the minute. For TIM, the validity period does not establish generation time. |
| SPAT (19) | Frame minute of year and a single intersection’s minute and milliseconds | One intersection can supply or refine the frame time. If the minutes disagree or the frame contains multiple intersections, the broker uses only the frame minute. |
| ICA (23), SRM (29), SSM (30) | Minute of year and milliseconds within the minute | The broker combines both fields when available. With only one usable field, it applies the corresponding rule above. |
| PDRM (36), TAM (37), SDSM (41), MSCM (42), RUCCM (48), RUCRM (49), TLSM (50) | Calendar date and time | The broker uses the encoded UTC offset when present and assumes UTC otherwise. RUCCM requires exactly one charger. |

If the generation time is missing, unavailable or ambiguous, the broker skips
the age comparison. A malformed clock can still cause rejection.

When changing message support, update this table alongside the code map in
`mqtt-broker/internal/freshness/limits.go` and the clock readers in
`mqtt-broker/internal/freshness/wire/timestamp.go`.
