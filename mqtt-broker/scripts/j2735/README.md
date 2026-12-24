# J2735 sample messages

UPER-encoded SAE J2735 (2024) `MessageFrame`s, one per file as hex. `throughput.py`
publishes them as raw bytes on `v1/g32/{geohash path}/{messageId}`.

| File | Message | `messageId` | Bytes |
|------|---------|-------------|-------|
| `BSM_MF.hex` | Basic Safety Message | 20 | 177 |
| `MAP_MF.hex` | MapData | 18 | 1415 |
| `PSM_MF.hex` | Personal Safety Message | 32 | 96 |
| `RSM_MF.hex` | Road Safety Message | 33 | 699 |
| `RTCM_MF.hex` | RTCM Corrections | 28 | 52 |
| `SDSM_MF.hex` | Sensor Data Sharing Message | 41 | 66 |
| `SPAT1_MF.hex`, `SPAT2_MF.hex` | Signal Phase and Timing | 19 | 59, 915 |
| `SRM_MF.hex` | Signal Request Message | 29 | 108 |
| `SSM_MF.hex` | Signal Status Message | 30 | 383 |
| `TIM_MF.hex` | Traveler Information Message | 31 | 1538 |

Add another message by dropping a `<TYPE>_<anything>.hex` file here; `<TYPE>` (without
trailing digits) must be one of the types `throughput.py` knows, and the file's first
two bytes must carry that type's `messageId`.

## Source and license

Copied unchanged (hex only, upper-cased) from the test resources of
[usdot-fhwa-stol/j2735-ffm-java](https://github.com/usdot-fhwa-stol/j2735-ffm-java)
(`j2735-2024-ffm-lib/src/test/resources/j2735ffm/`, commit `f6c5847`), which is licensed
under the Apache License 2.0. They are sample data, not real traffic.
