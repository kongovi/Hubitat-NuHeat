/**
 *  NuHeat Conductor (Parent App)
 *
 *  Licensed under the Apache License, Version 2.0 (the "License"); you may
 *  not use this file except in compliance with the License. You may obtain
 *  a copy of the License at http://www.apache.org/licenses/LICENSE-2.0
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License. Full text: LICENSE in this repo; full
 *  provenance details: NOTICE in this repo.
 *
 *  New code: the pre-migration driver this project replaces had no
 *  OAuth-handling parent app at all (the old NuHeat API used a much simpler
 *  username/password session model), so there was nothing to port here.
 *  Written against NuHeat's OpenAPI v2 spec and Hubitat's own documented
 *  OAuth pattern (docs2.hubitat.com/en/developer/app/oauth). See NOTICE for
 *  one function that briefly used GPL-3.0-licensed code from a reference
 *  app before being rewritten independently.
 *
 *  Handles OAuth2 login against Chemelex's NuHeat OpenAPI (Authorization Code
 *  grant), token refresh, thermostat discovery, and authenticated API calls on
 *  behalf of child "NuHeat Thermostat" driver instances.
 *
 *  STATUS: verified live against a real 3-thermostat account (2026-08-05) -
 *  OAuth login, discovery, reads, all three write modes (Auto/Hold/Manual),
 *  and the v1 home/away fallback are all confirmed working end-to-end.
 */

import groovy.transform.Field
import groovy.json.JsonOutput

definition(
	name: "NuHeat Conductor",
	namespace: "nuheat",
	author: "you",
	description: "Connects to a NuHeat/Chemelex account (OpenAPI v2) and manages thermostat child devices",
	category: "Green Living",
	iconUrl: "",
	iconX2Url: "",
	oauth: true,
	singleInstance: true,
)

preferences {
	page(name: "authPage", title: "NuHeat Account", install: false, uninstall: true)
	page(name: "devicesPage", title: "NuHeat Thermostats", install: true, uninstall: true)
}

mappings {
	path("/oauth/callback") { action: [GET: "oauthCallback"] }
}

@Field static final String API_BASE = "https://api.nam.mynuheat.com"
@Field static final String IDENTITY_BASE = "https://identity.nam.mynuheat.com"
@Field static final String AUTH_PATH = "/connect/authorize"
// Confirmed against the live discovery document:
// https://identity.nam.mynuheat.com/.well-known/openid-configuration
@Field static final String TOKEN_PATH = "/connect/token"
// Per NuHeat's own OpenAPI docs (api.mynuheat.com, "Grant types/flows" ->
// Authorization Code): required scopes are openid + openapi, plus
// offline_access if you want a refresh token (we do - see the
// allowOfflineAccess note above).
@Field static final String OAUTH_SCOPE = "openapi offline_access openid"
@Field static final String CHILD_DRIVER_NAME = "NuHeat Thermostat"
@Field static final String CHILD_DRIVER_NAMESPACE = "nuheat"

//------------------------------------------------------------
// Lifecycle
//------------------------------------------------------------

def installed() {
	log.info "NuHeat Conductor installed"
	initialize()
}

def updated() {
	log.info "NuHeat Conductor updated"
	unschedule()
	initialize()
}

def initialize() {
	// Lazy refresh-before-call is used instead of a fixed schedule, since the
	// real access token lifetime is unconfirmed. See ensureFreshToken().
	installChildDevices()
}

def uninstalled() {
	getChildDevices()?.each { deleteChildDevice(it.deviceNetworkId) }
}

//------------------------------------------------------------
// Setup pages
//------------------------------------------------------------

