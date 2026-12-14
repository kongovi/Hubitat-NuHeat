/**
 *  NuHeat Thermostat (Child Driver)
 *
 *  Derivative work. Capability declarations, command signatures, and
 *  temperature-conversion math are carried over from
 *  nuheat-signature-thermostatHE.groovy in
 *  https://github.com/imnotbob/Hubitat-NuHeat, whose own header states:
 *
 *      NuHeat Signature Thermostat
 *      Modified for HE by ERS 11/06/2020
 *      Copyright 2016 ericvitale@gmail.com
 *      Licensed under the Apache License, Version 2.0
 *      Thanks to @erobertshaw for providing initial api URLs and initial code.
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
 *  Modified from the original: the entire network/auth layer was rewritten
 *  (this file now holds no credentials at all - see NuHeat_Conductor_App.groovy,
 *  the new parent app it delegates to via parent.apiXxx(...)), since the
 *  legacy session-based API the original used was retired by Chemelex in
 *  July 2026.
 *
 *  STATUS: verified live against a real 3-thermostat account (2026-08-05).
 *  Capability list, command surface, and temperature conversion math are
 *  carried over unchanged - confirmed correct live (raw hundredths-of-C
 *  values converted to sensible real-world F temperatures matching each
 *  thermostat's actual isHeating state). Field names in updateFromApi() are
 *  confirmed against both the live v2 schema and real responses.
 *  `temperatureType` (see the parent app's TEMPERATURE_TYPE_ABSOLUTE): 0 =
 *  Absolute (the value is the setpoint, which is what this driver sends), 1 =
 *  Relative (the value is a delta added to the room temperature) - per
 *  NuHeat's v2 spec. Sending 1 with an absolute value crashes the server
 *  with a 500, as seen live. `mode`: 1=Auto,
 *  2=Hold, and 3=Manual are all confirmed live via read-back after real
 *  Mode/Auto, Mode/Hold, and Mode/Manual calls - nothing here is still an
 *  assumption.
 *
 *  Two things the old driver had that v2 doesn't return at all (confirmed
 *  absent from the raw schema, not just undocumented):
 *   - Per-thermostat MinTemp/MaxTemp - falls back to configurable preference
 *     defaults instead of device-reported values.
 *   - "home"/away (old API's GroupAwayMode) - v2 has no equivalent, not even
 *     a groupId to look one up with. Restored via a v1 fallback instead (the
 *     parent app reads it from v1's GroupModel.awayMode and passes it in as
 *     data.awayMode), and the setAwayMode command writes it back.
 *
 *  Polling lives in the parent app, not here: it fetches every thermostat in
 *  one call and calls updateFromApi() on each device. (Earlier versions of
 *  this driver polled on a per-device schedule, but that schedule was only
 *  created by updated(), which Hubitat never calls for devices an app
 *  creates - so those devices silently never refreshed.) This device just
 *  reports what it's given; Refresh asks the app to poll, which throttles
 *  repeat requests.
 *
 *  Added 2026-12-13 and not yet run on a hub: central polling, apiStatus,
 *  holdUntil/online attributes, and setAwayMode.
 */

import groovy.time.TimeCategory
import groovy.transform.Field

@Field static final String sTRACE = 'TRACE'
@Field static final String sDEBUG = 'DEBUG'
@Field static final String sINFO = 'INFO'
@Field static final String sWARN = 'WARN'
@Field static final String sERROR = 'ERROR'

