/**
 *  NuHeat Thermostat (Child Driver)
 *
 *  Companion driver to the "NuHeat Conductor" parent app. Holds no
 *  credentials itself - all API calls are delegated to the parent app via
 *  parent.apiXxx(...), which owns the OAuth token and does the HTTP work.
 *
 *  STATUS: scaffold, ported from the pre-migration driver
 *  (github.com/imnotbob/Hubitat-NuHeat) with the network/auth layer replaced.
 *  Capability list, command surface, and temperature conversion math are
 *  carried over unchanged - those don't depend on which API version is
 *  behind them. Field mappings in updateFromApi() are unverified against a
 *  live account; see TODOs there and in the parent app.
 *
 *  Known gaps vs. the original driver (see conversation notes):
 *   - "home"/away (from GroupAwayMode in the old API) has no confirmed
 *     equivalent in OpenAPI v2. Left unimplemented for now.
 *   - Per-thermostat MinTemp/MaxTemp aren't exposed by v2. Falls back to a
 *     configurable preference default instead of a device-reported value.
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

		attribute "supportedThermostatModes", "string"
		attribute "scheduleStatus", "string"
	}

	preferences {
		input "defaultHoldTime", "number", title: "Default hold time on setting heat setpoint (hours)", defaultValue: 1, range: "1..23"
		input "defaultMinTemp", "number", title: "Minimum settable temperature (v2 API doesn't report this device-side)", defaultValue: 41
		input "defaultHoldTemperature", "number", title: "Default indefinite hold temperature", defaultValue: 41
		input "autoRefresh1", "bool", title: "Auto refresh (5 mins)", defaultValue: true
		input name: "logEnable", type: "bool", title: "Enable debug logging", defaultValue: true
		input name: "txtEnable", type: "bool", title: "Enable descriptionText logging", defaultValue: true
		input "logging", "enum", title: "Log level", defaultValue: "INFO", options: ["TRACE", "DEBUG", "INFO", "WARN", "ERROR"]
	}
}

void log(String data, String type) {
	if (!logEnable) return
	String ndata = "NuHeat -- ${device.label} -- ${data ?: ''}"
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
}

void updated() {
	unschedule()
	if (autoRefresh1) {
		log("Scheduling auto refresh every 5 minutes.", sINFO)
		runEvery5Minutes(refresh)
	}
	if (logEnable) runIn(1800, logsOff)
	refresh()
}

void logsOff() {
	device.updateSetting("logEnable", [value: "false", type: "bool"])
}

//------------------------------------------------------------
// Refresh / status
//------------------------------------------------------------

void refresh() {
	log("Refreshing status.", sINFO)
	try {
		Map data = parent.apiGetThermostat(device.deviceNetworkId)
		updateFromApi(data)
	} catch (e) {
		log("Refresh failed: ${e}", sERROR)
	}
}

void poll() { refresh() }

// TODO CONFIRM: field names/casing against a live /api/v2/Thermostat/{serial}
// response. Taken from the Swagger schema summary:
//   serialNumber, name, currentTemperature, online, isHeating,
//   setPointTemperature, holdUntil, mode, errorState
// mode enum (int) is assumed 1=Auto, 2=Hold, 3=Manual per community PoC
// notes in https://github.com/home-assistant/core/issues/175923 - NOT
// confirmed against real hardware.
void updateFromApi(Map data) {
	if (!data) return
	String scale = getTemperatureScale()

	def temp = setpointToTemperature(data.currentTemperature as Integer)
	sendEvent(name: "temperature", value: temp, unit: scale)

	def setPoint = setpointToTemperature(data.setPointTemperature as Integer)
	sendEvent(name: "heatingSetpoint", value: setPoint, unit: scale)
	sendEvent(name: "thermostatSetpoint", value: setPoint, unit: scale)

	sendEvent(name: "thermostatOperatingState", value: data.isHeating ? "heating" : "idle")

	switch (data.mode as Integer) {
		case 1: sendEvent(name: "scheduleStatus", value: "running"); break
		case 2: sendEvent(name: "scheduleStatus", value: "temporary hold"); break
		case 3: sendEvent(name: "scheduleStatus", value: "indefinite hold"); break
		default: log("Unrecognized mode value: ${data.mode}", sWARN)
	}

	if (data.errorState) log("Thermostat reports error state: ${data.errorState}", sWARN)
	if (data.online == false) log("Thermostat reports offline", sWARN)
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
	String sdate = date.format("yyyy-MM-dd'T'HH:mm:ssZ", TimeZone.getTimeZone('GMT'))
	log("Setting heating setpoint to ${degrees} (hold) until ${sdate}", sINFO)

	parent.apiSetModeHold(device.deviceNetworkId, temperatureToSetpoint(degrees), sdate)

	sendEvent(name: "heatingSetpoint", value: degrees, unit: getTemperatureScale())
	sendEvent(name: "thermostatSetpoint", value: degrees, unit: getTemperatureScale())
	sendEvent(name: "scheduleStatus", value: "temporary hold")
	runIn(30, refresh)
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
	runIn(30, refresh)
}

void resume() {
	log("Resuming schedule", sINFO)
	parent.apiSetModeAuto(device.deviceNetworkId)
	sendEvent(name: "scheduleStatus", value: "running")
	runIn(30, refresh)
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
