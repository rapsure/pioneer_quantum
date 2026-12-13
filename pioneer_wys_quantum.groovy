/**
 *  Midea IR Thermostat (Pioneer WYS and other Midea-built mini splits)
 *
 *  A virtual thermostat that builds Midea IR frames (48-bit + inverted repeat)
 *  and publishes each one in the "irCode" attribute (an event fires on every send).
 *  Room temperature comes in through the setTemperature command and is sent to
 *  the unit as "Follow Me" frames.
 *
 *  Wire it up with automations (e.g. Rule Machine):
 *    - Sensor temperature changes  -> run setTemperature(%value%) on this device
 *    - This device's irCode changes -> run the IR blaster's send command with %value%
 *
 *  Frame layout (bytes as sent, MSB first):
 *    0  type      A1 = command, A4 = Follow Me
 *    1  state     bit7 power, bit5 always 1 (as on the WYS remote), bits3-4 fan, bits0-2 mode
 *    2  setpoint  °F: 0x60 | (F - 62), 62-86   °C: 0x40 | (C - 17), 17-30
 *    3  timer     FF in commands, 7F in Follow Me
 *    4  room      FF in commands; Follow Me: °F - 31 (remote in °F) or °C + 1 (remote in °C)
 *    5  checksum  bit-reverse(256 - sum(bit-reverse(bytes 0-4)))
 */

import groovy.json.JsonOutput
import groovy.transform.Field

@Field static final Map MODE_CODES = [cool: 0, dry: 1, auto: 2, heat: 3, fan: 4]
@Field static final Map FAN_CODES  = [auto: 0, low: 1, medium: 2, high: 3]
@Field static final List SUPPORTED_MODES = ["off", "heat", "cool", "auto", "dry", "fan"]
@Field static final List SUPPORTED_FAN_MODES = ["auto", "low", "medium", "high"]

// Timings (µs) measured from the WYS remote
@Field static final int HDR = 4603
@Field static final int MARK = 539
@Field static final int ONE = 1627
@Field static final int ZERO = 539

metadata {
    definition(name: "Midea IR Thermostat", namespace: "midea-ir", author: "Brian Beardall") {
        capability "Thermostat"
        capability "TemperatureMeasurement"
        capability "Actuator"
        capability "Sensor"
        capability "Refresh"

        attribute "followMe", "enum", ["on", "off"]
        attribute "followMeTemperature", "number"
        attribute "unitSeesTemperature", "number"
        attribute "temperatureUpdated", "string"
        attribute "irHex", "string"
        attribute "irCode", "string"
        attribute "lastIrSent", "string"

        command "setTemperature", [[name: "temperature*", type: "NUMBER", description: "Room temperature"],
                                   [name: "unit", type: "ENUM", constraints: ["F", "C"], description: "Defaults to the hub's scale"]]
        command "setFollowMe", [[name: "state*", type: "ENUM", constraints: ["on", "off"]]]
        command "dry"
        command "fanOnly"
        command "resend"
        command "toggleSwing"
        command "toggleDisplayLight"
    }

    preferences {
        input name: "codeFormat", type: "enum", title: "irCode attribute format",
              options: ["tuya": "Tuya base64 (ZS06 / UFO-R11 / TS1201)",
                        "broadlink": "Broadlink base64 (RM4 / RM mini)",
                        "pronto": "Pronto hex (38 kHz)",
                        "raw": "Raw timings (µs, comma separated: ESPHome, Tasmota)",
                        "hex": "Midea hex (6 bytes, protocol-aware blasters)"],
              defaultValue: "tuya"
        input name: "remoteFahrenheit", type: "bool", title: "Send setpoint in °F (matches the WYS remote)", defaultValue: true
        input name: "followMeEnabled", type: "bool", title: "Send room temperature to the unit (Follow Me)", defaultValue: true
        input name: "followMeStartByte", type: "enum", title: "Follow Me byte 3",
              options: ["auto": "FF to start, then 7F for refreshes (like the remote)", "ff": "Always FF", "7f": "Always 7F"],
              defaultValue: "auto"
        input name: "followMeMinutes", type: "enum", title: "Follow Me refresh interval (minutes)",
              options: ["1", "2", "3", "5", "10"], defaultValue: "3"
        input name: "debounceSeconds", type: "number", title: "Wait this many seconds after a change before sending (groups rapid changes)", defaultValue: 2
        input name: "logEnable", type: "bool", title: "Enable debug logging", defaultValue: true
        input name: "txtEnable", type: "bool", title: "Enable description text logging", defaultValue: true
    }
}

