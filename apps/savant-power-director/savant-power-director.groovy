import groovy.transform.Field
import java.time.Duration
import java.time.Instant

@Field static final String VERSION = '1.0.1'
@Field static final int POLL_SECONDS = 60
@Field static final int BATTERY_MINUTES = 10
@Field static final int MAINS_MINUTES = 5
@Field static final int TIMEOUT_SECONDS = 4

@Field static final String QUERY = '''from(bucket: "localHub")
  |> range(start: -30s)
  |> filter(fn: (r) => r._measurement == "HW-GE0uaS9qSTmGIdm31rA" and r._field == "power")
  |> filter(fn: (r) => r.channel == "Energy.Grid.IsAvailable")
  |> last()
  |> keep(columns: ["_time", "_stop", "_value"])'''

metadata {
    definition(
        name: 'Savant Power Director',
        namespace: 'thorvald',
        author: 'Thorvald Natvig',
        singleThreaded: true,
        importUrl: 'https://raw.githubusercontent.com/thorvald/hubitat-apps/main/apps/savant-power-director/' +
            'savant-power-director.groovy'
    ) {
        capability 'PowerSource'
        capability 'Switch'
        capability 'Initialize'
        capability 'Refresh'
    }

    preferences {
        input name: 'ipAddress', type: 'text', title: 'Power Director address',
            defaultValue: '172.20.0.70', required: true
        input name: 'influxToken', type: 'password', title: 'InfluxDB token for localHub', required: true
        input name: 'pollInterval', type: 'number', title: 'Polling interval (seconds)',
            defaultValue: POLL_SECONDS, range: '5..3600', required: true
        input name: 'batteryHold', type: 'number', title: 'Minutes before reporting battery (off)',
            defaultValue: BATTERY_MINUTES, range: '0..1440', required: true
        input name: 'mainsHold', type: 'number', title: 'Minutes before reporting mains (on)',
            defaultValue: MAINS_MINUTES, range: '0..1440', required: true
        input name: 'logEnable', type: 'bool', title: 'Enable debug logging for 30 minutes', defaultValue: false
    }
}

void installed() {
    startPolling(false)
}

void updated() {
    startPolling(false)
}

void initialize() {
    startPolling(true)
}

private void startPolling(boolean immediate) {
    unschedule()
    updateDataValue('driverVersion', VERSION)
    state.request = null
    if (!immediate) {
        state.lastSample = null
        state.candidate = null
    }
    if (settings.logEnable) {
        runIn(1800, 'logsOff')
        logDebug "Debug logging enabled for 30 minutes. Poll interval ${settings.pollInterval ?: POLL_SECONDS}s"
    }
    if (settings.influxToken && settings.ipAddress) {
        pollGrid(immediate)
    } else {
        logDebug 'Waiting for the Power Director address and InfluxDB token'
    }
}

void logsOff() {
    logDebug 'Turning off debug logging'
    device.updateSetting('logEnable', [value: 'false', type: 'bool'])
}

void on() {
    logDebug 'On command, simulating mains'
    publishSource('mains')
}

void off() {
    logDebug 'Off command, simulating battery'
    publishSource('battery')
}

private void publishSource(String source) {
    // Only polls started after a manual command can reverse it.
    state.request = null
    state.candidate = null
    String indicator = source == 'mains' ? 'on' : 'off'
    if (device.currentValue('powerSource') != source) {
        logDebug "Reporting powerSource ${source}"
        sendEvent(name: 'powerSource', value: source)
    }
    if (device.currentValue('switch') != indicator) {
        logDebug "Reporting switch ${indicator}"
        sendEvent(name: 'switch', value: indicator)
    }
}

private void observe(String source) {
    if (device.currentValue('powerSource') == source) {
        logDebug "Still on ${source}" + (state.candidate ? ", cancelling ${state.candidate.source} hold" : '')
        state.candidate = null
        return
    }
    Long at = now()
    if (state.candidate?.source != source) {
        state.candidate = [source: source, since: at]
    }
    def minutes = source == 'battery' ? settings.batteryHold : settings.mainsHold
    if (minutes == null) {
        minutes = source == 'battery' ? BATTERY_MINUTES : MAINS_MINUTES
    }
    Long elapsed = at - state.candidate.since
    logDebug "Observed ${source} for ${elapsed.intdiv(1000)}s of the ${minutes}-minute hold"
    if (elapsed >= (minutes as Long) * 60000L) {
        publishSource(source)
    }
}

void pollGrid(boolean immediate = false) {
    runIn(settings.pollInterval ?: POLL_SECONDS, 'pollGrid')
    queryGrid(immediate)
}

void refresh() {
    queryGrid(true)
}

