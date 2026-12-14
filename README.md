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
  hold end time (`holdUntil`), `online`, and home/away
- Set: heating setpoint (with a timed or indefinite hold), resume schedule,
  and `setAwayMode` (away/home)
- OAuth2 login - no NuHeat password stored on the hub
- One shared poll for all thermostats, every 5 minutes by default (choose
  1/5/10/15/30), with automatic token renewal
- Connection status on every device (`apiStatus`: connected / warning /
  disconnected), "(disconnected)" shown on the app, and optional alerts to a
  notification device if the login is lost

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
8. Select which thermostats to add. Under **Options** you can also choose how
   often to check NuHeat (default 5 minutes) and pick notification devices
   (e.g. your phone) to alert you if the connection is lost. Tap **Done** - a
   child device is created per thermostat.

If you ever need to re-authorize (e.g. access was revoked on NuHeat's side),
reopening the app skips straight to a **"Reconnect to NuHeat"** link -
steps 6-7 again, no need to re-enter the Client ID/Secret.

## Reconnecting when your NuHeat login expires

The sign-in can't be renewed forever. The OAuth client settings Chemelex
issued allow a login to be silently renewed for at most **30 days** after you
authorize (check the `absoluteRefreshTokenLifetime` value in the config
Chemelex sent you; 2592000 seconds is 30 days). After that NuHeat rejects the
renewal and your thermostats stop updating until you sign in again.

When that happens the app logs one clear error ("Lost connection to
NuHeat..."), every thermostat's `apiStatus` changes to `disconnected`, the
app shows **(disconnected)** in red on the Apps page, and any notification
devices you chose get a message (repeated every 3 hours until you fix it). To
fix it: **Apps → NuHeat Conductor → Reconnect to NuHeat**, and sign in. Your
devices and settings are kept, and you don't need to re-enter the Client
ID/Secret.

While disconnected the app stops asking NuHeat for data, but tries the saved
login once an hour in case the rejection was a fluke. `warning` means the
login couldn't be renewed a few times in a row for a temporary reason (e.g.
NuHeat was unreachable); it keeps retrying on its own.

## Updating from an earlier version

Replace the app in **Apps Code** and the driver in **Drivers Code**, Save
each, then open **Apps → NuHeat Conductor** and tap **Next → Done** once. That
restarts the app so it starts its shared polling and asks each existing
thermostat device to drop its old per-device refresh schedule; your devices,
settings and login are kept. (The app also notices a code update on its own
the next time something asks it to poll, but tapping Done is the quick way.)
The driver's old "Auto refresh" preference no longer exists - polling is now
the app's job.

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