def authPage() {
	if (!state.accessToken) {
		state.accessToken = createAccessToken()
	}

	if (!state.authToken) {
		return dynamicPage(name: "authPage") {
			section("Enter the Client ID/Secret Chemelex issued you") {
				paragraph "Requested via go.chemelex.com/connected-home, grant type Authorization Code, redirect URI https://cloud.hubitat.com/oauth/stateredirect"
				input(name: "clientId", title: "Client ID", type: "text", required: true)
				input(name: "clientSecret", title: "Client Secret", type: "password", required: true, submitOnChange: true)
			}
			if (settings.clientId && settings.clientSecret) {
				section("Authorize") {
					paragraph "Tap below to log in to NuHeat and authorize this app."
					href url: oauthInitUrl(), style: "external", required: false, title: "Connect to NuHeat", description: ""
				}
			}
		}
	}

	return dynamicPage(name: "authPage", nextPage: "devicesPage") {
		section() {
			if (state.needsReauth) {
				String since = state.reauthSince ? new Date(state.reauthSince as Long).format("yyyy-MM-dd HH:mm", location.timeZone) : "an unknown time"
				paragraph "<b>Your NuHeat login has expired</b> (since ${since}), so your thermostats are no longer updating. Tap <b>Reconnect to NuHeat</b> below and sign in again - your devices and settings are kept."
			} else {
				paragraph "Connected to NuHeat. Tap Next to choose thermostats."
			}
		}
		section("Re-authorize if needed") {
			href url: oauthInitUrl(), style: "external", required: false, title: "Reconnect to NuHeat", description: ""
		}
	}
}

def devicesPage() {
	def discovered = [:]
	String thermostatError = null
	try {
		def thermostats = apiListThermostats()
		log.info "Raw /api/v2/Thermostat response: ${thermostats}"
		thermostats?.each { t ->
			discovered[t.serialNumber] = "${t.name ?: t.serialNumber} (${t.serialNumber})"
		}
	} catch (e) {
		thermostatError = e.toString()
		log.error "Failed to list thermostats: ${e}"
	}

	String accountInfo = null
	try {
		def account = apiGetAccount()
		log.info "Raw /api/v2/Account response: ${account}"
		accountInfo = "userName=${account?.userName}, temperatureScale=${account?.temperatureScale}, language=${account?.language}"
	} catch (e) {
		log.error "Failed to get account: ${e}"
	}

	dynamicPage(name: "devicesPage", install: true, uninstall: true) {
		section("Select thermostats to add") {
			if (discovered) {
				input(name: "selectedThermostats", title: "Thermostats", type: "enum", options: discovered, multiple: true, required: false)
			} else {
				paragraph "No thermostats found${thermostatError ? ' - error: ' + thermostatError : ' (or the list is genuinely empty)'}. Check Logs for the raw response."
			}
		}
		section("Diagnostics (also logged - see Logs)") {
			paragraph "Account: ${accountInfo ?: 'call failed, check logs'}"
			paragraph "Full raw JSON for both calls above is in Logs at INFO level - copy it from there if something looks off."
		}
	}
}

//------------------------------------------------------------
// OAuth flow (pattern per Hubitat docs2.hubitat.com/en/developer/app/oauth,
// mirrored from working community apps e.g. dJOS1475/Hubitat_Netatmo)
//------------------------------------------------------------

// Not a Hubitat platform builtin - Hubitat's httpGet/httpPost/httpPut don't
// auto-encode a Map body as a query string or form body, so callers have to
// do it themselves. (First version of this method briefly borrowed the
// implementation from a GPL-3.0-licensed reference app - see git history -
// rewritten independently below to avoid that license entanglement, since
// this repo is Apache-2.0 per the driver's original licensing lineage.)
String toQueryString(Map params) {
	StringBuilder sb = new StringBuilder()
	params.each { key, value ->
		if (sb.length() > 0) sb.append('&')
		sb.append(URLEncoder.encode(key.toString(), 'UTF-8'))
		sb.append('=')
		sb.append(URLEncoder.encode(value.toString(), 'UTF-8'))
	}
	return sb.toString()
}

// A new nonce is minted every time a setup page containing a sign-in link is
// drawn, which can happen more than once before the user finishes logging in
// (second tab, refresh, Hubitat re-rendering the page). Tracking only the
// latest one meant any earlier link failed with "state mismatch" even though
// the login itself was fine. So keep every recent nonce, accept any of them
// once, and expire them after an hour.
@Field static final Long OAUTH_NONCE_TTL_MS = 3600000L
@Field static final Integer OAUTH_NONCE_MAX = 20

private void rememberOAuthNonce(String nonce) {
	Long t = now()
	Map nonces = ((state.oauthNonces ?: [:]) as Map).findAll { k, v -> (v as Long) > (t - OAUTH_NONCE_TTL_MS) }
	if (nonces.size() >= OAUTH_NONCE_MAX) {
		nonces = nonces.sort { a, b -> (b.value as Long) <=> (a.value as Long) }.take(OAUTH_NONCE_MAX - 1)
	}
	nonces[nonce] = t
	state.oauthNonces = nonces
}

