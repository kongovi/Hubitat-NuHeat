# Draft request to Chemelex for NuHeat OpenAPI access

Send to: patrick.hendrickx@chemelex.com (Product Manager, Nuheat Signature, per his
offer in https://github.com/home-assistant/core/issues/175923)

---

Subject: OpenAPI Client ID request - personal Hubitat integration

Hi Patrick,

I'm a NuHeat Signature owner building a personal Hubitat Elevation integration
against your OpenAPI (api.nam.mynuheat.com). Could you issue a Client ID/Secret
with the following:

- Grant type: Authorization Code
- Redirect URI: https://cloud.hubitat.com/oauth/stateredirect
- Scope: openapi

I'd like access to both /api/v1 and /api/v2 if possible - v2 for thermostat
control, v1 for the EnergyLog and Group endpoints that don't appear to have a
v2 equivalent yet.

Thanks for offering to help out on the Home Assistant thread - much appreciated.

[Your name]

---

Notes for later (not part of the email):
- redirect_uri is a fixed Hubitat constant, confirmed against Hubitat's own
  developer docs (docs2.hubitat.com/en/developer/app/oauth) and used verbatim
  by other production Hubitat OAuth-client apps (Neato Botvac, Wireless Tag).
  It does not change per-hub or per-app, so it's safe to send before any code
  exists.
- Once credentials arrive, next step is building the real parent App (OAuth
  login + token refresh + child device discovery) plus per-thermostat child
  driver, targeting /api/v2 for control with a /api/v1 fallback for
  MinTemp/MaxTemp and away-mode (GroupAwayMode) if those turn out to matter
  once we can see live data.