private void queryGrid(boolean immediate) {
    checkRequest()
    if (state.request) {
        if (immediate) {
            state.request = state.request + [immediate: true]
            logDebug 'Using the query in progress for Refresh'
        }
        return
    }
    if (!settings.ipAddress || !settings.influxToken) {
        logDebug 'Skipping query, missing address or token'
        return
    }
    Map params = [
        uri: "http://${settings.ipAddress.trim()}:8086".toString(),
        path: '/api/v2/query',
        query: [org: 'Racepoint Energy'],
        headers: [Authorization: 'Token ' + settings.influxToken.trim(), Accept: 'application/csv'],
        requestContentType: 'application/vnd.flux',
        contentType: 'text/plain',
        body: QUERY,
        timeout: TIMEOUT_SECONDS,
        followRedirects: false
    ]
    String id = UUID.randomUUID()
    state.request = [id: id, sent: now(), immediate: immediate]
    logDebug "Querying ${params.uri}${params.path} (request ${id}, immediate ${immediate})"
    try {
        asynchttpPost('gridReply', params, [requestId: id])
        runIn(TIMEOUT_SECONDS + 1, 'checkRequest')
    } catch (Exception ignored) { // groovylint-disable-line CatchException
        failed('could not send query')
    }
}

void checkRequest() {
    if (state.request && now() - state.request.sent >= TIMEOUT_SECONDS * 1000L) {
        failed('query timed out')
    }
}

void gridReply(resp, Map data) {
    checkRequest()
    if (!state.request || state.request.id != data.requestId) {
        logDebug "Ignoring late reply to ${data.requestId}"
        return
    }
    Long sent = state.request.sent
    Map reading
    try {
        logDebug "HTTP ${resp?.status} after ${now() - sent}ms (request ${data.requestId})"
        if (resp?.status != 200 || resp.hasError()) {
            failed("HTTP ${resp?.status}")
            return
        }
        String body = resp.data
        if (settings.logEnable) {
            logDebug "Grid response: ${body?.replace(settings.influxToken.trim(), '[redacted]')}"
        }
        reading = parseReading(body, sent)
    } catch (Exception ignored) { // groovylint-disable-line CatchException
        failed('unreadable grid data')
        return
    }
    if (!reading || now() >= reading.expires) {
        failed('missing or stale grid data')
        return
    }
    // A fresh repeat can undo a simulated On/Off, but cannot extend the sample's lifetime.
    Map last = state.lastSample
    if (last && reading.time == last.time) {
        if (now() >= last.expires || reading.source != last.source) {
            failed('frozen grid data')
            return
        }
        if (!state.request.immediate) {
            state.request = null
            logDebug 'Ignoring duplicate sample'
            return
        }
        reading = last
    }
    if (last && reading.time < last.time) {
        if (!state.request.immediate) {
            state.lastSample = reading
        }
        failed('grid timestamp went backwards')
        return
    }
    state.lastSample = reading
    state.queryFailed = false
    if (state.request.immediate) {
        logDebug "Applying ${reading.source} immediately"
        publishSource(reading.source)
    } else {
        state.request = null
        observe(reading.source)
    }
}

private void failed(String reason) {
    boolean immediate = state.request.immediate
    state.request = null
    if (immediate) {
        logDebug "${reason}. Leaving the current power source unchanged."
        return
    }
    String message = "${reason}. Counting as battery."
    if (!state.queryFailed) {
        log.warn "${device.displayName}: ${message}"
        state.queryFailed = true
    } else {
        logDebug message
    }
    observe('battery')
}

private void logDebug(String message) {
    if (settings.logEnable) {
        log.debug "${device.displayName}: ${message}"
    }
}

private static Map parseReading(String body, Long sent) {
    // Flux keeps only the timestamps and numeric flag, so no free-text CSV fields remain.
    List lines = body.readLines().findAll { line -> line.trim() && !line.startsWith('#') }
    if (lines.size() != 2) {
        return [:]
    }
    List header = lines[0].split(',', -1) as List
    List values = lines[1].split(',', -1) as List
    if (values.size() != header.size() || !header.containsAll(['_time', '_stop', '_value'])) {
        return [:]
    }
    Instant sample = Instant.parse(values[header.indexOf('_time')])
    Instant stop = Instant.parse(values[header.indexOf('_stop')])
    BigDecimal flag = values[header.indexOf('_value')].toBigDecimal()
    // The Director reports 0 for battery and approximately 1.0000000475 for mains.
    if (flag < -0.01 || (flag > 0.01 && flag < 0.99) || flag > 1.01 || stop < sample) {
        return [:]
    }
    Long expires = sent + Duration.between(stop, sample.plusSeconds(15)).toMillis()
    return [time: sample.toEpochMilli(), expires: expires, source: flag < 0.5 ? 'battery' : 'mains']
}
