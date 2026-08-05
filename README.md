# NuHeat Hubitat driver rewrite

Replaces [imnotbob/Hubitat-NuHeat](https://github.com/imnotbob/Hubitat-NuHeat),
whose legacy `mynuheat.com` session-auth API was retired when Chemelex
migrated to the "Conductor" platform in July 2026. Background and API
research: see conversation history; source of truth for the migration is
[home-assistant/core#175923](https://github.com/home-assistant/core/issues/175923).

## Status: scaffold, untested against a live account

Chemelex has issued a Client ID/Secret (Authorization Code grant,
`openapi`+`offline_access` scope). **The real credentials go into the
NuHeat Conductor app's own setup page on your hub - never into this repo.**
The `.gitignore` blocks the common accidental-commit patterns, but the source
of truth is: don't put the downloaded Chemelex JSON anywhere under this
directory.

Confirmed against the live OIDC discovery document
(`https://identity.nam.mynuheat.com/.well-known/openid-configuration`) and
the issued client config:
- Token endpoint really is `/connect/token`, as guessed.
- `offline_access` scope is required to get a refresh token back
  (`allowOfflineAccess: true` on the client) - added to `OAUTH_SCOPE`.
- Refresh tokens are one-time-use (`refreshTokenUsage: 1`, sliding 15-day
  window) - the app now warns if a refresh doesn't come back with a new one.
- No PKCE required (`requirePkce: false`).

Still unverified: the `/api/v2/*` request/response field names and enum
values (see below) - those need an actual authorized login to check.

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

## Next steps

1. Put the real Client ID/Secret into the app's setup page on your hub,
   complete the OAuth authorize flow, confirm `state.authToken` gets set in
   `oauthCallback()`.
2. Call `apiListThermostats()` / `apiGetThermostat()` and diff real JSON
   against the field names assumed in `updateFromApi()`.
3. Set a heating setpoint via `apiSetModeHold`/`apiSetModeManual` and verify:
   - the `temperature` field is really hundredths-of-a-degree-C (ported
     unchanged from the old driver's math, corroborated but not confirmed by
     the community thread)
   - what `temperatureType` (0 vs 1) actually means — currently hardcoded
     to `1` as a guess
   - the `mode` enum on read matches the assumed 1=Auto/2=Hold/3=Manual
4. Decide what to do about the two features the old driver had that v2
   doesn't obviously expose:
   - `home`/away, sourced from `GroupAwayMode` in the old API — no v2
     equivalent seen in the spec. Possibly needs a v1 call.
   - Per-thermostat `MinTemp`/`MaxTemp` — not in v2 either. Currently just a
     user-set preference default (`defaultMinTemp`) instead of a
     device-reported value.
5. Optional new functionality once the core works: v1-only `EnergyLog`
   endpoints for usage history; auto-discovery already ships in the
   `devicesPage` checkbox list.
