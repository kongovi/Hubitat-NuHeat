# NuHeat Hubitat driver rewrite

Replaces [imnotbob/Hubitat-NuHeat](https://github.com/imnotbob/Hubitat-NuHeat),
whose legacy `mynuheat.com` session-auth API was retired when Chemelex
migrated to the "Conductor" platform in July 2026. Background and API
research: see conversation history; source of truth for the migration is
[home-assistant/core#175923](https://github.com/home-assistant/core/issues/175923).

## Status: scaffold, untested against a live account

Chemelex has issued a Client ID/Secret (Authorization Code grant,
`openapi`+`offline_access`+`openid` scope). **The real credentials go into
the NuHeat Conductor app's own setup page on your hub - never into this
repo.** The `.gitignore` blocks the common accidental-commit patterns, but
the source of truth is: don't put the downloaded Chemelex JSON anywhere
under this directory.

### Confirmed against live sources (not just AI-summarized docs)

Checked the OIDC discovery document
(`https://identity.nam.mynuheat.com/.well-known/openid-configuration`), the
issued client config JSON, the raw `/api/v2/swagger.json` schema, and
NuHeat's own developer docs at `https://api.mynuheat.com/`:

- Token endpoint really is `/connect/token`.
- `offline_access` scope is required to get a refresh token back
  (`allowOfflineAccess: true` on the client); `openid` is also required per
  NuHeat's own docs for this grant type. Both added to `OAUTH_SCOPE`.
- Refresh tokens are one-time-use (`refreshTokenUsage: 1`, sliding 15-day
  window) - the app warns if a refresh doesn't come back with a new one.
- No PKCE required (`requirePkce: false`).
- All `/api/v2` field names in the code (`serialNumber`, `currentTemperature`,
  `setPointTemperature`, `isHeating`, `mode`, `errorState`, `temperature`,
  `holdUntil`, `temperatureType`, ...) match the real schema exactly,
  including the `additionalProperties: false` constraint on the three Mode
  request bodies (no stray fields allowed).
- `setPointTemp: 3000` in NuHeat's own v1 docs example (a plausible 30.00°C
  floor setpoint) corroborates the hundredths-of-a-degree-C math ported from
  the old driver.
- The 1-23 hour limit on `setHeatingSetpointWithHoldHours` matches a real
  documented constraint ("as long as it is within the following 23 hours").

### Bugs this review caught and fixed

- `apiGet()` was typed to return a `Map`, but `GET /api/v2/Thermostat`
  (no serial) returns a JSON **array** per the confirmed schema - would have
  thrown a `ClassCastException` the first time discovery ran. Now untyped.
- `404` on the thermostat-list endpoint is documented as "list is empty,"
  not an error - `apiListThermostats()` now returns `[]` for that case
  instead of logging a failure.
- `holdUntil`'s date formatting used Java's `Z` pattern letter, which emits
  `+0000` (RFC 822 style) - NuHeat's docs show `2018-09-14T07:58:51Z`
  (literal `Z`). Fixed to emit a literal `Z` since the time is already
  normalized to GMT.

### Still genuinely unverifiable without a live login

The v2 schema declares `temperatureType` as an enum `[0, 1]` with no
description anywhere, and `mode` as a plain `int32` with no enum ref at all -
these aren't gaps in this review, they're gaps in NuHeat's own published
schema. `apiGetAccount()` (returns `temperatureScale`, e.g. "F"/"C") is
wired up as a diagnostic to help pin down `temperatureType` empirically once
you're testing live.

## Installation

**Each file goes into a different Hubitat code editor. They are not
interchangeable, and Hubitat will not stop you from putting a file in the
wrong one:**

| File | Goes into | Not into |
|---|---|---|
| `NuHeat_Conductor_App.groovy` | **Apps Code** → New App | ~~Drivers Code~~ |
| `NuHeat_Thermostat_Driver.groovy` | **Drivers Code** → New Driver | ~~Apps Code~~ |

If you paste/import the App file into Drivers Code by mistake, you'll get
exactly this error on save:

```
No signature of method: Script1.definition() is applicable for argument
types: (java.util.LinkedHashMap) values: [[name:NuHeat Conductor, ...]]
on line 19
```

That's not a bug in the code - Drivers require `definition(...)` to be
called inside a `metadata { }` block with a closure; Apps call it bare at
the top level (exactly what's on line 19 of the App file). Seeing this error
means: delete what you just created, and redo it in the other editor.

Steps:

1. **Drivers Code** → New Driver → paste in `NuHeat_Thermostat_Driver.groovy`
   → Save.
2. **Apps Code** → New App → paste in `NuHeat_Conductor_App.groovy` → Save.
   (Both can also be loaded via Hubitat's "Import" button with this repo's
   raw GitHub URL, now that the repo is public - same file-to-editor rule
   applies.)
3. On the app you just saved: **⋮** menu (top right) → **OAuth** → **Enable
   OAuth In App** → **Update**.
4. **Apps** → **Add User App** → **NuHeat Conductor** → enter the real
   Client ID/Secret from Chemelex directly into the form (not the
   downloaded file itself) → authorize.

`oauth-stub-app.groovy` is a leftover throwaway used earlier to confirm
OAuth enables cleanly on this hub - not part of the real integration, safe
to ignore or delete.

## Next steps

1. Complete the install/authorize steps above, confirm `state.authToken`
   gets set in `oauthCallback()`.
2. Call `apiListThermostats()` / `apiGetThermostat()` and sanity-check the
   real JSON - field names are confirmed, but worth a look.
3. Set a heating setpoint via `apiSetModeHold`/`apiSetModeManual` and figure
   out the two genuinely undocumented pieces:
   - what `temperatureType` (0 vs 1) actually means - try `apiGetAccount()`
     first for a `temperatureScale` hint, then confirm by setting a known
     value and checking what comes back / what the physical thermostat shows
   - whether the `mode` enum on read really is 1=Auto/2=Hold/3=Manual
4. Decide what to do about the two features the old driver had that v2's
   `ThermostatModel` confirmably doesn't expose (checked the raw schema,
   not just docs):
   - `home`/away, sourced from `GroupAwayMode` in the old API - no v2 field.
     Possibly needs a v1 call.
   - Per-thermostat `MinTemp`/`MaxTemp` - not in v2's schema either.
     Currently just a user-set preference default (`defaultMinTemp`).
5. Optional new functionality once the core works: v1-only `EnergyLog`
   endpoints for usage history; auto-discovery already ships in the
   `devicesPage` checkbox list.
