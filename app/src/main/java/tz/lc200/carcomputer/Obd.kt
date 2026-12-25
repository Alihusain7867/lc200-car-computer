package tz.lc200.carcomputer

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothSocket
import android.content.Context
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** Latest readings from the car. Null means "not read yet" or "not supported". */
data class ObdData(
    val rpm: Int? = null,
    val speed: Int? = null,
    val coolant: Int? = null,
    val load: Int? = null,
    val throttle: Int? = null,
    val iat: Int? = null,
    val maf: Double? = null,
    val stft: Double? = null,
    val ltft: Double? = null,
    val stft2: Double? = null,
    val ltft2: Double? = null,
    val timing: Double? = null,
    val volts: Double? = null,
    val fuelLevel: Double? = null,
    val ambient: Int? = null,
    val baro: Int? = null,
    val oilTemp: Int? = null,
    val fuelRate: Double? = null,
    val catTemp: Double? = null,
    val runtimeS: Int? = null,
    val kmSinceClear: Int? = null,
    /** Gearbox oil (ATF) temperature in the pan, and at the torque converter (Toyota-specific). */
    val atfPan: Double? = null,
    val atfConverter: Double? = null,
    /** null = still checking, false = this car doesn't answer the Toyota gearbox command. */
    val atfAvailable: Boolean? = null,
    /** Standard readings the engine computer says it supports, e.g. "05", "2F". Empty until known. */
    val supported: Set<String> = emptySet(),
    val codes: List<String> = emptyList(),
    val connected: Boolean = false,
    val status: String = "OBD: not connected",
) {
    /** Combined fuel trim (short + long term), averaged over both V8 banks. */
    fun totalTrim(): Double? {
        val b1 = if (stft != null && ltft != null) stft + ltft else null
        val b2 = if (stft2 != null && ltft2 != null) stft2 + ltft2 else null
        val all = listOfNotNull(b1, b2)
        return if (all.isEmpty()) null else all.average()
    }

    /** False when the car has told us it can't give this standard reading. */
    fun has(pid: String) = supported.isEmpty() || pid in supported
}

/** A connection to the ELM327 adapter: send a command, get the reply up to the '>' prompt. */
interface ObdLink {
    fun send(cmd: String, timeoutMs: Long = 1500): String?
    fun close()
}

/** Classic Bluetooth (serial port profile). */
@SuppressLint("MissingPermission")
@Suppress("DEPRECATION")
class ClassicLink(device: BluetoothDevice) : ObdLink {
    private val socket: BluetoothSocket
    private val input: InputStream
    private val output: OutputStream

    init {
        try { BluetoothAdapter.getDefaultAdapter()?.cancelDiscovery() } catch (_: Exception) {}
        val spp = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
        val s = device.createRfcommSocketToServiceRecord(spp)
        s.connect()
        socket = s
        input = s.inputStream
        output = s.outputStream
    }

    override fun send(cmd: String, timeoutMs: Long): String? {
        while (input.available() > 0) input.read()
        output.write((cmd + "\r").toByteArray())
        output.flush()
        val sb = StringBuilder()
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            if (input.available() > 0) {
                val c = input.read()
                if (c < 0) throw Exception("Bluetooth disconnected")
                if (c == '>'.code) return sb.toString()
                sb.append(c.toChar())
            } else {
                Thread.sleep(5)
            }
        }
        return null
    }

    override fun close() {
        try { socket.close() } catch (_: Exception) {}
    }
}

/** Bluetooth Low Energy. Finds the adapter's serial-like service automatically. */
@SuppressLint("MissingPermission")
@Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
class BleLink(context: Context, device: BluetoothDevice) : ObdLink {
    companion object {
        private const val DISCONNECTED = "\u0000DISCONNECTED"
        private val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    }