// ---------- lifecycle ----------

def installed() {
    sendEvent(name: "supportedThermostatModes", value: JsonOutput.toJson(SUPPORTED_MODES))
    sendEvent(name: "supportedThermostatFanModes", value: JsonOutput.toJson(SUPPORTED_FAN_MODES))
    String s = scale()
    setAttr(name: "thermostatMode", value: "off")
    setAttr(name: "thermostatFanMode", value: "auto")
    setAttr(name: "heatingSetpoint", value: s == "F" ? 68 : 20, unit: "°${s}")
    setAttr(name: "coolingSetpoint", value: s == "F" ? 76 : 24, unit: "°${s}")
    setAttr(name: "thermostatSetpoint", value: s == "F" ? 68 : 20, unit: "°${s}")
    setAttr(name: "thermostatOperatingState", value: "idle")
    sendEvent(name: "followMe", value: "off")
    state.lastMode = "heat"
    updated()
}

def updated() {
    unschedule()
    sendEvent(name: "supportedThermostatModes", value: JsonOutput.toJson(SUPPORTED_MODES))
    sendEvent(name: "supportedThermostatFanModes", value: JsonOutput.toJson(SUPPORTED_FAN_MODES))
    if (logEnable) runIn(1800, "logsOff")
    // Make the temperature-input status visible in Current States before the first reading
    if (device.currentValue("temperatureUpdated", true) == null) {
        sendEvent(name: "temperatureUpdated", value: "waiting for setTemperature")
    }
    state.followMeOn = (followMeEnabled != false)
    if (!state.followMeOn && device.currentValue("followMe", true) == "on") {
        sendEvent(name: "followMe", value: "off")
        if (isOn()) queueSend()
    }
    scheduleFollowMe()
}

def logsOff() {
    log.warn "${device.displayName}: debug logging disabled"
    device.updateSetting("logEnable", [value: "false", type: "bool"])
}

def refresh() { updateOperatingState() }

// ---------- thermostat commands ----------

def off()            { setThermostatMode("off") }
def heat()           { setThermostatMode("heat") }
def cool()           { setThermostatMode("cool") }
def auto()           { setThermostatMode("auto") }
def dry()            { setThermostatMode("dry") }
def fanOnly()        { setThermostatMode("fan") }
def emergencyHeat()  { setThermostatMode("heat") }

def fanAuto()        { setThermostatFanMode("auto") }
def fanOn()          { setThermostatFanMode("high") }
def fanCirculate()   { setThermostatFanMode("low") }

def setThermostatMode(String mode) {
    if (mode == "fan only") mode = "fan"
    if (mode == "emergency heat") mode = "heat"
    if (!SUPPORTED_MODES.contains(mode)) {
        log.warn "${device.displayName}: unsupported mode '${mode}'"
        return
    }
    if (mode != "off") state.lastMode = mode
    setAttr(name: "thermostatMode", value: mode, descriptionText: "${device.displayName} mode is ${mode}")
    if (txtEnable) log.info "${device.displayName} mode is ${mode}"
    updateThermostatSetpoint()
    updateOperatingState()
    scheduleFollowMe()
    queueSend()
}

def setThermostatFanMode(String fan) {
    if (fan == "on") fan = "high"
    if (fan == "circulate") fan = "low"
    if (!FAN_CODES.containsKey(fan)) {
        log.warn "${device.displayName}: unsupported fan mode '${fan}'"
        return
    }
    setAttr(name: "thermostatFanMode", value: fan, descriptionText: "${device.displayName} fan is ${fan}")
    if (txtEnable) log.info "${device.displayName} fan is ${fan}"
    if (isOn()) queueSend()
}

def setHeatingSetpoint(temp) {
    BigDecimal t = clampSetpoint(temp as BigDecimal)
    setAttr(name: "heatingSetpoint", value: t, unit: "°${scale()}")
    if (txtEnable) log.info "${device.displayName} heating setpoint is ${t}°${scale()}"
    updateThermostatSetpoint()
    updateOperatingState()
    if (activeSetpointName() == "heatingSetpoint" && isOn()) queueSend()
}

