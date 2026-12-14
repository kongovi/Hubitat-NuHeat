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
 *  The connection-health design (one central poll, a lock around token
 *  refresh, connected/warning/disconnected status, alerts when the login is
 *  lost) follows ideas from imnotbob's rebuilt nuheat-connect.groovy
 *  (https://github.com/imnotbob/Hubitat-NuHeat, Apache-2.0). It was written
 *  independently here against this app's own API calls; see NOTICE.
 *
 *  Handles OAuth2 login against Chemelex's NuHeat OpenAPI (Authorization Code
 *  grant), token refresh, thermostat discovery, one shared poll that updates
 *  every thermostat device, and authenticated API calls on behalf of the child
 *  "NuHeat Thermostat" driver instances.
 *
 *  STATUS: OAuth login, discovery, reads, all three write modes, and the v1
 *  home/away fallback were verified live against a real 3-thermostat account
 *  (2026-08-05). The central polling, token lock, connection status/alerts,
 *  expired-login handling, and setAwayMode were added 2026-12-13. On a hub, the
 *  poll and watchdog schedules are confirmed to start; the rest (polling
 *  results on the devices, token renewal under the lock, alerts, setAwayMode)
 *  has not been exercised yet.
 */

import groovy.transform.Field
import groovy.json.JsonOutput
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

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

static String version() { return "2.0.0" }

@Field static final String API_BASE = "https://api.nam.mynuheat.com"
@Field static final String IDENTITY_BASE = "https://identity.nam.mynuheat.com"
@Field static final String AUTH_PATH = "/connect/authorize"
// Confirmed against the live discovery document:
// https://identity.nam.mynuheat.com/.well-known/openid-configuration
@Field static final String TOKEN_PATH = "/connect/token"
@Field static final String REDIRECT_URI = "https://cloud.hubitat.com/oauth/stateredirect"
// Per NuHeat's own OpenAPI docs (api.mynuheat.com, "Grant types/flows" ->
// Authorization Code): required scopes are openid + openapi, plus
// offline_access if you want a refresh token (we do).
@Field static final String OAUTH_SCOPE = "openapi offline_access openid"
@Field static final String CHILD_DRIVER_NAME = "NuHeat Thermostat"
@Field static final String CHILD_DRIVER_NAMESPACE = "nuheat"

// Connection status. Also pushed to every thermostat device as its apiStatus.
@Field static final String sFULL = "connected"
@Field static final String sWARNING = "warning"
@Field static final String sLOST = "disconnected"

@Field static final Long REFRESH_MARGIN_MS = 300000L   // renew the access token 5 min before it expires
@Field static final Long MIN_CHILD_POLL_MS = 60000L    // devices can't force a poll more often than this
@Field static final Long GROUP_RELOOKUP_MS = 3600000L  // at most hourly, re-read which group each thermostat is in
@Field static final Long LOST_PROBE_MS = 3600000L      // while disconnected, retry the login once an hour
@Field static final Integer WARN_AFTER_FAILURES = 3    // temporary refresh failures before status turns to warning
@Field static final String LABEL_LOST = " <span style='color:red'>(disconnected)</span>"
@Field static final String NEEDS_RECONNECT_MSG = "NuHeat login expired - open the NuHeat Conductor app and tap 'Reconnect to NuHeat'"

// NuHeat refresh tokens are one-time-use: whoever refreshes first invalidates
// the token everyone else was about to send. This lock makes refreshes take
// turns, and later arrivals just use the token the first one obtained.
//
// A lock that looks stuck (held far longer than any request can take) is
// never replaced or reset - that would hand out a second permit when the
// stuck holder finally releases. A caller that finds it stuck simply goes
// ahead without it and, since it never held it, doesn't release it.
@Field static Semaphore tokenLock = new Semaphore(1)
@Field static Long tokenLockTime = 0L
@Field static final Long LOCK_STALE_MS = 120000L

// Only one poll at a time. tryAcquire() is atomic, unlike checking and then
// setting a "poll running" flag, which let simultaneous callers all slip
// through. A poll is at most ~30 s waiting for the token lock plus three
// 20 s requests, so it is only treated as stuck well beyond that.
@Field static Semaphore pollLock = new Semaphore(1)
@Field static Long pollLockTime = 0L
@Field static final Long POLL_STALE_MS = 180000L