    private val replies = LinkedBlockingQueue<String>()
    private val buf = StringBuilder()
    private val ready = CountDownLatch(1)
    private var gatt: BluetoothGatt? = null
    @Volatile private var writeC: BluetoothGattCharacteristic? = null
    @Volatile private var failed: String? = null

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                g.discoverServices()
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                failed = "Bluetooth disconnected"
                ready.countDown()
                replies.offer(DISCONNECTED)
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            for (s in g.services) {
                val id = s.uuid.toString().lowercase()
                if (id.startsWith("00001800") || id.startsWith("00001801") || id.startsWith("0000180a")) continue
                var n: BluetoothGattCharacteristic? = null
                var w: BluetoothGattCharacteristic? = null
                for (c in s.characteristics) {
                    val p = c.properties
                    if (n == null && (p and (BluetoothGattCharacteristic.PROPERTY_NOTIFY or BluetoothGattCharacteristic.PROPERTY_INDICATE)) != 0) n = c
                    if (w == null && (p and (BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE)) != 0) w = c
                }
                if (n != null && w != null) {
                    writeC = w
                    g.setCharacteristicNotification(n, true)
                    val d = n.getDescriptor(CCCD)
                    if (d != null) {
                        d.value = if ((n.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0)
                            BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                        else BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
                        g.writeDescriptor(d)
                    } else {
                        ready.countDown()
                    }
                    return
                }
            }
            failed = "no OBD service found on this device"
            ready.countDown()
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
            ready.countDown()
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            val bytes = c.value ?: return
            onBytes(bytes)
        }
    }

    init {
        gatt = device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
        if (!ready.await(15, TimeUnit.SECONDS)) {
            close()
            throw Exception("Bluetooth LE timeout")
        }
        failed?.let {
            close()
            throw Exception(it)
        }
    }

    private fun onBytes(bytes: ByteArray) {
        synchronized(buf) {
            buf.append(String(bytes, Charsets.US_ASCII))
            var k = buf.indexOf(">")
            while (k >= 0) {
                replies.offer(buf.substring(0, k))
                buf.delete(0, k + 1)
                k = buf.indexOf(">")
            }
        }
    }

    override fun send(cmd: String, timeoutMs: Long): String? {
        val g = gatt ?: throw Exception("not connected")
        val w = writeC ?: throw Exception("not connected")
        replies.clear()
        synchronized(buf) { buf.setLength(0) }
        w.value = (cmd + "\r").toByteArray()
        w.writeType = if ((w.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0)
            BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE else BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        if (!g.writeCharacteristic(w)) {
            Thread.sleep(50)
            g.writeCharacteristic(w)
        }
        val r = replies.poll(timeoutMs, TimeUnit.MILLISECONDS)
        if (r == DISCONNECTED) throw Exception("Bluetooth disconnected")
        return r
    }

    override fun close() {
        try { gatt?.disconnect() } catch (_: Exception) {}
        try { gatt?.close() } catch (_: Exception) {}
        gatt = null
    }
}

/** Parsing helpers for ELM327 replies. */
object Elm {
    /** Data bytes of a mode 01 reply for [pid], e.g. "410C1AF8" -> [0x1A, 0xF8]. */
    fun pidBytes(resp: String?, pid: String): IntArray? {
        if (resp == null) return null
        val key = "41" + pid.uppercase()
        for (raw in resp.uppercase().split('\r', '\n')) {
            val line = raw.replace(" ", "").trim()
            val i = line.indexOf(key)
            if (i < 0) continue
            val hex = line.substring(i + key.length)
            val out = ArrayList<Int>()
            var j = 0
            while (j + 1 < hex.length) {
                val b = hex.substring(j, j + 2).toIntOrNull(16) ?: break
                out.add(b)
                j += 2
            }
            if (out.isNotEmpty()) return out.toIntArray()
        }
        return null
    }

    /**
     * Data bytes after [key] (e.g. "6182") in any reply, including multi-frame CAN replies
     * like "00A\r0:618212345678\r1:9ABCDEF0123456".
     */
    fun replyBytes(resp: String?, key: String): IntArray? {
        if (resp == null) return null
        val joined = StringBuilder()
        for (raw in resp.uppercase().split('\r', '\n')) {
            var line = raw.replace(" ", "").trim()
            if (line.isEmpty() || line.contains("SEARCHING")) continue
            val m = Regex("^[0-9A-F]:").find(line)
            if (m != null) line = line.substring(2)
            else if (line.length <= 3 && line.all { it.isDigit() || it in 'A'..'F' }) continue
            joined.append(line)
        }
        val hex = joined.toString()
        val i = hex.indexOf(key.uppercase())
        if (i < 0) return null
        val out = ArrayList<Int>()
        var j = i + key.length
        while (j + 1 < hex.length) {
            val b = hex.substring(j, j + 2).toIntOrNull(16) ?: break
            out.add(b)
            j += 2
        }
        return if (out.isEmpty()) null else out.toIntArray()
    }