def setCoolingSetpoint(temp) {
    BigDecimal t = clampSetpoint(temp as BigDecimal)
    setAttr(name: "coolingSetpoint", value: t, unit: "°${scale()}")
    if (txtEnable) log.info "${device.displayName} cooling setpoint is ${t}°${scale()}"
    updateThermostatSetpoint()
    updateOperatingState()
    if (activeSetpointName() == "coolingSetpoint" && isOn()) queueSend()
}

// Some dashboards call this directly
def setThermostatSetpoint(temp) {
    if (activeSetpointName() == "coolingSetpoint") setCoolingSetpoint(temp)
    else setHeatingSetpoint(temp)
}

def setSchedule(schedule) {
    log.warn "${device.displayName}: setSchedule is not supported"
}

// ---------- room temperature / Follow Me ----------

def setTemperature(temp, String unit = null) {
    if (temp == null) return
    BigDecimal t = temp as BigDecimal
    String u = unit ?: scale()
    BigDecimal shown = (u == scale()) ? t : (scale() == "F" ? cToF(t) : fToC(t))
    shown = shown.setScale(1, java.math.RoundingMode.HALF_UP)
    setAttr(name: "temperature", value: shown, unit: "°${scale()}")

    BigDecimal roomC = (u == "C") ? t : fToC(t)
    Integer previous = state.roomByte as Integer
    state.roomC = roomC as double
    int rb = roomByte(roomC)
    state.roomByte = rb
    sendEvent(name: "followMeTemperature", value: roomWhole(roomC), unit: "°${remoteUnit()}",
              descriptionText: "${device.displayName} Follow Me temperature is ${roomLabel()}")
    if (remoteUnit() == "F") {
        sendEvent(name: "unitSeesTemperature", value: unitSeesC(roomWhole(roomC)), unit: "°C",
                  descriptionText: "${device.displayName}: the unit will read ${unitSeesC(roomWhole(roomC))}°C")
    } else {
        sendEvent(name: "unitSeesTemperature", value: roomWhole(roomC), unit: "°C")
    }
    sendEvent(name: "temperatureUpdated", value: new Date().format("yyyy-MM-dd HH:mm:ss", location.timeZone))
    updateOperatingState()

    // Send right away when the whole-degree reading changes; otherwise the timer refreshes it
    if (followMeActive() && previous != rb) {
        if (logEnable) log.debug "${device.displayName}: room now ${roomLabel()}, sending Follow Me"
        runIn(followMeDelay(), "sendFollowMe")
    }
}

def setFollowMe(String s) {
    boolean on = (s == "on")
    state.followMeOn = on
    device.updateSetting("followMeEnabled", [value: on ? "true" : "false", type: "bool"])
    if (!on) sendEvent(name: "followMe", value: "off")
    scheduleFollowMe()
    if (isOn()) queueSend()
}

def followMeTick() {
    if (followMeActive()) {
        if (logEnable) log.debug "${device.displayName}: Follow Me refresh"
        sendFollowMe()
    }
    scheduleFollowMe()
}

private void scheduleFollowMe() {
    unschedule("followMeTick")
    if (followMeOn() && isOn()) {
        int mins = (followMeMinutes ?: "3") as int
        runIn(mins * 60, "followMeTick")
    }
}

private boolean followMeActive() {
    return followMeOn() && isOn() && state.roomC != null
}

private boolean followMeOn() {
    return state.followMeOn != null ? (state.followMeOn as boolean) : (followMeEnabled != false)
}

// ---------- extra buttons ----------

def toggleSwing()        { sendRawBytes([0xA2, 0x01, 0xFF, 0xFF, 0xFF, 0x7C], "toggle swing") }
def toggleDisplayLight() { sendRawBytes([0xA2, 0x08, 0xFF, 0xFF, 0xFF, 0x75], "toggle display light") }

def resend() { sendNow() }

private int followMeDelay() {
    int wait = (debounceSeconds != null ? debounceSeconds : 2) as int
    return Math.max(1, wait)
}

// ---------- sending ----------

private void queueSend() {
    int wait = (debounceSeconds != null ? debounceSeconds : 2) as int
    if (wait <= 0) sendNow()
    else runIn(wait, "sendNow")
}