//------------------------------------------------------------
// Lifecycle
//------------------------------------------------------------

def installed() {
	log.info "NuHeat Conductor installed"
	state.installed = true
	initialize()
}

def updated() {
	log.info "NuHeat Conductor updated"
	state.installed = true
	initialize()
}

def uninstalled() {
	unschedule()
	getChildDevices()?.each { deleteChildDevice(it.deviceNetworkId) }
}

void initialize() {
	unschedule()
	unsubscribe()
	migrateTokenState()
	state.versionLabel = version()
	atomicState.remove('pollStart')
	subscribe(location, "systemStart", "rebooted")
	installChildDevices()
	if (!hasLogin()) {
		log.warn "Not connected to NuHeat yet"
		return
	}
	if (atomicState.connected == sLOST) runEvery3Hours("notifyApiLost")
	schedulePolling()
	runEvery10Minutes("watchdog")
	poll()
}

void rebooted(evt) {
	log.info "Hub restarted - re-initializing"
	initialize()
}

private Boolean hasLogin() {
	return !!(atomicState.authToken || atomicState.refreshToken)
}

// Tokens used to live in plain `state`. Move them over once so an existing
// install doesn't have to log in again just because the code was updated.
private void migrateTokenState() {
	if (atomicState.authToken == null && state.authToken != null) {
		atomicState.authToken = state.authToken
		state.remove('authToken')
	}
	if (atomicState.refreshToken == null && state.refreshToken != null) {
		atomicState.refreshToken = state.refreshToken
		state.remove('refreshToken')
	}
	if (atomicState.tokenExpires == null && state.tokenExpires != null) {
		atomicState.tokenExpires = state.tokenExpires
		state.remove('tokenExpires')
	}
}

//------------------------------------------------------------
// Setup pages
//------------------------------------------------------------