metadata {
	definition(name: "NuHeat Thermostat", namespace: "nuheat", author: "you") {
		capability "Actuator"
		capability "Temperature Measurement"
		capability "ThermostatCoolingSetpoint" // present only so Google Home sees a full thermostat
		capability "ThermostatHeatingSetpoint"
		capability "ThermostatMode"
		capability "ThermostatOperatingState"
		capability "ThermostatSetpoint"
		capability "Refresh"
		capability "Sensor"

		command "resume"
		command("indefiniteHold", [
			["name": "Temperature", "description": "Heating setpoint in degrees", "type": "NUMBER"]
		])
		command("setHeatingSetpointWithHoldTime", [
			["name": "Temperature*", "description": "Heating setpoint in degrees", "type": "NUMBER"],
			["name": "Date*", "type": "DATE", "description": "Date object with time to end temperature override"],
		])
		command("setHeatingSetpointWithHoldHours", [
			["name": "Temperature*", "description": "Heating setpoint in degrees", "type": "NUMBER"],
			["name": "Hours*", "type": "NUMBER", "range": "1..23", "description": "Hours until end of temperature override"],
		])

		// Turns NuHeat away mode on or off. Away mode belongs to the NuHeat
		// GROUP, so this changes every thermostat in the same group.
		command("setAwayMode", [
			["name": "Mode*", "type": "ENUM", "constraints": ["away", "home"], "description": "away or home (applies to every thermostat in this NuHeat group)"]
		])

		attribute "supportedThermostatModes", "string"
		attribute "scheduleStatus", "string"
		attribute "home", "string"
		attribute "holdUntil", "string"   // when a timed hold ends (UTC, ISO-8601), or "none"
		attribute "online", "string"      // "true" / "false" - whether NuHeat can reach the thermostat
		attribute "apiStatus", "string"   // connected / warning / disconnected - the app's link to NuHeat
	}

	preferences {
		input "defaultHoldTime", "number", title: "Default hold time on setting heat setpoint (hours)", defaultValue: 1, range: "1..23"
		input "defaultMinTemp", "number", title: "Minimum settable temperature (v2 API doesn't report this device-side)", defaultValue: 41
		input "defaultMaxTemp", "number", title: "Maximum settable temperature (v2 API doesn't report this device-side)", defaultValue: 104
		input "defaultHoldTemperature", "number", title: "Default indefinite hold temperature", defaultValue: 41
		input name: "logEnable", type: "bool", title: "Enable debug logging", defaultValue: true
		input name: "txtEnable", type: "bool", title: "Enable descriptionText logging", defaultValue: true
		input "logging", "enum", title: "Log level", defaultValue: "INFO", options: ["TRACE", "DEBUG", "INFO", "WARN", "ERROR"]
	}
}

void log(String data, String type) {
	// Debug logging switches itself off after 30 minutes (logsOff), but
	// warnings and errors - e.g. "connection to NuHeat: disconnected" - must
	// keep showing, or they'd vanish exactly when something is wrong.
	if (!logEnable && type != sWARN && type != sERROR) return
	String ndata = "NuHeat -- ${device.displayName} -- ${data ?: ''}"
	switch (type?.toUpperCase()) {
		case sTRACE: log.trace ndata; break
		case sDEBUG: log.debug ndata; break
		case sINFO: log.info ndata; break
		case sWARN: log.warn ndata; break
		case sERROR: log.error ndata; break
	}
}

//------------------------------------------------------------
// Lifecycle
//------------------------------------------------------------

void installed() {
	Integer myVal = (defaultMinTemp ?: 41) as Integer
	Integer myTemp = 80
	if (getTemperatureScale() == 'C') {
		myTemp = 28
		myVal = 5
	}
	sendEvent(name: "coolingSetpoint", value: myTemp, unit: getTemperatureScale())
	List<String> supportedThermostatModes = ["heat"] // matches HE capability set (no "emergency heat")
	sendEvent(name: "supportedThermostatModes", value: supportedThermostatModes, displayed: false)
	sendEvent(name: "thermostatMode", value: "heat")
	// No refresh schedule here: the parent app polls NuHeat once for all
	// thermostats and calls updateFromApi() on each device. (A schedule that
	// lived here only got created by updated(), which Hubitat never calls for
	// devices an app creates - so those devices silently never refreshed.)
}

void updated() {
	// Also clears the old per-device refresh schedule left by earlier versions
	// of this driver. Harmless if there isn't one.
	unschedule()
	if (logEnable) runIn(1800, logsOff)
	refresh()
}

// Called by the parent app (not by users). Devices created by earlier driver
// versions still have their old 5-minute refresh job after a code update -
// only updated() clears it, and that needs someone to save Preferences. Left
// running, each device would ask for a poll at the same instant as the app's
// own schedule, every cycle.
void clearLegacySchedule() {
	unschedule("refresh")
}