// State changes always go out as a normal A1 command: a unit that is off ignores
// Follow Me frames. Follow Me (A4) follows a few seconds later if it is enabled.
def sendNow() {
    List<Integer> frame = buildFrame(false)
    state.followMeStarted = false   // a normal command may end Follow Me; restart it with FF
    sendRawBytes(frame, isOn() ? "command" : "power off")
    if (followMeActive()) {
        runIn(followMeDelay() + 3, "sendFollowMe")
    } else if (device.currentValue("followMe", true) == "on") {
        sendEvent(name: "followMe", value: "off")
    }
}

def sendFollowMe() {
    if (!followMeActive()) return
    String opt = followMeStartByte ?: "auto"
    boolean start = opt == "ff" || (opt == "auto" && !state.followMeStarted)
    int b3 = (opt == "7f") ? 0x7F : (start ? 0xFF : 0x7F)
    sendRawBytes(buildFrame(true, b3), "Follow Me ${roomLabel()}" + (b3 == 0xFF ? " (start)" : " (refresh)"))
    state.followMeStarted = true
    sendEvent(name: "followMe", value: "on")
}

private void sendRawBytes(List<Integer> frame, String what) {
    String hex = frame.collect { String.format("%02X", it) }.join("")
    String tuya = tuyaEncode(frame)
    List<Integer> t = timings(frame)
    String fmt = codeFormat ?: "tuya"
    String code
    switch (fmt) {
        case "raw":       code = t.join(","); break
        case "hex":       code = hex; break
        case "broadlink": code = broadlinkEncode(t); break
        case "pronto":    code = prontoEncode(t); break
        default:          code = tuya
    }
    sendEvent(name: "irHex", value: hex)
    sendEvent(name: "lastIrSent", value: "${what} (${hex})")
    // isStateChange so automations fire even when the same code is sent twice (Follow Me refresh)
    sendEvent(name: "irCode", value: code, isStateChange: true, descriptionText: "${device.displayName} IR ${what}")
    if (logEnable) log.debug "${device.displayName}: ${what} ${hex} -> ${code}"
}

// ---------- Midea frame building ----------

List<Integer> buildFrame(boolean followMe, int followMeByte3 = 0x7F) {
    String mode = attr("thermostatMode") ?: "off"
    boolean power = (mode != "off")
    String m = power ? mode : (state.lastMode ?: "heat")
    String fan = attr("thermostatFanMode") ?: "auto"

    int modeCode = MODE_CODES[m] as int
    int fanCode = FAN_CODES[fan] as int
    if (m == "auto" || m == "dry") fanCode = 0          // unit forces Auto fan
    if (m == "fan" && fanCode == 0) fanCode = 1         // fan-only has no Auto speed

    int b1 = ((power ? 1 : 0) << 7) | 0x20 | (fanCode << 3) | modeCode
    int b2 = setpointByte(m)

    List<Integer> b
    if (followMe && power && state.roomC != null) {
        int room = roomByte(state.roomC as BigDecimal)
        b = [0xA4, b1, b2, followMeByte3, room]
    } else {
        b = [0xA1, b1, b2, 0xFF, 0xFF]
    }
    b << checksum(b)
    return b
}

private int setpointByte(String m) {
    BigDecimal sp
    if (m == "cool") sp = attr("coolingSetpoint") as BigDecimal
    else if (m == "heat") sp = attr("heatingSetpoint") as BigDecimal
    else sp = attr("thermostatSetpoint") as BigDecimal
    if (sp == null) sp = scale() == "F" ? 73 : 23

    if (remoteFahrenheit != false) {
        int f = Math.round((scale() == "F" ? sp : cToF(sp)) as double) as int
        f = Math.max(62, Math.min(86, f))
        return 0x60 | (f - 62)
    } else {
        int c = Math.round((scale() == "C" ? sp : fToC(sp)) as double) as int
        c = Math.max(17, Math.min(30, c))
        return 0x40 | (c - 17)
    }
}

static int rev8(int x) {
    int r = 0
    for (int i = 0; i < 8; i++) {
        r = (r << 1) | ((x >> i) & 1)
    }
    return r
}

static int checksum(List<Integer> b5) {
    int sum = 0
    for (int i = 0; i < 5; i++) sum += rev8(b5[i] as int)
    return rev8((256 - (sum & 0xFF)) & 0xFF)
}

