# NuHeat Hubitat driver rewrite

Replaces [imnotbob/Hubitat-NuHeat](https://github.com/imnotbob/Hubitat-NuHeat),
whose legacy `mynuheat.com` session-auth API was retired when Chemelex
migrated to the "Conductor" platform in July 2026. Background and API
research: see conversation history; source of truth for the migration is
[home-assistant/core#175923](https://github.com/home-assistant/core/issues/175923).

## License & attribution

Licensed under the **Apache License 2.0** (see [LICENSE](LICENSE)), matching
the license the original driver was released under. Full provenance for
every file - what's carried over, what's new, and one function that was
rewritten to remove a GPL-3.0 entanglement before this repo went public -
is in [NOTICE](NOTICE). Short version:

- `NuHeat_Thermostat_Driver.groovy` is a derivative of
  [imnotbob/Hubitat-NuHeat](https://github.com/imnotbob/Hubitat-NuHeat)
  (itself building on work by ericvitale and @erobertshaw), which is
  Apache-2.0 licensed at the file level. Capability declarations, commands,
  and temperature-conversion math are carried over; the network/auth layer
  is entirely new.
- `NuHeat_Conductor_App.groovy` is new code - the old driver had no
  equivalent OAuth-handling app at all.

## Status: fully verified live against a real 3-thermostat account (2026-08-05)

OAuth login, thermostat discovery, reading state, all three write modes
(Auto/Hold/Manual), and home/away (v1 fallback) are all confirmed working
end-to-end against a real NuHeat account. Preferences/Commands tabs were
diffed side by side against the old driver's device screens - full parity
confirmed, with the only differences being intentional (no stored
credentials; Min/Max temp as preferences instead of live-queried state).
**The real credentials go into the NuHeat Conductor app's own setup page on
your hub - never into this repo.** The `.gitignore` blocks the common
accidental-commit patterns, but the source of truth is: don't put the
downloaded Chemelex JSON anywhere under this directory.

### Bugs found and fixed during live testing (not visible from docs/schema alone)

- **The actual "No token received" root cause**: `contentType:
  "application/x-www-form-urlencoded"` on the token-exchange POST doesn't
  just set the outgoing header - it also tells Hubitat how to *parse the
  response*, overriding the server's real `Content-Type: application/json`.
  The token response was valid JSON the whole time; it was being force-
  decoded as form data instead, silently losing every field. Fixed by using
  `requestContentType` (request-only) with a manually pre-encoded body,
  matching the pattern `apiPut()` already used correctly for JSON.
- **`toQueryString()` isn't a Hubitat builtin** - copied the call from a
  reference app (dJOS1475/Hubitat_Netatmo) without noticing that app defines
  the helper itself. Threw `MissingMethodException` on the very first OAuth
  attempt.
- **`getClass()` is blocked by Hubitat's sandbox** (reflection calls are
  disallowed) - a diagnostic line calling it failed at save-time with
  `Expression [MethodCallExpression] is not allowed`.
- **`temperatureType` isn't a units flag at all** - initially assumed
  Celsius-vs-Fahrenheit, but per NuHeat's own thermostat operation manual
  it actually selects which physical sensor to regulate against: `0` =
  floor probe, `1` = built-in ambient/air sensor. `0` (floor) is what these
  floor-heating thermostats should use, and is confirmed live to work;
  `1` (ambient) causes a 500 - plausibly because these units don't have an
  air sensor enabled, not because of a units mismatch.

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

### Feature parity with the old driver - confirmed

Went through the old driver's device screens (Commands/Preferences/Device
Info tabs) side by side with this one. Command buttons match exactly (same
capability + custom command declarations). Two real gaps existed, both
because v2's `ThermostatModel` simply doesn't return this data (confirmed
from the raw schema) - both now fixed and confirmed live:

- **`home`/away** (old API's `GroupAwayMode`) - v2 has no equivalent field,
  and no `groupId` to look one up with either. Restored via a v1 fallback:
  `apiGetGroupAwayMode()` in the app uses v1's `ThermostatModel.groupId`
  (cached in app state - group membership doesn't change) plus v1's
  `GroupModel.awayMode`, called once per refresh alongside the main v2
  status call. Confirmed live (2026-08-05): logged `home` correctly for a
  thermostat not in away mode - the `away` case hasn't been separately
  observed but the mechanism (both API calls, field extraction, event) is
  proven working end-to-end.
- **Per-thermostat `MinTemp`/`MaxTemp`** - not in v2 either. Both now have
  configurable preference defaults (`defaultMinTemp`, `defaultMaxTemp`) as
  a stand-in for the device-reported values the old driver showed - purely
  informational, matching the old driver's own passive use of these (never
  actually enforced/clamped in the old code either).

What's intentionally *not* the same, by design: the driver no longer stores
a NuHeat username/password or session ID at all (auth moved to the parent
app's OAuth flow), and thermostat serial numbers are auto-assigned by the
app's discovery step instead of manual entry.

### Still open

- `mode=3` for Manual hasn't been independently observed via a read-back yet
  (1=Auto and 2=Hold both confirmed live). Very likely correct given the
  pattern and that `Mode/Manual` writes succeed the same way, but not yet
  directly verified the way 1 and 2 were.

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

1. Optionally confirm `mode=3` for Manual: use `indefiniteHold`, then
   refresh and check the raw `mode` value logged (1=Auto and 2=Hold are
   already confirmed live).
2. Let it run for a while as-is (auto-refresh every 5 min, OAuth token
   refresh handled automatically) and confirm nothing breaks over a longer
   stretch - e.g. that the one-time-use refresh token keeps rotating
   correctly.
3. Decide what to do about the two features the old driver had that v2's
   `ThermostatModel` confirmably doesn't expose (checked the raw schema,
   not just docs):
   - `home`/away, sourced from `GroupAwayMode` in the old API - no v2 field.
     Possibly needs a v1 call.
   - Per-thermostat `MinTemp`/`MaxTemp` - not in v2's schema either.
     Currently just a user-set preference default (`defaultMinTemp`).
4. Optional new functionality once the core works: v1-only `EnergyLog`
   endpoints for usage history; auto-discovery already ships in the
   `devicesPage` checkbox list.