void logsOff() {
	device.updateSetting("logEnable", [value: "false", type: "bool"])
}

//------------------------------------------------------------
// Refresh / status
//------------------------------------------------------------

// Asks the parent app to poll NuHeat. The app answers all thermostats in one
// call and ignores requests that come right after a poll, so this is cheap.
void refresh() {
	log("Refresh requested.", sINFO)
	try {
		parent.componentRefresh(device)
	} catch (e) {
		log("Refresh failed: ${e}", sWARN)
	}
}

void poll() { refresh() }

// Called by the parent app (not by users) when its connection to NuHeat
// changes: connected / warning / disconnected.
void setApiStatus(String status) {
	if (device.currentValue("apiStatus") != status) {
		if (status == "connected") {
			log("Connection to NuHeat: ${status}", sINFO)
		} else {
			log("Connection to NuHeat: ${status}", sWARN)
		}
		sendEvent(name: "apiStatus", value: status)
	}
}

// Called by the parent app after each poll with this thermostat's data: the
// v2 ThermostatModel fields, plus awayMode (from v1's group) when known.
//
// Field names confirmed against the live v2 schema (ThermostatModel in
// api.nam.mynuheat.com/swagger/v2/swagger.json) and real responses:
// serialNumber, name, currentTemperature, online, isHeating,
// setPointTemperature, holdUntil, mode, errorState.
// `mode` (an unlabeled int32 in the schema) is confirmed live: 1=Auto,
// 2=Hold, 3=Manual.
void updateFromApi(Map data) {
	if (!data) return
	log("Raw thermostat response: ${data}", sDEBUG)
	String scale = getTemperatureScale()

	def temp = setpointToTemperature(data.currentTemperature as Integer)
	def setPoint = setpointToTemperature(data.setPointTemperature as Integer)
	log("Readable: current=${temp}${scale}, setpoint=${setPoint}${scale}, mode=${data.mode}, heating=${data.isHeating}", sINFO)

	sendEvent(name: "temperature", value: temp, unit: scale)
	sendEvent(name: "heatingSetpoint", value: setPoint, unit: scale)
	sendEvent(name: "thermostatSetpoint", value: setPoint, unit: scale)

	sendEvent(name: "thermostatOperatingState", value: data.isHeating ? "heating" : "idle")

	switch (data.mode as Integer) {
		case 1: sendEvent(name: "scheduleStatus", value: "running"); break
		case 2: sendEvent(name: "scheduleStatus", value: "temporary hold"); break
		case 3: sendEvent(name: "scheduleStatus", value: "indefinite hold"); break
		default: log("Unrecognized mode value: ${data.mode}", sWARN)
	}

	// holdUntil comes back in UTC (e.g. 2026-08-06T01:47:00+00:00); null when no
	// timed hold is active.
	sendEvent(name: "holdUntil", value: data.holdUntil ?: "none")
	sendEvent(name: "online", value: (data.online == false) ? "false" : "true")

	// awayMode is added by the parent app from the v1 group; absent if that
	// lookup failed this time, in which case the last known value stands.
	if (data.awayMode != null) sendEvent(name: "home", value: data.awayMode ? "away" : "home")

	if (data.errorState) log("Thermostat reports error state: ${data.errorState}", sWARN)
	if (data.online == false) log("Thermostat reports offline", sWARN)
}

// NuHeat away mode belongs to the thermostat's GROUP, so this changes every
// thermostat in the same group, not just this one.
void setAwayMode(String mode) {
	if (!(mode in ["away", "home"])) {
		log("setAwayMode(${mode}) - expected 'away' or 'home'", sERROR)
		return
	}
	log("Setting away mode to ${mode} (applies to every thermostat in this NuHeat group)", sINFO)
	try {
		if (parent.componentSetAwayMode(device, mode == "away")) {
			sendEvent(name: "home", value: mode)
		}
	} catch (e) {
		log("setAwayMode failed: ${e}", sERROR)
	}
}

//------------------------------------------------------------
// Setpoint / mode commands - delegated to the parent app
//------------------------------------------------------------