// Two frames: data, then the bitwise inverse, each with a 4.6 ms header
static List<Integer> timings(List<Integer> frame) {
    List<Integer> t = []
    for (int pass = 0; pass < 2; pass++) {
        t << HDR
        t << HDR
        for (int i = 0; i < 6; i++) {
            int x = pass == 0 ? (frame[i] as int) : ((frame[i] as int) ^ 0xFF)
            for (int bit = 7; bit >= 0; bit--) {
                t << MARK
                t << (((x >> bit) & 1) == 1 ? ONE : ZERO)
            }
        }
        t << MARK
        if (pass == 0) t << HDR
    }
    return t
}

// ---------- Tuya (ZS06 / UFO-R11 / TS1201) encoding: LE uint16 µs + FastLZ level 1 + base64 ----------

static String tuyaEncode(List<Integer> frame) {
    List<Integer> raw = []
    for (Integer v : timings(frame)) {
        raw << (v & 0xFF)
        raw << ((v >> 8) & 0xFF)
    }
    List<Integer> z = fastlzCompress(raw)
    byte[] bytes = new byte[z.size()]
    for (int i = 0; i < z.size(); i++) bytes[i] = (byte) (z[i] & 0xFF)
    return bytes.encodeBase64().toString()
}

static List<Integer> fastlzCompress(List<Integer> d) {
    List<Integer> out = []
    List<Integer> lit = []
    int n = d.size()
    int i = 0
    while (i < n) {
        int bestLen = 0
        int bestOff = 0
        int start = Math.max(0, i - 8191)
        for (int j = start; j < i; j++) {
            int len = 0
            while (i + len < n && d[j + len] == d[i + len] && len < 264) len++
            if (len > bestLen) { bestLen = len; bestOff = i - j }
        }
        if (bestLen >= 3) {
            flushLiterals(out, lit)
            int off = bestOff - 1
            int l = bestLen - 2
            if (l < 7) {
                out << ((l << 5) | (off >> 8))
                out << (off & 0xFF)
            } else {
                out << ((7 << 5) | (off >> 8))
                out << (l - 7)
                out << (off & 0xFF)
            }
            i += bestLen
        } else {
            lit << d[i]
            i++
        }
    }
    flushLiterals(out, lit)
    return out
}

static void flushLiterals(List<Integer> out, List<Integer> lit) {
    while (!lit.isEmpty()) {
        int c = Math.min(32, lit.size())
        out << (c - 1)
        for (int k = 0; k < c; k++) out << lit[k]
        for (int k = 0; k < c; k++) lit.remove(0)
    }
}

// ---------- Broadlink: 0x26 IR packet, ~32.84 µs ticks, base64 ----------

static String broadlinkEncode(List<Integer> t) {
    List<Integer> pulses = new ArrayList<Integer>(t)
    List<Integer> body = []
    for (Integer us : pulses) {
        int ticks = Math.round((us as double) / 32.84d) as int
        if (ticks > 255) {
            body << 0x00
            body << ((ticks >> 8) & 0xFF)
            body << (ticks & 0xFF)
        } else {
            body << ticks
        }
    }
    body.addAll([0x00, 0x0D, 0x05])        // trailing gap, as in Broadlink-learned codes
    List<Integer> pkt = [0x26, 0x00, body.size() & 0xFF, (body.size() >> 8) & 0xFF]
    pkt.addAll(body)
    while (pkt.size() % 16 != 0) pkt << 0x00
    byte[] bytes = new byte[pkt.size()]
    for (int i = 0; i < pkt.size(); i++) bytes[i] = (byte) (pkt[i] & 0xFF)
    return bytes.encodeBase64().toString()
}

// ---------- Pronto hex (learned format, 38 kHz) ----------

static String prontoEncode(List<Integer> t) {
    List<Integer> pulses = new ArrayList<Integer>(t)
    if (pulses.size() % 2 == 1) pulses << 20000      // Pronto needs mark/space pairs; add the trailing gap
    double cycleUs = 1000000d / 38000d
    List<Integer> words = [0x0000, 0x006D, pulses.size().intdiv(2), 0x0000]
    for (Integer us : pulses) words << (Math.max(1, Math.round((us as double) / cycleUs) as int))
    return words.collect { String.format("%04X", it) }.join(" ")
}

