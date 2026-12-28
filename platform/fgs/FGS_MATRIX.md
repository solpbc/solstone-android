# Foreground Service Matrix

Regenerated from the app manifests — when a manifest's service declaration or permission set changes, update this file in the same change.

The phone and `apps/wear` are maintained Android targets. The older `apps/watch`, glasses/Rokid and Rogbid entries describe parked source and hardware evidence.

Per-app `foregroundServiceType` (never the data-sync type):
- `apps/phone`: `microphone|location|camera|mediaProjection|shortService` (the last captures nothing; see "Subset FGS at entry")
- `apps/wear`: `microphone|location`
- `apps/watch`: `microphone|location|camera`
- `apps/glasses`: `microphone|camera` (the RV203 has no GPS/network location provider)
- `apps/validation-rogbid` (hardware-validation target, not an observer app): `camera|microphone`

## Wear OS

`apps/wear` supports API 30 and later. It requests microphone and coarse location from the visible activity and enters foreground with microphone, plus location only when coarse permission is granted. During a session it requests balanced-power location with a 100 m minimum-distance filter, using the fused provider when available and the network provider as fallback; that filter is not an accuracy guarantee. Only an owner action in the visible app starts capture; boot, the tile and complications do not start it.

## Phone and parked targets

The remaining sections describe the shared observer service used by the phone and the parked targets, not the separate Wear capture service.

API 28-32:
- Required manifest permissions: `FOREGROUND_SERVICE`, `RECORD_AUDIO`, `CAMERA`, plus `ACCESS_COARSE_LOCATION` on phone (`ACCESS_FINE_LOCATION`/`ACCESS_COARSE_LOCATION` on parked watch).
- Notification permission is not runtime-gated.
- Start the observer engine only from the visible launcher after the runtime permissions are granted.

API 33:
- Adds `POST_NOTIFICATIONS` (runtime-gated).
- Start the observer engine only from the visible launcher after the runtime permissions are granted.

API 34+:
- Adds `FOREGROUND_SERVICE_MICROPHONE` and `FOREGROUND_SERVICE_CAMERA` everywhere, plus `FOREGROUND_SERVICE_LOCATION` on phone/watch, and `FOREGROUND_SERVICE_MEDIA_PROJECTION` on phone.
- The service declaration must carry exactly the per-app type list above.
- Microphone, camera, and location access are while-in-use; start the service only from a visible activity or widget/notification action after runtime permissions are granted.
- Media projection is a manifest permission with no runtime permission and is not started from boot, rehydrate, or a widget.

Location behavior:
- Location permission is requested in the launcher alongside audio (phone/watch only).
- While location is on, each segment issues one single-fix request and keeps last-known sampling; it never opens a continuous GPS or location subscription.
- A no-fix window seals an honest zero-file location segment with a gap; it never fabricates a position.

Boot behavior:
- `BOOT_COMPLETED` may re-arm a tappable needs-attention notification only when observing was persisted as desired-on.
- The service cancels that boot attention notification after a successful non-stopping foreground-service start.
- Boot must not start the service or begin microphone input.

Subset FGS at entry:
- At service start (`onStartCommand`), the service computes the satisfiable subset of declared capture foreground types for which runtime permissions are currently granted (`granted ∩ declared`).
- The service enters foreground with the bitwise OR of only the satisfiable types (`ServiceCompat.startForeground`); on API < 29, `ServiceCompat` drops the type mask.
- On the phone, if no type is both wanted and allowed, nothing is captured and the service stops. It first enters the foreground for a moment, because Android ends an app whose foreground start never does. It uses the types it holds permission for; with none, `shortService` on API 34+, which needs no permission, and no type below that.
- On the parked targets, if the satisfiable subset is empty, the service fails closed without calling `startForeground` and posts a needs-attention notification.
- While the service runs, its held types are published in `ObserverForegroundService.heldCaptureForegroundTypes`.
- Registered sources whose capture foreground type was not included at service entry report `FOREGROUND_TYPE_NOT_HELD` in diagnostics when enabled.