    /** Fault codes from a mode 03 reply, e.g. "P0301". */
    fun decodeDtcs(resp: String): List<String> {
        val out = LinkedHashSet<String>()
        for (raw in resp.uppercase().split('\r', '\n')) {
            val line = raw.replace(" ", "").trim()
            val i = line.indexOf("43")
            if (i < 0) continue
            var hex = line.substring(i + 2)
            // On CAN cars (like the LC200) the first byte is the number of codes.
            if ((hex.length / 2) % 2 == 1) hex = hex.substring(2)
            var j = 0
            while (j + 4 <= hex.length) {
                val a = hex.substring(j, j + 2).toIntOrNull(16)
                val b = hex.substring(j + 2, j + 4)
                j += 4
                if (a == null || (a == 0 && b == "00")) continue
                val type = "PCBU"[a shr 6]
                out.add("$type${(a shr 4) and 3}${(a and 0xF).toString(16).uppercase()}$b")
            }
        }
        return out.toList()
    }
}

/** Connects to the adapter, keeps reading the car, reconnects if the link drops. */
@SuppressLint("MissingPermission")
class ObdSession(
    private val context: Context,
    private val device: BluetoothDevice,
    private val onData: (ObdData) -> Unit,
) {
    @Volatile private var running = true
    @Volatile private var codesRequested = false
    @Volatile private var scanListener: ((String, Boolean) -> Unit)? = null
    private var link: ObdLink? = null
    private var data = ObdData(status = "OBD: connecting…")
    private val unsupported = HashSet<String>()
    private val misses = HashMap<String, Int>()
    private val slowAll = listOf(
        "05", "04", "11", "10", "0F", "2F", "AT", "46", "0E", "06", "07", "08", "09",
        "RV", "5C", "5E", "33", "3C", "1F", "31",
    )
    private var slow = slowAll

    // Toyota gearbox temperature: which ECU address and command this car answers to.
    private var atfHeader: String? = null
    private var atfCmd: String? = null
    private var atfUnavailable = false

    fun start() = Thread({ loop() }, "obd").start()

    fun stop() {
        running = false
        link?.close()
    }

    fun requestCodes() { codesRequested = true }

    /** Probes Toyota-specific data (mode 21) on the main computers. [onProgress] gets text, and true when done. */
    fun requestToyotaScan(onProgress: (String, Boolean) -> Unit) { scanListener = onProgress }

    private fun publish(d: ObdData) {
        data = d
        onData(d)
    }

    private fun pause(ms: Long) {
        try { Thread.sleep(ms) } catch (_: InterruptedException) {}
    }

    private fun openLink(): ObdLink {
        val type = device.type
        if (type == BluetoothDevice.DEVICE_TYPE_LE) return BleLink(context, device)
        return try {
            ClassicLink(device)
        } catch (e: Exception) {
            if (type == BluetoothDevice.DEVICE_TYPE_DUAL || type == BluetoothDevice.DEVICE_TYPE_UNKNOWN) BleLink(context, device)
            else throw e
        }
    }

    private fun loop() {
        while (running) {
            try {
                publish(data.copy(connected = false, status = "OBD: connecting…"))
                val l = openLink()
                link = l
                initElm(l)
                readSupported(l)
                publish(data.copy(connected = true, status = "OBD: connected"))
                readCodes(l)
                poll(l)
            } catch (e: Exception) {
                link?.close()
                link = null
                if (running) {
                    publish(ObdData(status = "OBD: " + (e.message ?: "error") + " (retrying)"))
                    pause(5000)
                }
            }
        }
        link?.close()
    }

    private fun initElm(l: ObdLink) {
        l.send("ATZ", 4000)
        pause(500)
        for (c in listOf("ATE0", "ATL0", "ATS0", "ATH0", "ATAT1", "ATSP0")) l.send(c, 2000)
        val r = l.send("0100", 8000) ?: throw Exception("adapter not responding")
        if (Elm.pidBytes(r, "00") == null) {
            val u = r.uppercase()
            throw Exception(
                if (u.contains("UNABLE") || u.contains("NO DATA") || u.contains("ERROR") || u.contains("STOPPED"))
                    "car not responding (is the ignition on?)" else "unexpected reply from adapter"
            )
        }
    }

    /** Asks the engine computer which standard readings it has (PIDs 01-60). */
    private fun readSupported(l: ObdLink) {
        val set = HashSet<String>()
        var base = 0
        while (base <= 0x40) {
            val pid = String.format("%02X", base)
            val b = Elm.pidBytes(l.send("01$pid", 2000), pid) ?: break
            if (b.size < 4) break
            for (i in 0 until 32) {
                if ((b[i / 8] shr (7 - i % 8)) and 1 == 1) set.add(String.format("%02X", base + i + 1))
            }
            if (String.format("%02X", base + 0x20) !in set) break
            base += 0x20
        }
        if (set.isNotEmpty()) {
            slow = slowAll.filter { it == "RV" || it == "AT" || it in set }
            publish(data.copy(supported = set))
        }
    }

    private fun readCodes(l: ObdLink) {
        val r = l.send("03", 4000) ?: return
        publish(data.copy(codes = Elm.decodeDtcs(r)))
    }

    private fun query(l: ObdLink, pid: String): IntArray? {
        if (pid in unsupported) return null
        val b = Elm.pidBytes(l.send("01$pid", 1500), pid)
        if (b == null) {
            val m = (misses[pid] ?: 0) + 1
            misses[pid] = m
            if (m >= 5 && pid != "0C" && pid != "0D") unsupported.add(pid)
        } else {
            misses[pid] = 0
        }
        return b
    }

    private fun poll(l: ObdLink) {
        var i = 0
        var fails = 0
        var lastCodes = System.currentTimeMillis()
        while (running) {
            scanListener?.let { cb ->
                scanListener = null
                toyotaScan(l, cb)
            }
            var d = data
            val rpmB = query(l, "0C")
            if (rpmB != null && rpmB.size >= 2) d = d.copy(rpm = (rpmB[0] * 256 + rpmB[1]) / 4)
            val spB = query(l, "0D")
            if (spB != null) d = d.copy(speed = spB[0])
            if (rpmB == null && spB == null) {
                fails++
                if (fails > 10) throw Exception("car stopped answering")
            } else {
                fails = 0
            }
            repeat(2) {
                d = readSlow(l, slow[i % slow.size], d)
                i++
            }
            publish(d)
            if (codesRequested || System.currentTimeMillis() - lastCodes > 300_000) {
                codesRequested = false
                lastCodes = System.currentTimeMillis()
                readCodes(l)
            }
        }
    }

    private fun readSlow(l: ObdLink, p: String, d0: ObdData): ObdData {
        if (p == "RV") {
            val r = l.send("ATRV", 1500) ?: return d0
            val v = Regex("(\\d+\\.\\d+)").find(r)?.value?.toDoubleOrNull()
            return if (v != null) d0.copy(volts = v) else d0
        }
        if (p == "AT") return readAtf(l, d0)
        val b = query(l, p) ?: return d0
        val a = b[0]
        val bb = if (b.size > 1) b[1] else 0
        val trim = (a - 128) * 100.0 / 128.0
        return when (p) {
            "05" -> d0.copy(coolant = a - 40)
            "04" -> d0.copy(load = a * 100 / 255)
            "11" -> d0.copy(throttle = a * 100 / 255)
            "10" -> d0.copy(maf = (a * 256 + bb) / 100.0)
            "06" -> d0.copy(stft = trim)
            "07" -> d0.copy(ltft = trim)
            "08" -> d0.copy(stft2 = trim)
            "09" -> d0.copy(ltft2 = trim)
            "0E" -> d0.copy(timing = a / 2.0 - 64)
            "0F" -> d0.copy(iat = a - 40)
            "2F" -> d0.copy(fuelLevel = a * 100.0 / 255)
            "46" -> d0.copy(ambient = a - 40)
            "33" -> d0.copy(baro = a)
            "5C" -> d0.copy(oilTemp = a - 40)
            "5E" -> d0.copy(fuelRate = (a * 256 + bb) / 20.0)
            "3C" -> d0.copy(catTemp = (a * 256 + bb) / 10.0 - 40)
            "1F" -> d0.copy(runtimeS = a * 256 + bb)
            "31" -> d0.copy(kmSinceClear = a * 256 + bb)
            else -> d0
        }
    }

    private fun withHeader(l: ObdLink, header: String, cmd: String, timeout: Long = 2000): String? {
        l.send("ATSH$header", 1000)
        val r = l.send(cmd, timeout)
        l.send("ATSH7DF", 1000)
        return r
    }

    private fun sane(t: Double) = t > -35 && t < 170

    /** Gearbox oil temperature from the transmission computer (Toyota command 2182, or 21D9 on some engines). */
    private fun readAtf(l: ObdLink, d0: ObdData): ObdData {
        if (atfUnavailable) return d0
        if (atfCmd == null) {
            for ((h, c) in listOf("7E1" to "2182", "7E0" to "2182", "7E1" to "21D9")) {
                val b = Elm.replyBytes(withHeader(l, h, c), "61" + c.substring(2)) ?: continue
                val (pan, _) = decodeAtf(c, b)
                if (pan != null && sane(pan)) {
                    atfHeader = h
                    atfCmd = c
                    break
                }
            }
            if (atfCmd == null) {
                atfUnavailable = true
                return d0.copy(atfAvailable = false)
            }
        }
        val c = atfCmd ?: return d0
        val b = Elm.replyBytes(withHeader(l, atfHeader ?: "7E1", c), "61" + c.substring(2)) ?: return d0
        val (pan, tc) = decodeAtf(c, b)
        return d0.copy(
            atfAvailable = true,
            atfPan = pan?.takeIf { sane(it) } ?: d0.atfPan,
            atfConverter = tc?.takeIf { sane(it) } ?: d0.atfConverter,
        )
    }

    private fun decodeAtf(cmd: String, b: IntArray): Pair<Double?, Double?> = if (cmd == "2182") {
        Pair(
            if (b.size >= 2) (b[0] * 256 + b[1]) / 256.0 - 40 else null,
            if (b.size >= 4) (b[2] * 256 + b[3]) / 256.0 - 40 else null,
        )
    } else {
        Pair(
            if (b.size >= 5) b[4] - 40.0 else null,
            if (b.size >= 7) b[6] - 40.0 else null,
        )
    }

    /**
     * Finds every computer in the car that answers Toyota's mode-21 requests, then lists their data groups.
     * 1. Each address 700-7F7 directly.  2. The computers behind the 750 gateway (body, suspension/AHC, 4WD, meter),
     * which need an extra address byte.  3. Every data group of each computer found.
     * The results show which extra readings (4WD, diff lock, AHC height) this car can give.
     */
    private fun toyotaScan(l: ObdLink, cb: (String, Boolean) -> Unit) {
        val out = StringBuilder()
        val found = ArrayList<Pair<String, String?>>() // header, extended address
        fun answers(r: String?) = Elm.replyBytes(r, "61") != null
        try {
            l.send("ATST19", 1000) // short wait (100 ms) for silent addresses
            // 1. Direct addresses
            for (a in 0x700..0x7F7) {
                if (!running) return
                if (a in 0x7E8..0x7EF || a == 0x7DF) continue
                val h = String.format("%03X", a)
                if (a % 16 == 0) cb("Looking for computers… $h\n\n$out", false)
                l.send("ATSH$h", 500)
                if (answers(l.send("2101", 400))) { found.add(h to null); out.append("Found $h\n") }
            }
            // 2. Behind the gateway (extended addressing)
            l.send("ATSH750", 500)
            for (e in 0x00..0xFF) {
                if (!running) return
                val ea = String.format("%02X", e)
                if (e % 16 == 0) cb("Looking behind the gateway… 750/$ea\n\n$out", false)
                l.send("ATCEA$ea", 400)
                if (answers(l.send("2101", 400))) { found.add("750" to ea); out.append("Found 750/$ea\n") }
            }
            l.send("ATCEA", 500)
            l.send("ATST32", 1000)
            out.append('\n')
            // 3. Data groups of each computer found
            for ((h, ea) in found) {
                l.send("ATSH$h", 500)
                if (ea != null) l.send("ATCEA$ea", 500)
                val name = h + (ea?.let { "/$it" } ?: "")
                for (pid in 1..0xFF) {
                    if (!running) return
                    val hex = String.format("%02X", pid)
                    if (pid % 32 == 1) cb("Reading $name… ($hex of FF)\n\n$out", false)
                    val b = Elm.replyBytes(l.send("21$hex", 600), "61$hex") ?: continue
                    out.append(name).append(" 21").append(hex).append(": ")
                        .append(b.joinToString(" ") { String.format("%02X", it) }).append('\n')
                }
                if (ea != null) l.send("ATCEA", 500)
            }
            if (found.isEmpty()) out.append("No computer answered. Is the engine running?\n")
        } catch (e: Exception) {
            out.append("Stopped: ${e.message}\n")
        } finally {
            try { l.send("ATCEA", 500); l.send("ATSH7DF", 1000); l.send("ATST00", 1000) } catch (_: Exception) {}
        }
        cb(out.toString(), true)
    }
}