// ---------- helpers ----------

// Follow Me room temperature byte: °F - 31 when the remote is in °F (verified on the
// WYS: 70 °F -> 0x27, 73 °F -> 0x2A), °C + 1 when it is in °C. Both give 1 at freezing.
private String remoteUnit() { remoteFahrenheit != false ? "F" : "C" }

// The unit converts the Follow Me °F value to °C and rounds to the nearest 0.5 °C.
// So in °F mode, pick the whole °F whose converted value lands closest to the real
// room temperature (ties go to the lower °F). In °C mode the value is used as is.
static double unitSeesC(int f) {
    return Math.floor((f - 32) * 5 / 9.0d * 2 + 0.5d) / 2.0d
}

private int roomWhole(BigDecimal c) {
    double tc = c as double
    if (remoteUnit() == "C") return Math.round(tc) as int
    double tf = tc * 9 / 5.0d + 32
    int lo = (Math.floor(tf) as int) - 1
    int hi = (Math.ceil(tf) as int) + 1
    int best = lo
    double bestErr = Double.MAX_VALUE
    for (int f = lo; f <= hi; f++) {
        double err = Math.abs(unitSeesC(f) - tc)
        if (err < bestErr - 1e-9d) { bestErr = err; best = f }
    }
    return best
}

private int roomByte(BigDecimal c) {
    int w = roomWhole(c)
    if (remoteUnit() == "F") return Math.max(32, Math.min(99, w)) - 31
    return Math.max(0, Math.min(37, w)) + 1
}

private String roomLabel() {
    return state.roomC == null ? "unknown" : "${roomWhole(state.roomC as BigDecimal)}°${remoteUnit()}"
}

// Hubitat does not make a new event readable until the command finishes, so the
// driver keeps its own copy of the thermostat attributes and reads that instead.
private void setAttr(Map evt) {
    Map v = (state.vals ?: [:]) as Map
    v[evt.name] = evt.value
    state.vals = v
    sendEvent(evt)
}

private def attr(String name) {
    Map v = state.vals as Map
    if (v != null && v.containsKey(name)) return v[name]
    return device.currentValue(name, true)
}

private boolean isOn() { (attr("thermostatMode") ?: "off") != "off" }

private String scale() { location?.temperatureScale ?: "F" }

private static BigDecimal fToC(BigDecimal f) { (f - 32) * 5 / 9 }
private static BigDecimal cToF(BigDecimal c) { c * 9 / 5 + 32 }

private BigDecimal clampSetpoint(BigDecimal t) {
    BigDecimal lo = scale() == "F" ? 62 : 17
    BigDecimal hi = scale() == "F" ? 86 : 30
    return t.max(lo).min(hi)
}

private String activeSetpointName() {
    String mode = attr("thermostatMode")
    if (mode == "off") mode = state.lastMode
    return mode == "cool" ? "coolingSetpoint" : "heatingSetpoint"
}

private void updateThermostatSetpoint() {
    def sp = attr(activeSetpointName())
    if (sp != null) setAttr(name: "thermostatSetpoint", value: sp, unit: "°${scale()}")
}

// IR is one-way, so this is an estimate from room temperature vs setpoint
private void updateOperatingState() {
    String mode = attr("thermostatMode") ?: "off"
    BigDecimal temp = attr("temperature") as BigDecimal
    BigDecimal heatSp = attr("heatingSetpoint") as BigDecimal
    BigDecimal coolSp = attr("coolingSetpoint") as BigDecimal
    String op = "idle"
    switch (mode) {
        case "heat": op = (temp != null && heatSp != null && temp < heatSp) ? "heating" : "idle"; break
        case "cool": op = (temp != null && coolSp != null && temp > coolSp) ? "cooling" : "idle"; break
        case "dry":  op = "cooling"; break
        case "fan":  op = "fan only"; break
        case "auto":
            BigDecimal sp = attr("thermostatSetpoint") as BigDecimal
            if (temp != null && sp != null) op = temp < sp - 1 ? "heating" : (temp > sp + 1 ? "cooling" : "idle")
            break
    }
    if (attr("thermostatOperatingState") != op) {
        setAttr(name: "thermostatOperatingState", value: op)
    }
}
