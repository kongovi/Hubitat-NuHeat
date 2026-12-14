# Hubitat NuHeat Driver

A Hubitat integration for NuHeat Signature/Conductor floor-heating
thermostats, built against Chemelex's current OpenAPI v2
(`api.nam.mynuheat.com`). Replaces
[imnotbob/Hubitat-NuHeat](https://github.com/imnotbob/Hubitat-NuHeat),
whose legacy `mynuheat.com` session-auth API was retired when Chemelex
migrated to the "Conductor" platform in July 2026.

Verified working against a real multi-thermostat account: OAuth login,
thermostat discovery, reading state, setting temperature (Auto/Hold/Manual
modes), and home/away status.

## Features

- Auto-discovers all thermostats on your NuHeat account
- Read: current temperature, setpoint, heating/idle state, schedule status,
  home/away
- Set: heating setpoint (with a timed or indefinite hold), resume schedule
- OAuth2 login - no NuHeat password stored on the hub
- Auto-refresh every 5 minutes, with automatic token refresh

## Requirements

- A Hubitat hub
- A NuHeat account with at least one Signature or Conductor thermostat
- API access from Chemelex: request a Client ID/Secret at
  [go.chemelex.com/connected-home](https://go.chemelex.com/connected-home)
  (grant type: Authorization Code; redirect URI:
  `https://cloud.hubitat.com/oauth/stateredirect`)

## License & attribution

Licensed under the **Apache License 2.0** (see [LICENSE](LICENSE)), matching
the license the original driver was released under. Full provenance for
every file is in [NOTICE](NOTICE). Short version:

- `NuHeat_Thermostat_Driver.groovy` is a derivative of
  [imnotbob/Hubitat-NuHeat](https://github.com/imnotbob/Hubitat-NuHeat)
  (itself building on work by ericvitale and @erobertshaw), which is
  Apache-2.0 licensed at the file level. Capability declarations, commands,
  and temperature-conversion math are carried over; the network/auth layer
  is entirely new.
- `NuHeat_Conductor_App.groovy` is new code - the old driver had no
  equivalent OAuth-handling app at all.

## Installation

**Each file goes into a different Hubitat code editor. They are not
interchangeable, and Hubitat will not stop you from putting a file in the
wrong one:**

| File | Goes into |
|---|---|
| `NuHeat_Conductor_App.groovy` | **Apps Code** → New App |
| `NuHeat_Thermostat_Driver.groovy` | **Drivers Code** → New Driver |

If you put the App file in Drivers Code by mistake, you'll get this error on
save - it means you're in the wrong editor, not a bug in the code:

```
No signature of method: Script1.definition() is applicable for argument
types: (java.util.LinkedHashMap) ...
```

Steps:

1. **Drivers Code** → New Driver → paste in `NuHeat_Thermostat_Driver.groovy`
   → Save.
2. **Apps Code** → New App → paste in `NuHeat_Conductor_App.groovy` → Save.
   (Both can also be loaded via Hubitat's "Import" button with this repo's
   raw GitHub URL - same file-to-editor rule applies.)
3. On the app you just saved: **⋮** menu (top right) → **OAuth** → **Enable
   OAuth In App** → **Update**.
4. **Apps** → **Add User App** → **NuHeat Conductor**. This opens the app's
   first setup page, which asks for your **Client ID and Client Secret**
   (the two values Chemelex issued you) - enter them here. This is a
   Hubitat page; nothing has been sent to NuHeat yet at this point.
5. Once both fields are filled in, a **"Connect to NuHeat"** link appears
   on the same page. Tap it.
6. This opens **NuHeat's own login page** in your browser (not a Hubitat
   page) - this is where you enter your **NuHeat account email and
   password**, the same ones you use in the NuHeat/Conductor mobile app.
   Your NuHeat password is only ever typed into NuHeat's own site here; it
   is never entered into Hubitat and never stored by this driver.
7. After logging in, NuHeat redirects you back and the page should say
   "Connected." Close it and return to the Hubitat app - it should now show
   a **"Tap Next to choose thermostats"** page instead of the Client
   ID/Secret form.
8. Select which thermostats to add, and finish the install - a child device
   is created per thermostat.

If you ever need to re-authorize (e.g. access was revoked on NuHeat's side),
reopening the app skips straight to a **"Reconnect to NuHeat"** link -
steps 6-7 again, no need to re-enter the Client ID/Secret.

## Reconnecting when your NuHeat login expires

The sign-in can't be renewed forever. The OAuth client settings Chemelex
issued allow a login to be silently renewed for at most **30 days** after you
authorize (check the `absoluteRefreshTokenLifetime` value in the config
Chemelex sent you; 2592000 seconds is 30 days). After that NuHeat rejects the
renewal and your thermostats stop updating until you sign in again.

When that happens the app logs a single clear error
(`NuHeat login needs to be renewed...`) and its setup page shows a "Your
NuHeat login has expired" notice. To fix it: **Apps → NuHeat Conductor →
Reconnect to NuHeat**, and sign in. Your devices and settings are kept, and
you don't need to re-enter the Client ID/Secret.

## Known limitations

A few things the old driver had that Chemelex's v2 API doesn't report, with
what this driver does instead:

- **Min/max settable temperature** isn't returned per-thermostat by v2.
  `defaultMinTemp`/`defaultMaxTemp` device preferences stand in for it.
- **Home/away status** isn't in v2's thermostat model at all - it's pulled
  from a v1 API call instead (`GroupModel.awayMode`), alongside the normal
  v2 status refresh.
- The device no longer stores your NuHeat username/password (auth is OAuth2
  via the parent app), and thermostat serial numbers are auto-assigned by
  the app's discovery step rather than entered manually.

`oauth-stub-app.groovy` in this repo is a throwaway used during development
to confirm OAuth enables cleanly on a hub - not part of the real
integration, safe to ignore or delete.