// True (and the nonce is used up) only for a nonce we issued recently.
private Boolean consumeOAuthNonce(String nonce) {
	if (!nonce) return false
	Map nonces = (state.oauthNonces ?: [:]) as Map
	Long issued = nonces[nonce] as Long
	if (issued == null || issued <= (now() - OAUTH_NONCE_TTL_MS)) return false
	nonces.remove(nonce)
	state.oauthNonces = nonces
	return true
}

def oauthInitUrl() {
	String nonce = UUID.randomUUID().toString()
	rememberOAuthNonce(nonce)

	def oauthParams = [
		response_type: "code",
		client_id: settings.clientId,
		scope: OAUTH_SCOPE,
		redirect_uri: "https://cloud.hubitat.com/oauth/stateredirect",
		state: "${getHubUID()}/apps/${app.id}/oauth/callback?access_token=${state.accessToken}&nonce=${nonce}",
	]

	return "${IDENTITY_BASE}${AUTH_PATH}?${toQueryString(oauthParams)}"
}

def oauthCallback() {
	def code = params.code
	def nonce = params.nonce

	if (!consumeOAuthNonce(nonce as String)) {
		// Never log the nonce itself; just say whether one arrived at all.
		log.error "OAuth callback state mismatch - aborting (nonce ${nonce ? 'was sent but is unknown or older than an hour' : 'was missing from the callback'}; ${((state.oauthNonces ?: [:]) as Map).size()} pending)"
		return render(contentType: "text/html", data: "<p>Authorization failed (state mismatch). Close this and try again.</p>")
	}

	def tokenParams = [
		grant_type: "authorization_code",
		code: code,
		redirect_uri: "https://cloud.hubitat.com/oauth/stateredirect",
		client_id: settings.clientId,
		client_secret: settings.clientSecret,
	]

	try {
		// requestContentType (not contentType) is deliberate: contentType sets
		// BOTH the outgoing request's Content-Type AND how Hubitat parses the
		// response, overriding the server's real Content-Type header. That was
		// the actual "No token received" bug - the response was valid JSON
		// (confirmed live: access_token/refresh_token/expires_in all present)
		// but got force-parsed as form-urlencoded instead, since we'd set
		// contentType to application/x-www-form-urlencoded for the request.
		// Manually encoding the body sidesteps relying on Map auto-encoding
		// under requestContentType, matching the pattern apiPut() already uses.
		httpPost([
			uri: "${IDENTITY_BASE}${TOKEN_PATH}",
			requestContentType: "application/x-www-form-urlencoded",
			body: toQueryString(tokenParams),
		]) { resp ->
			// Deliberately logs only the field NAMES, never resp.data itself: it
			// holds the live access, refresh and id tokens, which would otherwise
			// sit in the hub's logs (and get pasted into bug reports).
			log.info "Token endpoint response: status=${resp.status} contentType=${resp.contentType} fields=${(resp.data instanceof Map) ? resp.data.keySet() : 'not a parsed Map'}"
			if (resp.data instanceof Map) {
				state.authToken = resp.data.access_token
				state.refreshToken = resp.data.refresh_token
				// expires_in is in seconds per OAuth2 convention; back off 60s for clock skew.
				state.tokenExpires = now() + (((resp.data.expires_in ?: 3600) as Long) * 1000L) - 60000L
				clearReauthNeeded()
			} else {
				log.error "Token endpoint response wasn't a parsed Map (contentType ${resp.contentType})"
			}
		}
	} catch (groovyx.net.http.HttpResponseException e) {
		log.error "Token exchange failed: status=${e.getStatusCode()} body=${e.getResponse()?.getData()}"
		return render(contentType: "text/html", data: "<p>Token exchange failed - check the app logs.</p>")
	} catch (e) {
		log.error "Token exchange failed: ${e}"
		return render(contentType: "text/html", data: "<p>Token exchange failed - check the app logs.</p>")
	}

	if (state.authToken) {
		return render(contentType: "text/html", data: "<p>Connected. Close this and return to the Hubitat app.</p>")
	}
	return render(contentType: "text/html", data: "<p>No token received - check the app logs.</p>")
}

