# NuHeat Hubitat driver rewrite

Replaces [imnotbob/Hubitat-NuHeat](https://github.com/imnotbob/Hubitat-NuHeat),
whose legacy `mynuheat.com` session-auth API was retired when Chemelex
migrated to the "Conductor" platform in July 2026. Background and API
research: see conversation history; source of truth for the migration is
[home-assistant/core#175923](https://github.com/home-assistant/core/issues/175923).

## Status: scaffold, untested

Waiting on a Client ID/Secret from Chemelex (request drafted in
`chemelex-api-request-draft.md`, not yet sent). Everything here is written
against the OpenAPI v2 Swagger spec and third-party reverse-engineering notes
from the GitHub thread above — **none of it has run against a live account.**

## Files

- `oauth-stub-app.groovy` — throwaway, confirms OAuth enables cleanly on your
  hub. Delete once done with it; not part of the real integration.
- `NuHeat_Conductor_App.groovy` — parent app. Owns OAuth login/token
  refresh, thermostat discovery, and all HTTP calls. Install this in
  **Apps Code** first, enable OAuth on it (⋮ → OAuth → Enable OAuth In App),
  then add it as a user app.
- `NuHeat_Thermostat_Driver.groovy` — child driver, one per thermostat,
  created automatically by the parent app. Install in **Drivers Code**
  before installing the parent app (the app references it by name on child
  creation). Holds no credentials; delegates all network calls to
  `parent.apiXxx(...)`.

## Once credentials arrive

1. Put Client ID/Secret into the app's setup page, complete the OAuth
   authorize flow, confirm `state.authToken` gets set in `oauthCallback()`.
2. **Confirm the token endpoint path** (`TOKEN_PATH` in the app, currently
   guessed as `/connect/token` from IdentityServer4 convention — the Swagger
   spec only documents the authorize URL).
3. Call `apiListThermostats()` / `apiGetThermostat()` and diff real JSON
   against the field names assumed in `updateFromApi()`.
4. Set a heating setpoint via `apiSetModeHold`/`apiSetModeManual` and verify:
   - the `temperature` field is really hundredths-of-a-degree-C (ported
     unchanged from the old driver's math, corroborated but not confirmed by
     the community thread)
   - what `temperatureType` (0 vs 1) actually means — currently hardcoded
     to `1` as a guess
   - the `mode` enum on read matches the assumed 1=Auto/2=Hold/3=Manual
5. Decide what to do about the two features the old driver had that v2
   doesn't obviously expose:
   - `home`/away, sourced from `GroupAwayMode` in the old API — no v2
     equivalent seen in the spec. Possibly needs a v1 call.
   - Per-thermostat `MinTemp`/`MaxTemp` — not in v2 either. Currently just a
     user-set preference default (`defaultMinTemp`) instead of a
     device-reported value.
6. Optional new functionality once the core works: v1-only `EnergyLog`
   endpoints for usage history; auto-discovery already ships in the
   `devicesPage` checkbox list.
