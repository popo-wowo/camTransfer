# Android remembered reconnect evidence — 2026-10-26

## Proven barrier and limits

The installed candidate was the `7e07da91ba79` APK. The capture directory is
`tmp/device-logs/android-final-integration/20261026-164836-1272698e-67ecba3f97c1/`.
`diagnostic-live.log` contains repeated complete-history snapshots; only unique
lines dated `2026-10-26` between 18:00 and 21:59 were used. `logcat.log` supplies
the corresponding GATT callbacks. Earlier capture history is not evidence for
this APK.

| Time | Observation | What it establishes |
| --- | --- | --- |
| 20:54:27 | Saved record, BLE address and registered terminal name present; terminal cache repair=false; registration guard passes | The observed failure is not a missing local record or absent terminal-name cache |
| 20:54:32–37 | Direct endpoint times out after 5 s; scan endpoint receives GATT status=133 | BLE transport failure; no camera registration rejection was observed |
| 20:55:09 | GATT discovery/metadata complete; remembered mode selected; Wi-Fi credentials read; `PAIRED_OR_RECONNECTED` completes | A subsequent attempt passes the BLE connection barrier |
| 20:55:29–55 | Image-transfer and launch writes return success; repeated fresh AP characteristic reads return two-byte values but `readyToJoinWifi=false`; 12 s windows expire | Failure is at camera AP readiness, before Android Wi-Fi join or PTP |
| 20:56:00 | User fresh-pair reset removes system bond and local registration | This changes several variables simultaneously |
| 20:56:25–29 | Fresh secure pairing writes connected terminal name and identification ACK; registration saved | Fresh pairing authorization differs from remembered reconnect |
| 20:56:38–39 | AP notification arrives and readiness succeeds after 7561 ms | Fresh-pair path reaches AP ready on this occasion |

The AP failure root cause is **unresolved**. Fresh pairing changed system bond,
terminal-name suffix, secure authorization and camera pairing mode together.
The capture does not isolate which mattered. A successful GATT characteristic
write is not proof of camera application acceptance. The original logs record
only AP byte length and readiness, so they cannot distinguish off, launching,
or another non-ready value.

Repeated `Read a68e3f66: status=0 len=2` lines in `logcat.log` exclude a stale
notification cache as the cause of the observed 20:55 failure. The old 8502
fresh-read proposal is therefore not imported as a repair for this incident.
The old `db6ce45` and `49977dea` implementations also skip pairing writes in
remembered mode; their source does not prove that replaying a secure handshake
is necessary. The integration audit already excluded that broad proposal.

## Confirmed classification defect

`CameraConnectionOrchestrator.connectBleEndpoint()` previously turned every
exhausted endpoint route, including timeout and GATT133, into `PAIRING_REJECTED`.
That label claimed stronger evidence than the transport actually supplied.
Endpoint cleanup failure received the same label. Explicit typed registration
rejection remains a separate terminal event.

The narrow repair reports exhausted endpoint timeouts as `TIMEOUT`, other GATT
endpoint failures as `BLE_CONNECTION_FAILED`, and failed endpoint cleanup as
`CLEANUP_INCOMPLETE`. The regression tests require GATT133 to stop before
transfer authorization, preserve cleanup accounting, and preserve explicit
typed registration rejection without trying another endpoint. The coordinated
RED run reproduced four expected classification assertion failures; the
explicit-rejection test passed before the repair. Validation after the repair
is recorded separately by the integration owner.

New diagnostic lines record a runtime session UUID and generation, remembered
authorization fact/source, handshake mode and handshake reuse decision. AP
observations use only `MISSING`, `MALFORMED`, `LAUNCHING`, `READY`, or
`OTHER_NOT_READY`, with `notification_cache`, `gatt_read`, or `unavailable` as
the source. GATT state callbacks record numeric status/state and whether the
callback belongs to the currently held GATT. These lines contain no terminal
name, serial, Bluetooth address, credential or identification payload. They
add evidence without changing pairing writes, AP reads, timeouts or handoff
criteria.

## Remaining device acceptance

Preserve the current pairing record and system bond. Cold start the updated APK
and reconnect to the same camera without entering fresh pairing or clearing
records. Correlate the runtime connection session/generation, remembered
authorization fact and source, actual handshake mode, GATT callback status and
AP symbolic state/source. Confirm whether the camera changes AP state after
launch and whether a notification or fresh read supplies the transition.
Do not infer a required secure write solely from characteristic presence or
from the difference between fresh pairing and remembered mode.

No APK installation, device mutation, commit or push was performed by the
pairing investigation. This evidence does not certify normal update/cold-start
reconnect as repaired.