@Field static final String NEEDS_RECONNECT_MSG = "NuHeat login expired - open the NuHeat Conductor app and tap 'Reconnect to NuHeat'"
// While flagged as needing a reconnect we stop calling the token endpoint on
// every refresh cycle, but still try once an hour. That keeps a dead login
// from hammering NuHeat every 5 minutes per thermostat, yet lets a wrongly
// flagged one (e.g. two refreshes racing, one of which used up the one-time
// refresh token) heal itself without you having to do anything.
@Field static final Long REAUTH_PROBE_MS = 3600000L

// NuHeat's client settings only let a login be silently renewed for a limited
// time (30 days in the config Chemelex issued - see README), after which the
// refresh token is rejected for good and only an interactive sign-in helps.
// Say so once, loudly, instead of failing quietly every 5 minutes forever.
private void markReauthNeeded(String reason) {
	if (!state.needsReauth) {
		state.needsReauth = true
		state.reauthSince = now()
		log.error "NuHeat login needs to be renewed: ${reason}. Open the NuHeat Conductor app and tap 'Reconnect to NuHeat' - thermostats will not update until you do."
	}
}

private void clearReauthNeeded() {
	if (state.needsReauth) log.info "NuHeat login renewed - thermostats will update again."
	state.needsReauth = false
	state.remove('reauthSince')
	state.remove('lastReauthProbe')
}

Boolean refreshAccessToken() {
	if (!state.refreshToken) {
		markReauthNeeded("no refresh token is stored")
		return false
	}

	def tokenParams = [
		grant_type: "refresh_token",
		refresh_token: state.refreshToken,
		client_id: settings.clientId,
		client_secret: settings.clientSecret,
	]

	Boolean refreshed = false
	try {
		// See the matching comment in oauthCallback() - requestContentType (not
		// contentType) and a pre-encoded body, so the real JSON response
		// doesn't get force-parsed as form-urlencoded.
		httpPost([
			uri: "${IDENTITY_BASE}${TOKEN_PATH}",
			requestContentType: "application/x-www-form-urlencoded",
			body: toQueryString(tokenParams),
		]) { resp ->
			if (!(resp.data instanceof Map)) {
				log.error "Refresh response wasn't a parsed Map (contentType ${resp.contentType})"
				return
			}
			refreshed = true
			state.authToken = resp.data.access_token
			// This client's refreshTokenUsage=1 (OneTimeOnly, confirmed from the
			// Chemelex-issued client JSON): the server rotates the refresh token
			// on every use and invalidates the old one, so a missing one here
			// means something is wrong, not just "this server doesn't rotate".
			if (resp.data.refresh_token) {
				state.refreshToken = resp.data.refresh_token
			} else {
				log.warn "Refresh response did not include a new refresh_token - next refresh may fail (refresh tokens are one-time-use on this account)"
			}
			state.tokenExpires = now() + (((resp.data.expires_in ?: 3600) as Long) * 1000L) - 60000L
		}
		if (refreshed) clearReauthNeeded()
		return refreshed
	} catch (groovyx.net.http.HttpResponseException e) {
		Integer status = e.getStatusCode()
		if (status in [400, 401, 403]) {
			// 400 invalid_grant is the usual one: the refresh token expired or
			// was already used. 401/403 would mean the client credentials are
			// wrong. Either way, retrying the same request won't help.
			markReauthNeeded("NuHeat rejected the saved login (HTTP ${status}, ${e.getResponse()?.getData() ?: 'no detail'})")
		} else {
			log.warn "Token refresh got HTTP ${status} - treating as temporary, will retry on the next refresh"
		}
		return false
	} catch (e) {
		log.warn "Token refresh failed (${e}) - treating as temporary, will retry on the next refresh"
		return false
	}
}

void ensureFreshToken() {
	if (state.needsReauth) {
		Long lastTry = (state.lastReauthProbe ?: state.reauthSince ?: 0L) as Long
		if (now() - lastTry < REAUTH_PROBE_MS) throw new Exception(NEEDS_RECONNECT_MSG)
		state.lastReauthProbe = now()
		if (!refreshAccessToken()) throw new Exception(NEEDS_RECONNECT_MSG)
		return
	}
	if (!state.authToken) throw new Exception("Not authorized - open the NuHeat Conductor app and connect")
	if (!state.tokenExpires || now() >= (state.tokenExpires as Long)) {
		if (!refreshAccessToken()) throw new Exception(state.needsReauth ? NEEDS_RECONNECT_MSG : "Could not renew the NuHeat login just now - will retry on the next refresh")
	}
}