def authPage() {
	if (!state.accessToken) {
		state.accessToken = createAccessToken()
	}
	migrateTokenState()

	if (!hasLogin()) {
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

	String status = (String) atomicState.connected
	return dynamicPage(name: "authPage", nextPage: "devicesPage") {
		section() {
			if (status == sLOST) {
				String since = atomicState.lostSince ? new Date(atomicState.lostSince as Long).format("yyyy-MM-dd HH:mm", location.timeZone) : "an unknown time"
				paragraph "<b>Your NuHeat login has expired</b> (since ${since}), so your thermostats are no longer updating. Tap <b>Reconnect to NuHeat</b> below and sign in again - your devices and settings are kept."
			} else if (status == sWARNING) {
				paragraph "Connected to NuHeat, but renewing the login has failed several times in a row. It keeps retrying - see Logs if this doesn't clear up."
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
		section("Options") {
			input(name: "pollInterval", title: "How often to check NuHeat (minutes)", type: "enum", options: ["1", "5", "10", "15", "30"], defaultValue: "5", required: false)
			input(name: "notifyDevices", title: "Notify these devices if the NuHeat connection is lost", type: "capability.notification", multiple: true, required: false)
		}
		section("Diagnostics (also logged - see Logs)") {
			paragraph "Account: ${accountInfo ?: 'call failed, check logs'}"
			paragraph "Full raw JSON for both calls above is in Logs at INFO level - copy it from there if something looks off."
		}
	}
}

//------------------------------------------------------------
// OAuth flow (pattern per Hubitat docs2.hubitat.com/en/developer/app/oauth)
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
		redirect_uri: REDIRECT_URI,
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
	if (!code) {
		log.error "OAuth callback arrived without an authorization code"
		return render(contentType: "text/html", data: "<p>NuHeat did not return an authorization code. Close this and try again.</p>")
	}

	// Hold the token lock for the exchange, so it can't overlap a renewal that
	// is using the OLD refresh token: that renewal would be rejected just after
	// a successful reconnect and wrongly flag the connection as lost.
	Boolean locked = acquireTokenLock()
	if (!locked && !tokenLockStale()) {
		log.error "Could not complete sign-in: another token renewal is still running"
		return render(contentType: "text/html", data: "<p>NuHeat is busy renewing the login. Close this, wait a minute and try again.</p>")
	}
	Map res
	try {
		res = requestToken([grant_type: "authorization_code", code: code, redirect_uri: REDIRECT_URI])
	} finally {
		if (locked) releaseTokenLock()
	}
	if (!res.ok) {
		log.error "Token exchange failed: status=${res.status} detail=${res.detail}"
		return render(contentType: "text/html", data: "<p>Token exchange failed - check the app logs.</p>")
	}

	apiRestored()
	// On a fresh install the user is still on the setup pages, and the install
	// finishes when they tap Done. When reconnecting an installed app, start
	// polling again right away.
	if (state.installed) initialize()
	return render(contentType: "text/html", data: "<p>Connected. Close this and return to the Hubitat app.</p>")
}

//------------------------------------------------------------
// Token handling
//------------------------------------------------------------

/*
 * Asks the token endpoint for tokens and stores them. Used for both the first
 * login (authorization_code) and renewals (refresh_token).
 *
 * requestContentType (not contentType) is deliberate: contentType sets BOTH
 * the outgoing request's Content-Type AND how Hubitat parses the response,
 * overriding the server's real application/json - that was the original "No
 * token received" bug. The form body is encoded by hand for the same reason.
 *
 * Returns [ok, rejected, status, detail]. "rejected" means NuHeat refused
 * the request outright (HTTP 400/401/403) - retrying the same request won't
 * help; anything else (5xx, timeouts) is treated as temporary.
 */
private Map requestToken(Map grant) {
	Map res = [ok: false, rejected: false, status: null, detail: null]
	Map form = grant + [client_id: settings.clientId, client_secret: settings.clientSecret]
	try {
		httpPost([
			uri: "${IDENTITY_BASE}${TOKEN_PATH}",
			requestContentType: "application/x-www-form-urlencoded",
			body: toQueryString(form),
			timeout: 20,
		]) { resp ->
			res.status = resp.status
			if (resp.data instanceof Map && resp.data.access_token) {
				atomicState.authToken = resp.data.access_token
				// This client's refreshTokenUsage=1 (one-time-use): every renewal
				// hands back a new refresh token and kills the old one.
				if (resp.data.refresh_token) {
					atomicState.refreshToken = resp.data.refresh_token
				} else {
					log.warn "Token response did not include a new refresh_token - the next renewal may fail"
				}
				atomicState.tokenExpires = now() + (((resp.data.expires_in ?: 3600) as Long) * 1000L)
				// Field names and the expiry only - never the tokens themselves.
				log.info "NuHeat issued a new access token (expires in ${resp.data.expires_in ?: 3600}s; fields: ${resp.data.keySet()})"
				res.ok = true
			} else {
				res.detail = "no access_token in the response (${resp.data instanceof Map ? 'fields: ' + resp.data.keySet() : 'body was not parsed as a Map'})"
			}
		}
	} catch (groovyx.net.http.HttpResponseException e) {
		res.status = e.getStatusCode()
		res.detail = e.getResponse()?.getData() ?: "no detail"
		res.rejected = (res.status in [400, 401, 403])
	} catch (e) {
		res.detail = e.toString()
	}
	return res
}

private Boolean tokenValid(String rejectedToken) {
	String tok = (String) atomicState.authToken
	Long exp = (atomicState.tokenExpires ?: 0L) as Long
	return tok && tok != rejectedToken && now() < (exp - REFRESH_MARGIN_MS)
}

private Boolean probeDue() {
	Long last = (atomicState.lastProbe ?: atomicState.lostSince ?: 0L) as Long
	return (now() - last) >= LOST_PROBE_MS
}

/*
 * The only path that renews the access token. Returns true when
 * atomicState.authToken is usable. rejectedToken is a token the API just
 * answered 401 for: it is renewed even if it hasn't expired, unless another
 * execution already replaced it.
 */
Boolean ensureToken(String rejectedToken = null) {
	migrateTokenState()
	if (!hasLogin()) return false
	if (tokenValid(rejectedToken)) return true
	// While disconnected, don't hit the token endpoint every cycle: try once
	// an hour in case the rejection was a fluke.
	if (atomicState.connected == sLOST && !probeDue()) return false

	Boolean locked = acquireTokenLock()
	if (!locked) {
		if (!tokenLockStale()) {
			log.warn "Timed out waiting for another token renewal"
			return tokenValid(rejectedToken)
		}
		log.warn "The token lock has been held for over ${(LOCK_STALE_MS / 1000L) as Long}s - assuming it is stuck and renewing without it"
	}
	try {
		// Someone else may have renewed while we waited for the lock.
		if (tokenValid(rejectedToken)) return true
		if (atomicState.connected == sLOST) atomicState.lastProbe = now()
		return refreshAuthToken()
	} finally {
		if (locked) releaseTokenLock()
	}
}

// True when this execution now holds the lock and must release it.
private Boolean acquireTokenLock() {
	if (tokenLock.tryAcquire(30, TimeUnit.SECONDS)) {
		tokenLockTime = now()
		return true
	}
	return false
}

private Boolean tokenLockStale() {
	return (now() - tokenLockTime) > LOCK_STALE_MS
}

private void releaseTokenLock() {
	tokenLock.release()
}

// Caller must hold the token lock.
private Boolean refreshAuthToken() {
	String rt = (String) atomicState.refreshToken
	if (!rt) {
		apiLost("no refresh token is stored")
		return false
	}
	Map res = requestToken([grant_type: "refresh_token", refresh_token: rt])
	if (res.ok) {
		apiRestored()
		return true
	}
	if (res.rejected) {
		// If the saved login was replaced while this request was in flight (a
		// reconnect finished meanwhile), the rejection is about the OLD token
		// and says nothing about the new one.
		if ((String) atomicState.refreshToken != rt) {
			log.info "A token renewal was rejected, but the saved login changed in the meantime - ignoring it"
			return tokenValid(null)
		}
		// 400 invalid_grant is the usual one: the refresh token expired or was
		// already used. NuHeat's client settings only allow a login to be
		// silently renewed for a limited time (30 days in the config Chemelex
		// issued - see README); after that only a new sign-in helps. 401/403
		// would mean the client credentials are wrong. The refresh token is
		// kept (not cleared) so the hourly probe can recover from a fluke.
		apiLost("NuHeat rejected the saved login (HTTP ${res.status}: ${res.detail})")
		return false
	}
	Integer failures = ((atomicState.refreshFailures ?: 0) as Integer) + 1
	atomicState.refreshFailures = failures
	log.warn "Token renewal failed (${res.status ?: res.detail}) - failure ${failures}; will retry on the next poll"
	if (failures >= WARN_AFTER_FAILURES && atomicState.connected != sLOST) setConnected(sWARNING)
	// The current access token may still work until it truly expires.
	Long exp = (atomicState.tokenExpires ?: 0L) as Long
	return !!atomicState.authToken && now() < exp
}

private String connectionProblem() {
	if (atomicState.connected == sLOST) return NEEDS_RECONNECT_MSG
	if (!hasLogin()) return "Not connected to NuHeat - open the NuHeat Conductor app and connect"
	return "Could not renew the NuHeat login just now - will retry on the next poll"
}

//------------------------------------------------------------
// Connection status
//------------------------------------------------------------

// Only records the new status. Telling the devices, relabeling the app and
// sending alerts is done a second later by applyConnectionStatus(), because
// this is often called while the token lock is held, from inside a device's
// own Refresh - and calling back into that device from there is exactly the
// kind of re-entrancy that can hang. A single scheduled call also collapses a
// burst of changes into one update with the latest status.
private void setConnected(String status) {
	if (atomicState.connected == status) return
	atomicState.connected = status
	runIn(1, "applyConnectionStatus")
}

void applyConnectionStatus() {
	String status = (String) atomicState.connected
	if (!status) return
	pushStatusToDevices(status)
	updateStatusLabel(status == sLOST)
}

private void pushStatusToDevices(String status) {
	getChildDevices()?.each {
		try {
			it.setApiStatus(status)
		} catch (e) {
			// An older copy of the driver won't have this method yet.
			log.debug "Could not set apiStatus on ${it.displayName}: ${e}"
		}
	}
}

// Shows "(disconnected)" in red next to the app's name on the Apps page.
private void updateStatusLabel(Boolean lost) {
	try {
		String label = app.label ?: app.name
		Boolean tagged = label.endsWith(LABEL_LOST)
		if (lost && !tagged) {
			app.updateLabel(label + LABEL_LOST)
		} else if (!lost && tagged) {
			app.updateLabel(label.substring(0, label.length() - LABEL_LOST.length()))
		}
	} catch (e) {
		log.debug "Could not update the app label: ${e}"
	}
}

// The login can no longer be renewed on its own. Say so once, loudly, tell
// the user, and stop polling NuHeat until they sign in again.
private void apiLost(String why) {
	if (atomicState.connected == sLOST) return
	log.error "Lost connection to NuHeat: ${why}. Open the NuHeat Conductor app and tap 'Reconnect to NuHeat' - thermostats will not update until you do."
	atomicState.lostSince = now()
	atomicState.remove('lastProbe')
	setConnected(sLOST)
	runEvery3Hours("notifyApiLost")
	// Its own handler name: runIn() under the name of an already-scheduled
	// recurring handler could replace that recurring schedule.
	runIn(1, "notifyApiLostNow")
}

void notifyApiLostNow() {
	notifyApiLost()
}

private void apiRestored() {
	if (atomicState.connected && atomicState.connected != sFULL) log.info "Connection to NuHeat restored"
	atomicState.remove('refreshFailures')
	atomicState.remove('lostSince')
	atomicState.remove('lastProbe')
	unschedule("notifyApiLost")
	setConnected(sFULL)
}

// Repeats every 3 hours until the user reconnects.
void notifyApiLost() {
	if (atomicState.connected != sLOST) {
		unschedule("notifyApiLost")
		return
	}
	String msg = "NuHeat Conductor is disconnected from NuHeat. Open the app and tap 'Reconnect to NuHeat'."
	log.error msg
	settings.notifyDevices?.each { it.deviceNotification(msg) }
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
	// Earlier driver versions scheduled their own refresh on each device, and
	// that schedule survives a code update (only saving a device's Preferences
	// would clear it). Left alone, every device would fire a poll request at
	// the same moment as the app's own schedule, every cycle. Ask each device to
	// drop it; a device still on an old driver without the method is skipped.
	getChildDevices()?.each {
		try {
			it.clearLegacySchedule()
		} catch (e) {
			log.debug "Could not clear the old refresh schedule on ${it.displayName}: ${e}"
		}
	}
	if (atomicState.connected) pushStatusToDevices((String) atomicState.connected)
}

//------------------------------------------------------------
// Polling
//
// One shared poll fetches every thermostat in a single call and hands each
// one to its device, instead of every device polling on its own schedule.
// That's fewer API calls, one place for the schedule to live, and it can't
// silently stop for one device the way a per-device schedule did.
//------------------------------------------------------------

Integer pollMinutes() {
	return ((String) settings.pollInterval ?: "5") as Integer
}

void schedulePolling() {
	unschedule("poll")
	switch ((String) settings.pollInterval ?: "5") {
		case "1": runEvery1Minute("poll"); break
		case "10": runEvery10Minutes("poll"); break
		case "15": runEvery15Minutes("poll"); break
		case "30": runEvery30Minutes("poll"); break
		default: runEvery5Minutes("poll")
	}
}

// Scheduled, and also run shortly after any command that changes something.
void poll() {
	// A code update doesn't re-run updated(), so schedules from older code
	// would linger. If the running code is newer than what last initialized,
	// re-initialize now.
	if ((String) state.versionLabel != version()) {
		log.info "Code updated to ${version()}, re-initializing"
		updated()
		return
	}
	if (!hasLogin()) return

	// One poll at a time. tryAcquire() either gets the lock or doesn't, so
	// simultaneous callers can't all slip through; a poll that is really still
	// running just makes the others skip. Only a lock held far past any
	// possible poll length is treated as stuck (and then we poll without it).
	Boolean locked = pollLock.tryAcquire()
	if (locked) {
		pollLockTime = now()
	} else {
		if ((now() - pollLockTime) < POLL_STALE_MS) return
		log.warn "A previous poll has been running for over ${(POLL_STALE_MS / 1000L) as Long}s - polling anyway"
	}
	try {
		if (!ensureToken()) return   // disconnected, or can't renew right now

		List tstats = apiListThermostats()
		Map<String, Boolean> away = awayByGroup()
		Map<String, String> groups = groupIdBySerial()
		// A thermostat added since the groups were last read has no entry yet;
		// look again (at most hourly) so it gets its home/away status.
		if (tstats.any { !groups.containsKey(it.serialNumber as String) } && groupLookupDue()) {
			groups = groupIdBySerial(true)
		}
		tstats.each { Map t ->
			String serial = t.serialNumber as String
			def dev = getChildDevice(serial)
			if (!dev) return
			// Each device on its own: one thermostat's bad data (or an old driver
			// without the method) must not stop the others from updating.
			try {
				Map data = [:] + t   // a copy, so adding awayMode doesn't touch the parsed response
				Boolean isAway = away[groups[serial]]
				if (isAway != null) data.awayMode = isAway
				dev.updateFromApi(data)
			} catch (e) {
				log.warn "Could not update thermostat ${serial}: ${e}"
			}
		}
		// The fetch itself worked, which is what "last poll" and the watchdog track.
		atomicState.lastPoll = now()
		// A poll that worked proves the connection is fine - this also fills in
		// the status on an install that predates it. (Not from "disconnected":
		// only a successful login/renewal clears that.)
		if (atomicState.connected != sFULL && atomicState.connected != sLOST) apiRestored()
	} catch (e) {
		log.warn "Poll failed: ${e}"
	} finally {
		if (locked) pollLock.release()
	}
}

// What runs shortly after a change. A different handler name from "poll" on
// purpose: runIn() replaces any pending job with the same handler name, which
// would risk replacing the recurring poll schedule itself.
void pollSoon() {
	poll()
}

// Every 10 minutes: if polling has gone quiet (a lost schedule, a hung
// request), start it again.
void watchdog() {
	if (!hasLogin()) return
	Long last = (atomicState.lastPoll ?: 0L) as Long
	Long tolerated = (pollMinutes() * 60000L * 3L) + 60000L
	if (now() - last > tolerated) {
		if (atomicState.connected != sLOST) log.warn "No successful poll for ${((now() - last) / 60000L) as Long} minutes - restarting polling"
		schedulePolling()
		poll()
	}
}

// Called by the thermostat devices' Refresh. Throttled so three devices
// refreshing at once cost one API call, not three.
void componentRefresh(dev) {
	Long last = atomicState.lastPoll as Long
	if (last && now() - last < MIN_CHILD_POLL_MS) {
		log.debug "Refresh from ${dev.displayName} skipped - last poll was ${((now() - last) / 1000L) as Long}s ago"
		return
	}
	poll()
}

//------------------------------------------------------------
// API calls
//
// Field names, required/optional-ness, and status codes below are confirmed
// against the live OpenAPI v2 spec (api.nam.mynuheat.com/swagger/v2/swagger.json)
// and NuHeat's own developer docs (api.mynuheat.com).
//------------------------------------------------------------

private Map bearer(String token) {
	return ["Authorization": "Bearer ${token}".toString()]
}

// Untyped return: GET /api/v2/Thermostat (no serial) returns a JSON array,
// while /api/v2/Account returns a single object. A Map-typed return here
// would throw a ClassCastException on the list endpoint.
//
// If NuHeat answers 401 the token is renewed and the call tried once more.
private def apiGet(String path, Boolean retry = true) {
	if (!ensureToken()) throw new Exception(connectionProblem())
	String token = (String) atomicState.authToken
	def result
	try {
		httpGet([uri: "${API_BASE}${path}", headers: bearer(token), timeout: 20]) { resp -> result = resp.data }
	} catch (groovyx.net.http.HttpResponseException e) {
		if (e.getStatusCode() == 401 && retry && ensureToken(token)) return apiGet(path, false)
		throw e
	}
	return result
}

// After any successful change, poll again shortly so every device picks it up.
private void apiPut(String path, Map body, Boolean retry = true) {
	if (!ensureToken()) throw new Exception(connectionProblem())
	String token = (String) atomicState.authToken
	log.info "PUT ${path} body=${body}"
	try {
		httpPut([
			uri: "${API_BASE}${path}",
			headers: bearer(token),
			requestContentType: "application/json",
			body: JsonOutput.toJson(body),
			timeout: 20,
		]) { resp ->
			log.info "PUT ${path} succeeded, status=${resp.status}"
		}
	} catch (groovyx.net.http.HttpResponseException e) {
		// httpPut throws on non-2xx rather than handing control to the
		// response closure above, so this is where 400s actually land.
		// NuHeat's docs say 400/500 bodies look like {"messages": [...]}.
		if (e.getStatusCode() == 401 && retry && ensureToken(token)) {
			apiPut(path, body, false)
			return
		}
		log.error "PUT ${path} failed: status=${e.getStatusCode()} body=${e.getResponse()?.getData()}"
		throw e
	}
	runIn(15, "pollSoon")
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

Map apiGetAccount() {
	return apiGet("/api/v2/Account")
}

//------------------------------------------------------------
// v1 fallback: away mode (home/away), for parity with the pre-migration
// driver's "home" attribute (sourced from the old API's GroupAwayMode).
// v2's ThermostatModel has neither an awayMode-equivalent field nor even a
// groupId to look one up with (confirmed from the raw schema) - v1 has
// both, confirmed from api.nam.mynuheat.com/swagger/v1/swagger.json:
//   v1 ThermostatModel.groupId (string) - links a thermostat to its group
//   v1 GroupModel.awayMode (boolean)   - read it, and PUT /api/v1/Group
//                                        { groupId, awayMode } to change it
// Away mode belongs to the GROUP, so changing it affects every thermostat in
// that group. Patrick (Chemelex PM, on the GitHub migration thread) confirmed
// mixing v1 and v2 calls against the same account is fine.
//------------------------------------------------------------

// serialNumber -> groupId rarely changes, so it's cached in app state rather
// than re-fetched every poll. "Have I looked yet" is tracked separately from
// the mapping itself (groupIdsFetchedAt), so an account that legitimately
// returns no groups isn't re-queried on every single poll.
private Map<String, String> groupIdBySerial(Boolean force = false) {
	if (force || state.groupIdsFetchedAt == null) {
		try {
			def thermostatsV1 = apiGet("/api/v1/Thermostat")
			Map<String, String> mapping = [:]
			(thermostatsV1 instanceof List ? thermostatsV1 : []).each { t ->
				if (t.serialNumber && t.groupId) mapping[t.serialNumber as String] = t.groupId as String
			}
			state.groupIdBySerial = mapping
			state.groupIdsFetchedAt = now()
			log.info "Built groupId mapping: ${mapping}"
		} catch (e) {
			log.warn "Could not look up thermostat groups (${e}); home/away won't update until it works"
		}
	}
	return (state.groupIdBySerial ?: [:]) as Map
}

// True if the groups haven't been read in the last hour (the limit on how
// often a thermostat missing from the mapping triggers another look).
private Boolean groupLookupDue() {
	Long last = (state.groupIdsFetchedAt ?: 0L) as Long
	return (now() - last) >= GROUP_RELOOKUP_MS
}

// groupId -> awayMode for every group on the account, in one call.
private Map<String, Boolean> awayByGroup() {
	Map<String, Boolean> away = [:]
	try {
		def groups = apiGet("/api/v1/Group")
		(groups instanceof List ? groups : []).each { g ->
			if (g.groupId != null && g.awayMode != null) away[g.groupId as String] = (g.awayMode as Boolean)
		}
	} catch (e) {
		log.warn "Could not read away mode (${e}); leaving home/away as it was"
	}
	return away
}

// Called by the thermostat device's setAwayMode command.
Boolean componentSetAwayMode(dev, Boolean awayMode) {
	String sn = dev.deviceNetworkId
	String groupId = groupIdBySerial()[sn]
	if (!groupId) {
		groupId = groupIdBySerial(true)[sn]   // maybe the mapping is stale - look once more
	}
	if (!groupId) {
		log.error "No NuHeat group found for thermostat ${sn}; cannot set away mode"
		return false
	}
	log.info "Setting away mode ${awayMode ? 'ON' : 'OFF'} for group ${groupId} (affects every thermostat in that group)"
	apiPut("/api/v1/Group", [groupId: groupId, awayMode: awayMode])
	return true
}

//------------------------------------------------------------
// v2 mode changes - exposed to child drivers via parent.methodName(...)
//------------------------------------------------------------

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
