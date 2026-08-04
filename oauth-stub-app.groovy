/**
 *  NuHeat OAuth Stub (throwaway)
 *
 *  Purpose only: enable OAuth on a Hubitat app and confirm the cloud OAuth
 *  endpoint details before requesting API credentials from Chemelex. This
 *  is NOT the real NuHeat integration - delete it once you've confirmed
 *  the values below and gotten a Client ID/Secret from Chemelex.
 */

definition(
	name: "NuHeat OAuth Stub",
	namespace: "scratch",
	author: "you",
	description: "Throwaway app to confirm Hubitat OAuth cloud endpoint details",
	category: "My Apps",
	iconUrl: "",
	iconX2Url: "",
	oauth: true,
	singleInstance: true,
)

preferences {
	page(name: "mainPage", title: "NuHeat OAuth Stub - Setup Info", install: true, uninstall: true)
}

mappings {
	path("/oauth/callback") { action: [GET: "oauthCallback"] }
}

def installed() {}
def updated() {}

def mainPage() {
	if (!state.accessToken) {
		try {
			createAccessToken()
		} catch (e) {
			return dynamicPage(name: "mainPage") {
				section("OAuth is not enabled for this app yet") {
					paragraph "Save this app first, then use the three-dot menu (top right of the Apps Code page) > OAuth > Enable OAuth In App > Update. Then reopen this app."
					paragraph "Error seen: ${e}"
				}
			}
		}
	}

	dynamicPage(name: "mainPage") {
		section("Give these two values to Chemelex when requesting API access") {
			paragraph "Redirect URI (fixed - same for every Hubitat hub, confirmed against Hubitat's own docs):"
			paragraph "<b>https://cloud.hubitat.com/oauth/stateredirect</b>"
			paragraph "Grant type to request: <b>Authorization Code</b> (not Implicit - a Hubitat app can only catch a code in a query string, not a token in a URL fragment)"
		}
		section("For your reference (not needed by Chemelex)") {
			paragraph "Your hub's cloud API base: ${getFullApiServerUrl() ?: 'unavailable - hub may not be cloud-connected'}"
			paragraph "This app's access token was created successfully: state.accessToken is set."
		}
	}
}

def oauthCallback() {
	render contentType: "text/html", data: "<p>Stub callback reached OK.</p>"
}