//------------------------------------------------------------
// Device management
//------------------------------------------------------------

void installChildDevices() {
	def wanted = (settings.selectedThermostats ?: []) as Set
	def existing = getChildDevices()*.deviceNetworkId as Set

	(wanted - existing).each { serial ->
		try {
			addChildDevice(CHILD_DRIVER_NAMESPACE, CHILD_DRIVER_NAME, serial, null, [name: "NuHeat ${serial}", isComponent: false])
		} catch (e) {
			log.error "Failed to add child device for ${serial}: ${e}"
		}
	}
	(existing - wanted).each { dni ->
		try { deleteChildDevice(dni) } catch (e) { log.error "Failed to remove child ${dni}: ${e}" }
	}
}

//------------------------------------------------------------
// API calls - exposed to child drivers via parent.methodName(...)
//
// Field names, required/optional-ness, and status codes below are confirmed
// against the live OpenAPI v2 spec (api.nam.mynuheat.com/swagger/v2/swagger.json)
// and NuHeat's own developer docs (api.mynuheat.com). Two things are still
// genuinely unverifiable from docs alone and need a live account to test -
// see the temperatureType and mode-enum notes further down.
//------------------------------------------------------------

// Untyped return: GET /api/v2/Thermostat (no serial) returns a JSON array,
// GET /api/v2/Thermostat/{serial} and /api/v2/Account return a single
// object. A Map-typed return here would throw a ClassCastException on the
// list endpoint.
private def apiGet(String path) {
	ensureFreshToken()
	def result
	httpGet([
		uri: "${API_BASE}${path}",
		headers: ["Authorization": "Bearer ${state.authToken}"],
	]) { resp -> result = resp.data }
	return result
}

private void apiPut(String path, Map body) {
	ensureFreshToken()
	log.info "PUT ${path} body=${body}"
	try {
		httpPut([
			uri: "${API_BASE}${path}",
			headers: ["Authorization": "Bearer ${state.authToken}"],
			requestContentType: "application/json",
			body: JsonOutput.toJson(body),
		]) { resp ->
			log.info "PUT ${path} succeeded, status=${resp.status}"
		}
	} catch (groovyx.net.http.HttpResponseException e) {
		// httpPut throws on non-2xx rather than handing control to the
		// response closure above, so this is where 400s actually land.
		// NuHeat's docs say 400/500 bodies look like {"messages": [...]}.
		log.error "PUT ${path} failed: status=${e.getStatusCode()} body=${e.getResponse()?.getData()}"
		throw e
	}
}

List apiListThermostats() {
	try {
		def result = apiGet("/api/v2/Thermostat")
		return result instanceof List ? result : (result ? [result] : [])
	} catch (groovyx.net.http.HttpResponseException e) {
		// Per the documented API contract, 404 on this specific endpoint means
		// "the thermostats list is empty," not a real error.
		if (e.getStatusCode() == 404) return []
		throw e
	}
}

Map apiGetThermostat(String serialNumber) {
	return apiGet("/api/v2/Thermostat/${serialNumber}")
}

Map apiGetAccount() {
	// Not used by the driver yet. Handy for a live diagnostic: AccountModel
	// includes temperatureScale ("F"/"C" presumably), which combined with a
	// known-value Mode/Manual call is the cleanest way to empirically pin
	// down what eTemperatureType 0 vs 1 actually mean (undocumented).
	return apiGet("/api/v2/Account")
}

//------------------------------------------------------------
// v1 fallback: away-mode (home/away), for parity with the pre-migration
// driver's "home" attribute (sourced from the old API's GroupAwayMode).
// v2's ThermostatModel has neither an awayMode-equivalent field nor even a
// groupId to look one up with (confirmed from the raw schema) - v1 has
// both, confirmed from api.nam.mynuheat.com/swagger/v1/swagger.json:
//   v1 ThermostatModel.groupId (string) - links a thermostat to its group
//   v1 GroupModel.awayMode (boolean) - what we actually want
// Patrick (Chemelex PM, on the GitHub migration thread) confirmed mixing
// v1 and v2 calls against the same account is fine.
//------------------------------------------------------------