void setHeatingSetpoint(degrees) {
	Integer d = defaultHoldTime ? defaultHoldTime.toInteger() : 1
	setHeatingSetpointWithHoldHours(degrees, d)
}

void setHeatingSetpointWithHoldTime(degrees, Date date) {
	if (date == null || date.getTime() < now()) {
		log("Bad date ${date}", sERROR)
		return
	}
	// NuHeat's docs specify ISO-8601 UTC as yyyy-MM-ddTHH:mm:ssZ (literal "Z").
	// Java/Groovy's "Z" pattern letter instead emits "+0000" (RFC 822 style,
	// no colon) - not what's documented, and not guaranteed to be accepted.
	// Since we already normalize to GMT, emit a literal Z instead.
	String sdate = date.format("yyyy-MM-dd'T'HH:mm:ss'Z'", TimeZone.getTimeZone('GMT'))
	log("Setting heating setpoint to ${degrees} (hold) until ${sdate}", sINFO)

	parent.apiSetModeHold(device.deviceNetworkId, temperatureToSetpoint(degrees), sdate)

	sendEvent(name: "heatingSetpoint", value: degrees, unit: getTemperatureScale())
	sendEvent(name: "thermostatSetpoint", value: degrees, unit: getTemperatureScale())
	sendEvent(name: "scheduleStatus", value: "temporary hold")
}

void setHeatingSetpointWithHoldHours(degrees, hours) {
	if (hours == null || hours < 1 || hours > 23) {
		log("Bad hours ${hours}", sERROR)
		return
	}
	Date date = new Date()
	Integer h = hours.toInteger()
	use(TimeCategory) { date = date + h.hours }
	setHeatingSetpointWithHoldTime(degrees, date)
}

void indefiniteHold(degrees) {
	if (!degrees) degrees = defaultHoldTemperature ?: defaultMinTemp
	log("Setting indefinite hold at ${degrees}", sINFO)

	parent.apiSetModeManual(device.deviceNetworkId, temperatureToSetpoint(degrees))

	sendEvent(name: "heatingSetpoint", value: degrees, unit: getTemperatureScale())
	sendEvent(name: "thermostatSetpoint", value: degrees, unit: getTemperatureScale())
	sendEvent(name: "scheduleStatus", value: "indefinite hold")
}

void resume() {
	log("Resuming schedule", sINFO)
	parent.apiSetModeAuto(device.deviceNetworkId)
	sendEvent(name: "scheduleStatus", value: "running")
}

void setCoolingSetpoint(degrees) {
	log("setCoolingSetpoint(...) is not supported", sERROR)
}

void setThermostatMode(String value) {
	if (value == 'heat') { heat(); return }
	if (value == 'off') { off(); return }
	log("setThermostatMode(${value}) is not supported", sERROR)
}

// The thermostat has no confirmed "off" state (per community testing, NuHeat
// Signature units only ever report Auto/Hold/Manual) - "off" is approximated
// as an indefinite hold at the configured minimum temperature, same as the
// pre-migration driver did.
void off() { indefiniteHold(null) }
void heat() { log("Heating...", sINFO) }
void cool() { log("cool() is not supported", sERROR) }
void auto() { log("auto() is not supported", sERROR) }
void emergencyHeat() { log("emergencyHeat() is not supported", sERROR) }

def parse(String description) {
	log("parse() description = ${description}", sDEBUG)
}

//------------------------------------------------------------
// Temperature conversion - unchanged from the pre-migration driver. Both the
// old session API and the new v2 API represent setpoints as hundredths of a
// degree Celsius, per the community thread's independent confirmation.
//------------------------------------------------------------

Integer temperatureToSetpoint(value) {
	Double t = value.toDouble()
	if (getTemperatureScale() == 'F') t = (t - 32.0D) / 1.8D
	t = Math.round(t * 200.0D) / 2.0D
	return t.toInteger()
}

def setpointToTemperature(Integer value) {
	Double t = Math.round(value / 100.0D * 2.0D) / 2.0D
	if (getTemperatureScale() == 'F') t = Math.round(t * 1.8D + 32.0D)
	if (getTemperatureScale() == 'F') return t.toInteger()
	return t
}
