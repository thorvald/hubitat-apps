import groovy.transform.Field

@Field static final String VERSION = '1.0.1'
@Field static final int POLL_SECONDS = 60

definition(
    name: 'Power Control',
    namespace: 'thorvald',
    author: 'Thorvald Natvig',
    description: 'Keeps thermostats in Auto while the power switch is on and Off while it is off.',
    category: 'Convenience',
    iconUrl: '',
    iconX2Url: '',
    iconX3Url: '',
    importUrl: 'https://raw.githubusercontent.com/thorvald/hubitat-apps/main/apps/power-control/power-control.groovy',
    singleThreaded: true
)

preferences {
    section("Power Control ${VERSION}") {
        input 'enabled', 'bool', title: 'Enable Power Control', defaultValue: true
        input 'powerSwitch', 'capability.switch', title: 'Power switch (on = Auto, off = Off)',
            multiple: false, required: true, showFilter: true
        input 'thermostats', 'capability.thermostat', title: 'Thermostats with Auto and Off modes',
            multiple: true, required: true
        input 'pollSeconds', 'number', title: 'Polling interval (seconds)',
            defaultValue: POLL_SECONDS, range: '1..3600', required: true
        input 'logEnable', 'bool', title: 'Enable debug logging for 30 minutes', defaultValue: false
    }
}

void installed() {
    initialize()
}

void updated() {
    initialize()
}

void initialize() {
    if (settings.logEnable) {
        runIn(1800, 'logsOff', [misfire: 'ignore'])
        logDebug "Debug logging enabled for 30 minutes. Poll interval ${settings.pollSeconds ?: POLL_SECONDS}s"
    } else {
        unschedule('logsOff')
    }
    checkPower()
}

void logsOff() {
    logDebug 'Turning off debug logging'
    app.updateSetting('logEnable', [value: 'false', type: 'bool'])
}

void hubStartupHandler() {
    // Give the switch driver a polling interval to report power after a hub restart.
    if (settings.enabled != false) {
        scheduleNextCheck()
    }
}

void checkPower() {
    if (settings.enabled == false) {
        unschedule('checkPower')
        logDebug 'Power Control disabled'
        return
    }
    scheduleNextCheck()
    // Read the published switch. Calling Refresh on the Savant driver bypasses its holds.
    String power = settings.powerSwitch?.currentValue('switch', true)
    if (!(power in ['on', 'off'])) {
        logDebug "Power switch reports ${power ?: 'unknown'}, leaving thermostats unchanged"
        return
    }

    String target = power == 'on' ? 'auto' : 'off'
    logDebug "${settings.powerSwitch.displayName} is ${power}, target mode is ${target}"
    settings.thermostats.each { thermostat ->
        try {
            String mode = thermostat.currentValue('thermostatMode', true)
            if (mode == target) {
                logDebug "${thermostat.displayName} is already in ${target} mode"
            } else {
                logDebug "Setting ${thermostat.displayName} from ${mode ?: 'unknown'} to ${target}"
                thermostat.setThermostatMode(target)
            }
        } catch (Exception e) { // groovylint-disable-line CatchException
            log.warn "Could not set ${thermostat.displayName} to ${target}: ${e.message}"
        }
    }
}

private void scheduleNextCheck() {
    runIn(settings.pollSeconds ?: POLL_SECONDS, 'checkPower', [overwrite: true, misfire: 'ignore'])
}

private void logDebug(String message) {
    if (settings.logEnable) {
        log.debug "${app.label}: ${message}"
    }
}