// serialNumber -> groupId rarely if ever changes, so this is cached in app
// state after the first lookup rather than re-fetched every refresh cycle.
private Map<String, String> groupIdBySerial() {
	if (!state.groupIdBySerial) {
		def thermostatsV1 = apiGet("/api/v1/Thermostat")
		log.info "Raw /api/v1/Thermostat response (for groupId mapping): ${thermostatsV1}"
		Map<String, String> mapping = [:]
		(thermostatsV1 instanceof List ? thermostatsV1 : []).each { t ->
			if (t.serialNumber && t.groupId) mapping[t.serialNumber as String] = t.groupId as String
		}
		state.groupIdBySerial = mapping
		log.info "Built groupId mapping: ${mapping}"
	}
	return state.groupIdBySerial
}

// Returns true/false, or null if the lookup itself failed/found nothing -
// callers should treat null as "unknown," not as either home or away.
Boolean apiGetGroupAwayMode(String serialNumber) {
	String groupId = groupIdBySerial()[serialNumber]
	if (!groupId) {
		log.warn "No v1 groupId found for ${serialNumber} - can't determine away mode"
		return null
	}
	def groups = apiGet("/api/v1/Group")
	log.info "Raw /api/v1/Group response: ${groups}"
	def match = (groups instanceof List ? groups : []).find { it.groupId == groupId }
	if (!match) {
		log.warn "No group ${groupId} found in /api/v1/Group response for ${serialNumber}"
		return null
	}
	return match.awayMode as Boolean
}

// Request body field names below are confirmed against the live v2 schema
// (components.schemas.ModeAuto/ModeHold/ModeManual), including
// additionalProperties:false on all three - so these exact shapes, and
// nothing extra, are required:
//   ModeAuto:   { serialNumber }
//   ModeHold:   { serialNumber, temperature, holdUntil, temperatureType }
//   ModeManual: { serialNumber, temperature, temperatureType }
//
// temperatureType says how `temperature` is interpreted. It is NOT a units
// flag and NOT a choice of sensor. From NuHeat's own v2 spec (eTemperatureType,
// api.nam.mynuheat.com/swagger/v2/swagger.json), confirmed by Chemelex's
// Patrick Hendrickx on home-assistant/core#175923:
//   0 = Absolute - `temperature` is the new setpoint, in hundredths of a
//       degree C (what this driver always sends)
//   1 = Relative - `temperature` is a signed delta, in hundredths of a degree
//       C, added to the thermostat's last-reported ROOM temperature
//       (currentTemperature), not to the current setpoint
// That also explains the 500s seen on 2026-08-05 when 1 was sent with 2666:
// that is "26.66 C above the room temperature", an absurd target. (An earlier
// version of this comment claimed 0/1 chose the floor probe vs the air
// sensor; that came from an unverified web snippet and was wrong.)
@Field static final Integer TEMPERATURE_TYPE_ABSOLUTE = 0

void apiSetModeAuto(String serialNumber) {
	apiPut("/api/v2/Mode/Auto", [serialNumber: serialNumber])
}

// Logging-only convenience - not used for any actual conversion math, just
// makes "temperature: 2666" readable in Logs as "26.66C / 80F" alongside it.
String hundredthsCToReadable(Integer value) {
	Double c = value / 100.0
	Double f = c * 1.8 + 32.0
	return "${String.format('%.2f', c)}C / ${Math.round(f)}F"
}

void apiSetModeHold(String serialNumber, Integer setpointHundredthsC, String holdUntilIso) {
	log.info "Setting ${serialNumber} to Hold at ${hundredthsCToReadable(setpointHundredthsC)} (raw=${setpointHundredthsC}) until ${holdUntilIso}"
	apiPut("/api/v2/Mode/Hold", [
		serialNumber: serialNumber,
		temperature: setpointHundredthsC,
		holdUntil: holdUntilIso,
		temperatureType: TEMPERATURE_TYPE_ABSOLUTE,
	])
}

void apiSetModeManual(String serialNumber, Integer setpointHundredthsC) {
	log.info "Setting ${serialNumber} to Manual at ${hundredthsCToReadable(setpointHundredthsC)} (raw=${setpointHundredthsC})"
	apiPut("/api/v2/Mode/Manual", [
		serialNumber: serialNumber,
		temperature: setpointHundredthsC,
		temperatureType: TEMPERATURE_TYPE_ABSOLUTE,
	])
}
